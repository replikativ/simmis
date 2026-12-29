(ns is.simm.desktop.conversation-selection
  "Select from one already authorized conversation. No credentials, grants or
   provider lookups here. Only the projected messages may leave the reader."
  (:require [hasch.core :as hasch]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Selection unavailable" {:reason :changed}))))

(defn- project [message]
  (select-keys message [:subject :from :to :date :text :partial?]))

(defn review
  "The source identifies the owner, connection generation and thread. Freeze
   the current members of a thread, never a predicate matching future replies.
   Keep the source and IDs on the host."
  [source messages choice]
  (let [selected (cond
                   (= choice {:whole-thread? true}) messages
                   (and (map? choice) (= #{:message} (set (keys choice)))
                        (string? (:message choice)))
                   (filterv #(= (:message choice) (:id %)) messages))
        ids (mapv :id selected)]
    (check (and (seq ids) (every? some? ids) (= (count ids) (count (set ids)))))
    {:selection {:source source :ids ids} :messages (mapv project selected)}))

(defn manifest
  "Pin only reviewed content for later comparison. Never use this as a grant.
   An ephemeral preview already has a folder revision and needs no body hash."
  [{:keys [selection messages]}]
  (assoc selection :version (hasch/uuid messages)))

(defn reviewed-messages
  "Reconstruct a host-retained selection from the currently authorized thread.
   Callers must independently check consent, the exact path and room audience."
  [{:keys [source ids version]} current-source messages]
  (check (= source current-source))
  (let [by-id (group-by :id messages)
        visible (mapv (fn [id]
                        (let [matches (by-id id)]
                          (check (= 1 (count matches)))
                          (project (first matches))))
                      ids)]
    (check (= version (hasch/uuid visible)))
    visible))
