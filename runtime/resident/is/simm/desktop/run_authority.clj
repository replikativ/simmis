(ns is.simm.desktop.run-authority
  "Resolve a live Run against the exact path and authority it began with."
  (:require [clojure.set :as set]
            [dvergr.agent.run :as run]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.memory :as memory]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- room-host [host room]
  (some-> ((:lookup host) room) access/describe))

(defn- delegation
  "The directory and scope of agent in room for a Run that actor started: the
   rights the room's owner and the actor both hold, limited to read and
   propose. An agent works for whoever owns the room now, so handing over a
   room hands over its agents. Use one organization snapshot throughout."
  [db desk actor room agent]
  (require! (access/asks? desk actor agent) :denied)
  (let [{:keys [roster agent-version]} (some-> desk :state deref)
        owner (:owner desk)
        assignment (some-> (get roster agent) (assoc :owner owner))
        views (into {} (map (fn [a] [a (directory/view-at db a)])) (distinct [owner actor]))]
    (require! assignment :denied)
    {:catalog (:catalog (views owner))
     :scope (discovery/scope room assignment agent-version (update-vals views :scope))}))

(defn agent-scope
  "The `delegation` of a Run that actor may start now."
  [host actor room agent]
  (delegation @(:organization host) (room-host host room) actor room agent))

(defn prepare-catalog
  "Read only open Memories. Keep the roots alongside the result so the
   caller can discard it on a cold store or any change before admission."
  [db desk actor room agent existing-memory]
  (let [{:keys [catalog scope]} (delegation db desk actor room agent)
        roots (volatile! {})
        summarize (fn [id]
                    (let [root (some-> (existing-memory id) deref)]
                      (vswap! roots assoc id root)
                      (when root (discovery/summary (delay root)))))
        result (discovery/catalog catalog scope room summarize)]
    {:roots @roots :catalog result}))

(defn agent-catalog
  "The attached Memories agent can find in room when actor starts its Run."
  [host actor room agent]
  (locking (:fence host)
    (let [{:keys [catalog scope]} (agent-scope host actor room agent)]
      (discovery/catalog catalog scope room
                         (fn [memory] (some-> (:file-conn host) (apply [memory]) discovery/summary))))))

(defn room-of [host control-id]
  ;; The room whose Dvergr control room this is, among those the host serves.
  (some (fn [[id desk]] (when (= control-id (:id (:control desk))) id)) ((:desks host))))

(defn run-principals
  "Who a live Run of host's rooms acts for: the room, the `:run` of the assignment, the
   assignment (its actor is that Run's actor) and the initiator (its trigger's sender).
   For a Run that another one hired, these are the assignment's at the top of the chain,
   and `:access` is what was handed down to it (`dvergr.agent.run/on-behalf-of`), else
   `:all`. Nil when a Run of the chain is not live or none is an assignment's. Call under
   the host lock."
  [host control-id run-id]
  (when-let [room (room-of host control-id)]
    (let [desk (room-host host room)
          control (:control desk)
          {row :run access :access} (run/on-behalf-of control run-id)
          trigger (some->> (:run/trigger row) (speaker/lookup-message control))
          initiator (some-> (:from trigger) name)
          actor (:run/actor row)
          agent (some (fn [[id a]] (when (= actor (:actor a)) id)) (:roster @(:state desk)))]
      (when (and agent initiator)
        {:room room :run (:run/id row) :access access :agent agent :initiator initiator :actor actor}))))

(defn- handed-over
  "`grants` of a Run that was handed `access`: only the Memories named there, to read, and
   to propose changes to where it has a fork of its own."
  [grants room access]
  (into {} (for [[path mode] access
                 :let [[_ id] (re-matches #"/memories/([^/]+)" path)
                       target [room [id :main]]
                       grant (get grants target)]
                 :when grant]
             [target (update grant :rights set/intersection (if (= :fork mode) #{:read :propose} #{:read}))])))

(defn restrict
  "Every live mount must still match its admission. The prompt lists only a
   bounded prefix. The host retains a separate bound for every path."
  [grants catalog {:keys [room bounds]}]
  (into {}
        (keep (fn [[[r target :as path] grant]]
                (let [pinned (get bounds target)]
                  (when (and (= room r) pinned
                             (= (:generation pinned) (get-in catalog [:rooms r :links target :generation]))
                             (= (select-keys grant [:epoch :revision]) (select-keys pinned [:epoch :revision])))
                    [path (update grant :rights set/intersection (:rights pinned))]))))
        grants))

(defn run-scope
  "The catalog and scope a live Run reads Memories under, or :denied."
  [host control-id run-id]
  (let [{:keys [room agent initiator] :as p} (run-principals host control-id run-id)]
    (require! p :denied)
    (let [desk (room-host host room)
          state @(:state desk)
          turn (get-in state [:turns (str (:run p))])
          _ (require! (and (= :running (:status turn)) (= (:endpoint turn) (:actor p))) :denied)
          hired? (not= :all (:access p))
          live (agent-scope host initiator room agent)
          scope (cond-> (assoc live :room room :actor (:actor p) :turn turn :hired? hired? :initiator initiator)
                  true (update-in [:scope :grants] restrict (:catalog live) (:memory-authority turn))
                  hired? (update-in [:scope :grants] handed-over room (:access p)))]
      (if-let [id (get-in turn [:maintenance :memory])]
        (do
          (require! (and (= :enabled (get-in state [:activities (:activation turn) :plan :state]))
                         (= id (get-in scope [:catalog :rooms room :native]))) :denied)
          (let [target [id :main]
                admission (memory/admit (:catalog scope) (:scope scope) room target :propose)
                pinned (first (get-in turn [:memory-authority :memories]))]
            (require! (and (= (:generation pinned) (:generation admission))
                           (= (:grant pinned) (select-keys admission [:epoch :revision]))) :stale)
            (update-in scope [:scope :grants] select-keys [[room target]])))
        scope))))
