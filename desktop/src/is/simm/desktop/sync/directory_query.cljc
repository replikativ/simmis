(ns is.simm.desktop.sync.directory-query)

;; The only fields in this partition are public within one published
;; Memory. The same query runs against the JVM snapshot and a lazy JS DB.
(defn request [db folder]
  {:query '[:find ?path ?size
            :in $ ?folder
            :where [?e :entry/parent ?folder]
                   [?e :entry/path ?path]
                   [?e :entry/size ?size]]
   :args [db folder]})

(defn page [rows revision after]
  (let [entries (->> rows
                     (sort-by first)
                     (drop-while #(and after (not (pos? (compare (first %) after)))))
                     (take 101)
                     (mapv (fn [[path size]]
                             (if (neg? size) {:path path :folder? true} {:path path :size size}))))]
    {:revision revision :head revision :files (vec (take 100 entries))
     :next (when (> (count entries) 100) (:path (nth entries 99)))}))
