(ns is.simm.desktop.room-evidence
  "What a request is given of the room's conversation. It is read afresh for
   each request, so an assistant knows what people said since, and no longer
   what somebody has deleted."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.conversation :as conversation]))

(defn reads-room?
  "Assistants read along unless the owner of the room has turned it off."
  [{:keys [listen]}]
  (not (false? listen)))

(defn snapshot [{:keys [state conn] :as host} {:keys [agent endpoint context thread revision-plan unaddressed maintenance]}]
  (when (and conn (not maintenance))
    (let [root (or thread (when (or context (:started? revision-plan)) (:thread revision-plan)))
          pinned (:shared-ids context)
          room? (or unaddressed (reads-room? (get-in @state [:roster agent])))
          ;; A standalone proposal can be discussed before its first post.
          posts (when (or room? root)
                  (conversation/reading host {:thread (when-not pinned root) :room? room? :you endpoint} pinned))]
      (when (and context (not= (:shared-digest context) (when posts (str (hasch/uuid posts)))))
        (throw (ex-info "Quoted posts changed" {:reason :stale})))
      posts)))
