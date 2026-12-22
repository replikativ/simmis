;; Only status and settlement from the latest 30 Runs enter this program.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(defn report [rows]
  {:checked (count rows)
   :running (count (filter #(#{:running :stopping} (:status %)) rows))
   :failed (count (filter #(#{:failed :interrupted} (:status %)) rows))
   :unsettled (count (filter #(false? (:settled? %)) rows))})

(sp/task
  (loop [cursor inbox]
    (when-let [[event tail] (sp/await cursor)]
      (room/commit (:id event) nil (report (:runs event)))
      (recur tail))))
