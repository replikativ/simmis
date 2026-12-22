(ns is.simm.desktop.review.ancestry
  "Lay out a bounded Geschichte page. Only explicit commit parents occupy
   lanes. A review is a separate comparison, even after publication.")

(defn- ordered [commits]
  ;; Preserve log order among eligible children. A breadth-first log can
  ;; encounter the base via a short branch before a longer branch reaches it.
  (loop [remaining commits rows []]
    (if (seq remaining)
      (let [parents (into #{} (mapcat :parents) remaining)]
        (when-let [child (first (remove #(parents (:revision %)) remaining))]
          (recur (filterv #(not= (:revision %) (:revision child)) remaining)
                 (conj rows child))))
      rows)))

(defn- lane [active id]
  (first (keep-indexed #(when (= %2 id) %1) active)))

(defn graph [commits]
  (let [ids (set (map :revision commits))
        sorted (when (= (count ids) (count commits)) (ordered commits))]
    (when sorted
      (loop [[{:keys [revision parents] :as commit} & more] sorted
             active [] width 1 rows []]
        (if-not commit
          {:width width :rows rows}
          (let [at (or (lane active revision) (count active))
                incoming (filterv ids (distinct parents))
                fresh (remove (set active) incoming)
                below (into (into (subvec active 0 at) fresh) (drop (inc at) active))
                edges (into (mapv (fn [parent] [at (lane below parent)]) incoming)
                            (keep-indexed (fn [i id]
                                            (when (not= id revision) [i (lane below id)])))
                            active)]
            (recur more below (max width (inc at) (count below))
                   (conj rows {:commit commit :at at :above (count active) :edges edges
                               :outside (filterv (complement ids) parents)}))))))))

(defn groups
  "Fold only plain interiors of a single uninterrupted line. Keep the
   boundaries, adoptions and proposal bases individually visible."
  [{:keys [width rows]} by-base]
  (let [plain? (fn [{:keys [commit above edges]}]
                 (and (= 1 width above) (= [[0 0]] edges)
                      (= 1 (count (:parents commit)))
                      (empty? (:changes commit))
                      (empty? (by-base (:revision commit)))))]
    (into [] (mapcat (fn [group]
                       (if (and (plain? (first group)) (> (count group) 8))
                         [(vec group)]
                         (map vector group))))
          (partition-by plain? rows))))

(defn timeline
  "Chronological positions on one bounded page, independent of DAG edges.
   A pinned selection never drifts to another revision when a page changes."
  [{:keys [history latest forks]} point]
  (let [items (vec (sort-by (juxt :time :revision) history))
        index (into {} (map-indexed (fn [i row] [(:revision row) i]) items))
        position (if point (index point) (or (index latest) (when (seq items) (dec (count items)))))]
    {:items items :position position :selected (get items position)
     :pending (filterv #(nil? (:decision %)) forks)
     :rejected (filterv #(= "rejected" (some-> % :decision name)) forks)
     :adopted (filterv #(= "approved" (some-> % :decision name)) forks)}))
