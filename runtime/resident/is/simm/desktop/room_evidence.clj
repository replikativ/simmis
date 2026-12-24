(ns is.simm.desktop.room-evidence
  "Pin automatic prompt excerpts independently of room database access."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.conversation :as conversation]))

(defn snapshot [{:keys [state] :as host} {:keys [scope agent context thread revision-plan unaddressed]}]
  (let [root (or thread (:thread revision-plan))
        pinned (:shared-ids context)
        posts (cond
                ;; A standalone proposal can be discussed before its first
                ;; post. Pin that empty window across admission and dispatch.
                root (when (or thread (seq pinned)
                               (:started? revision-plan))
                       (conversation/thread-posts host root pinned))
                unaddressed (conversation/recent-posts host pinned)
                scope (let [s @state]
                        (when-not (and (= scope (:scope (agents/sharing s)))
                                       (get-in s [:roster agent :listen]))
                          (throw (ex-info "Listener changed" {:reason :stale})))
                        (conversation/shared-posts host scope pinned)))]
    (when (and context (not= (:shared-digest context) (when posts (str (hasch/uuid posts)))))
      (throw (ex-info "Quoted posts changed" {:reason :stale})))
    posts))

(defn excerpts [posts]
  (->> posts
       (map (fn [{:keys [text] :as post}]
              (if (> (.codePointCount ^String text 0 (count text)) 480)
                (assoc post :text (subs text 0 (.offsetByCodePoints ^String text 0 480)) :truncated true)
                post)))
       reverse vec))
