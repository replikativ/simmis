(ns is.simm.desktop.proposal
  "Logical review lineage over immutable cuts and ordinary room threads."
  (:require [dvergr.discourse :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]))

(defn root [submission] (or (:proposal submission) (:id submission)))
(defn thread-id [submission]
  (or (some-> (:discussion-root submission) parse-uuid)
      (hasch/uuid [::thread (root submission)])))

(defn discuss! [control submission]
  (let [id (thread-id submission)]
    (if (:discussion-root submission)
      (when-not (speaker/lookup-message control id)
        (throw (ex-info "Discussion no longer available" {:reason :stale})))
      (speaker/ensure-post! control
        (assoc (d/message :automation :team (str "Proposal · " (subs (root submission) 0 8))
                          nil {:role :assistant})
               :id id :thread-root-id id)))
    (str id)))

(defn index [state {:keys [id previous] :as submission}]
  (let [proposal (root submission)]
    (cond-> (-> state
                (assoc-in [:review-head proposal] id)
                (assoc-in [:review-thread (str (thread-id submission))] proposal)
                (assoc-in [:review-cuts id] submission)
                (update-in [:memory-reviews (get-in submission [:access :id])] conj id))
      previous (assoc-in [:successor previous] id))))

(defn lineage [state submission]
  (let [head (get-in state [:review-head (root submission)])]
    (merge (select-keys submission [:previous :parent-review :discussion-root])
           {:proposal (root submission) :latest head
            :superseded? (not= head (:id submission))})))

(defn link [submission prior stack?]
  (if stack?
    (assoc submission :parent-review (:id prior))
    (merge submission {:proposal (root prior) :previous (:id prior)}
           (select-keys prior [:parent-review :discussion-root]))))
