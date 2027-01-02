(ns is.simm.desktop.access
  "What a signed-in person may do in one open room, or on this instance when no
   room is given. Every answer comes from the organization, which holds the
   people, their rooms and the rules. The host's admission fence orders these
   checks with changes to the organization."
  (:require [is.simm.desktop.organization :as organization]))

(defn id
  "People, rooms and Memories are uuids in the organization, strings elsewhere."
  [s]
  (when (string? s) (parse-uuid s)))

(def ^:private room-actions
  {:read :read :contribute :contribute
   ;; The owner of a room decides everything that is left to a person there.
   :decide :manage :admin :manage :manage-agents :manage
   ;; Whether a particular agent answers this person is `asks?`.
   :ask :contribute})

(defn open? [{:keys [delivery]}] (not (some-> delivery :closed? deref)))

(defn can? [{:keys [organization room-id] :as desk} actor action]
  (let [actor (id actor)]
    (boolean
     (and actor organization (open? desk)
          (case action
            (:signed-in :create-room :create-memory :manage-people)
            (organization/can? @organization actor action :organization)
            (when-let [action (room-actions action)]
              (when room-id
                (organization/can? @organization actor action [:room (id room-id)]))))))))

(defn management-version
  "Check authority and capture its version from the same organization snapshot."
  [{:keys [organization room-id] :as desk} actor]
  (let [db @organization person (id actor) room (id room-id)]
    (when (and (open? desk) (organization/can? db person :manage [:room room]))
      (organization/room-version db person room))))

(defn memory-can-at? [db actor action memory]
  (organization/can? db (id actor) action [:memory (id memory)]))

(defn memory-can? [{:keys [organization]} actor action memory]
  (memory-can-at? @organization actor action memory))

(defn names-at
  "Names for attributing posts, including people who have since left."
  [db]
  (into {} (map (fn [[k v]] [(str k) v])) (organization/names db)))

(defn people [{:keys [organization]}] (names-at @organization))

(defn members-at [db room-id]
  (mapv (fn [{:keys [id name handle owner?]}]
          {:actor (str id) :name name :handle (str "@" handle)
           :role (if owner? :owner :contributor) :active true})
        (organization/room-people db (id room-id))))

(defn members [{:keys [organization room-id]}]
  (members-at @organization room-id))

(defn owner [{:keys [organization room-id]}]
  (some-> (organization/room-owner @organization (id room-id)) str))

(defn describe
  "A room with the names it currently shows. Take a new one for each request."
  ([desk] (describe desk (members desk) (people desk)))
  ([desk members names]
   (assoc desk :people names :members members
          :owner (some #(when (= :owner (:role %)) (:actor %)) members))))

(defn shared?
  "Whether everyone in the open room may start `agent`. The owner who pays has
   to have allowed it, so a new owner of the room decides again."
  [{:keys [state] :as desk} agent]
  (let [{:keys [ask ask-by]} (get-in @state [:roster agent])]
    (and (= "room" ask) (= ask-by (owner desk)))))

(defn asks?
  "Whether this person may start `agent` in the open room, at its owner's cost."
  [desk actor agent]
  (or (can? desk actor :manage-agents)
      (and (can? desk actor :ask) (shared? desk agent))))
