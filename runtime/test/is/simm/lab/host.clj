(ns is.simm.lab.host
  "Single-writer synthetic experiment. Only the test host issues session handles."
  (:require [dvergr.mcp.json-rpc :as rpc]
            [is.simm.rooms.journal :as journal]
            [jsonista.core :as json]))

(defn session! [{:keys [sessions]} actor]
  (let [handle (random-uuid)]
    (swap! sessions assoc handle actor)
    handle))

(defn project [events]
  (reduce
   (fn [s {:keys [op text actor command basis position] :as row}]
     (case op
       :write (assoc s :page text :version position)
       :propose (assoc s :task (select-keys row [:text :basis :position]))
       :access (-> s (assoc :reader? (:grant row)) (update :epoch inc))
       :decide (-> s (assoc :page text :version position :task nil)
                   (assoc-in [:receipts command] {:actor actor :basis basis :version position}))
       :reject (assoc s :experiment row)))
   {:reader? true :epoch 1} events))

(defn read-state [host] (project (journal/events host)))

(defn append! [host row]
  (locking host
    (let [event (assoc row :position (inc (count (journal/events host))))]
      (journal/append! host event)
      event)))

(defn- actor! [{:keys [sessions]} token state scope]
  (let [actor (get @sessions token)]
    (if (and (#{:ana :ben} actor)
             (or (= scope :lobby)
                 (and (= scope :matter) (or (= actor :ana) (:reader? state)))))
      actor
      (throw (ex-info "Access withdrawn" {:type :denied})))))

(defn observe [host token scope]
  (locking host
    (let [s (read-state host)
          actor (actor! host token s scope)]
      (if (= scope :lobby)
        {:scope scope :title "Office"}
        (assoc (select-keys s [:page :version :task])
               :scope scope :epoch (if (= actor :ben) (:epoch s) 1))))))

(defn tasks [host token]
  ;; Fold the same per-matter read that feeds the room inspector.
  (locking host
    (let [s (read-state host)
          actor (actor! host token s :lobby)
          scopes (cond-> [:lobby] (or (= actor :ana) (:reader? s)) (conj :matter))]
      (into [] (keep #(some-> (observe host token %) :task)) scopes))))

(defn decide! [host token {:keys [command basis] :as args}]
  (locking host
    (let [s (read-state host)
          actor (actor! host token s :matter)
          prior (get-in s [:receipts command])]
      (when-not (and (= actor :ana) (= #{:command :basis} (set (keys args)))
                     (string? command) (parse-uuid command) (pos-int? basis))
        (throw (ex-info "Invalid decision" {})))
      (if prior
        (if (= [actor basis] ((juxt :actor :basis) prior)) prior
            (throw (ex-info "Conflicting retry" {})))
        (let [task (:task s)]
          (when-not (and (= basis (:position task)) (= (:version s) (:basis task)))
            (throw (ex-info "Stale review" {})))
          (append! host {:op :decide :actor actor :basis basis :command command :text (:text task)})
          (get-in (read-state host) [:receipts command]))))))

(defn mcp [host token]
  (let [tool {:name "adopt_revision" :description "Adopt the exact pending proposal in this matter."
              :inputSchema {:type "object" :required ["command" "basis"] :additionalProperties false
                            :properties {:command {:type "string"} :basis {:type "integer"}}}}
        handler (fn [_ args] {:content [{:type "text" :text (json/write-value-as-string
                                                             (decide! host token args))}]})
        context {:session (atom (rpc/create-session {:server-info {:name "simmis-lab" :version "1"}}))
                 :tool-defs (atom [tool]) :tool-handlers (atom {(:name tool) handler})}
        mapper (json/object-mapper {:decode-key-fn true})
        call (fn [msg]
               (let [wire (json/write-value-as-string (assoc msg :jsonrpc "2.0"))]
                 (rpc/handle-message context (json/read-value wire mapper))))]
    (call {:id 1 :method "initialize" :params {:protocolVersion "2025-11-25"
                                              :clientInfo {:name "replay" :version "1"} :capabilities {}}})
    (call {:method "notifications/initialized"})
    (fn [args]
      (call {:id 2 :method "tools/call" :params {:name (:name tool) :arguments args}}))))
