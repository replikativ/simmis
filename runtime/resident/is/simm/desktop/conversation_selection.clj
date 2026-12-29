(ns is.simm.desktop.conversation-selection
  "Select from one already authorized source copy. No credentials, grants or
   provider lookups here. Only the projected messages may leave the reader."
  (:require [hasch.core :as hasch]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Selection unavailable" {:reason :changed}))))

(defn- project [message]
  (select-keys message [:subject :from :to :date :text :partial?]))

(defn review
  "Freeze the current items in an authorized thread, folder or account copy.
   The source sets the widest scope. Keep the source and IDs on the host."
  [{:keys [scope thread] :as source} messages choice]
  (when (some? thread)
    (check (and (string? thread) (seq thread) (every? #(= thread (:thread %)) messages))))
  (let [selected (cond
                   (nil? thread)
                   (when (and (#{:folder :account} scope) (= choice {:scope scope})) messages)
                   (= choice {:whole-thread? true}) messages
                   (and (map? choice) (= #{:message} (set (keys choice)))
                        (string? (:message choice)))
                   (filterv #(= (:message choice) (:id %)) messages))
        ids (mapv :id selected)]
    (check (and (seq ids) (every? some? ids) (= (count ids) (count (set ids)))))
    {:selection {:source source :choice choice :ids ids :groups (mapv :thread selected)}
     :messages (mapv project selected)}))

(defn manifest
  "Pin only reviewed content for later comparison. Never use this as a grant.
   An ephemeral preview already has a folder revision and needs no body hash."
  [{:keys [selection messages]}]
  (assoc selection :version (hasch/uuid messages)))

(defn reviewed-messages
  "Reconstruct a host-retained selection from the currently authorized copy.
   Callers must independently check consent, the exact path and room audience."
  [{:keys [source ids groups version]} current-source messages]
  (check (= source current-source))
  (let [by-id (group-by :id messages)
        items (mapv (fn [id]
                      (let [matches (by-id id)]
                        (check (= 1 (count matches)))
                        (first matches)))
                    ids)
        visible (mapv project items)]
    (check (= groups (mapv :thread items)))
    (check (= version (hasch/uuid visible)))
    visible))
