(ns is.simm.desktop.coverage
  "Derived index of automatic wiki attempts, in admission order. Each root
   covers a power of two batches. Leaves reference existing Run receipts.
   No claim about completeness, successful processing or publication."
  (:require [hasch.core :as hasch]))

(defn parent-id [older newer]
  (str (hasch/uuid [::pair [older newer]])))

(defn- pair [older newer]
  (let [children [(:node older) (:node newer)]]
    {:node (apply parent-id children) :last-run (:last-run newer)
     :children children
     :batches (+ (:batches older) (:batches newer))
     :posts (+ (:posts older) (:posts newer))
     :first-time (min (:first-time older) (:first-time newer))
     :last-time (max (:last-time older) (:last-time newer))}))

(defn admit [index {:keys [run maintenance]}]
  (let [posts (:posts maintenance)]
    (if (or (empty? posts) (get-in index [:nodes run]))
      index
      (loop [nodes (:nodes index)
             roots (vec (:roots index))
             item {:node run :run run :last-run run :batches 1 :posts (count posts)
                   :first-time (reduce min (map :time posts))
                   :last-time (reduce max (map :time posts))}]
        (let [nodes (assoc nodes (:node item) item)
              older (get nodes (peek roots))]
          (if (= (:batches older) (:batches item))
            (recur nodes (pop roots) (pair older item))
            {:nodes nodes :roots (conj roots (:node item))}))))))

(defn page [{:keys [turns wiki-index]} node]
  (let [{:keys [nodes roots]} wiki-index
        {:keys [run children] :as selected} (get nodes node)]
    (when (and node (nil? selected))
      (throw (ex-info "Unknown batch" {:reason :invalid})))
    (if run
      {:rows (mapv #(select-keys % [:id :time :author]) (get-in turns [run :maintenance :posts]))}
      {:rows (mapv (fn [id]
                     (let [item (get nodes id)]
                       (cond-> (dissoc item :children)
                         (:run item) (assoc :status (get-in turns [id :status])))))
                   (reverse (or children roots)))})))
