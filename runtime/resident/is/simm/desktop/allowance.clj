(ns is.simm.desktop.allowance
  "Only the supervisor provisions a room. Each Run receives a split of its
   room wallet. Dvergr reserves provider cost and refunds the unused balance."
  (:require [dvergr.resource :as r]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]))

(def ^:dynamic *grants* [])

(defn provision! [room]
  (r/install-unit! room {:symbol r/model-dispatches :precision 0})
  (r/mint! room {:id (hasch/uuid [:is.simm.desktop.model-turn/grant (:id room)])
                 :resources {r/model-dispatches 10M}})
  (let [anchor (hasch/uuid [::funded (:id room)])
        funded? #(some? (store/-resource-receipt (:store room) anchor))]
    (doseq [{:keys [id dispatches microdollars]} *grants*]
      (when-not (and (or (uuid? id) (and (= :initial id) microdollars))
                     (some some? [dispatches microdollars])
                     (or (not microdollars) (= :initial id) (funded?))
                     (every? #(or (nil? %) (and (integer? %) (pos? %) (<= % 1000000000)))
                             [dispatches microdollars]))
        (throw (ex-info "Invalid room grant" {})))
      ;; A permanent marker prevents exhaustion from disabling enforcement.
      (r/mint! room {:id (if (= :initial id) anchor (hasch/uuid [::grant (:id room) id]))
                     :resources (cond-> {}
                                  dispatches (assoc r/model-dispatches (bigdec dispatches))
                                  microdollars (assoc r/microdollars (bigdec microdollars)))}))
    (funded?)))

(defn split [room funded?]
  (cond-> {r/model-dispatches 1M}
    funded? (assoc r/microdollars (min 1000000M (get (r/balance room) r/microdollars 0M)))))
