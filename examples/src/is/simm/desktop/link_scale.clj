(ns is.simm.desktop.link-scale
  "Isolate indexed resolution from Git publication, parsing and transport.
   Background rows carry just the indexes used by navigation."
  (:require [datahike.api :as d]
            [is.simm.desktop.knowledge :as kg]))

(defn- exercise [conn n]
  (d/transact conn kg/schema)
  (doseq [batch (partition-all 1000 (range n))]
    (d/transact conn
                (mapv (fn [i]
                        (let [name (str "Note-" i)
                              path (str "Folder/" name ".md")]
                          {:kg/page path :kg/file path :kg/name [name] :kg/id (random-uuid)}))
                      batch)))
  (let [target (str "Note-" (dec n))
        path (str "Folder/" target ".md")
        rows (kg/project (random-uuid) "Index.md" (str "[[" target "]] [[Missing]]") (random-uuid))
        _ (d/transact conn rows)
        db @conn
        read! #(do (assert (= {(str "wiki:" target) {:path path} "wiki:Missing" nil}
                              (kg/destinations db "Index.md")))
                   (assert (= ["Index.md"] (kg/backlinks db path))))]
    (dotimes [_ 10] (read!))
    (let [times (sort (repeatedly 100 #(let [t (System/nanoTime)]
                                         (read!) (/ (- (System/nanoTime) t) 1e6))))]
      (prn {:background-pages n :samples 100 :median-ms (nth times 49) :p95-ms (nth times 94)}))))

(defn -main [& [size]]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write
             :keep-history? false}]
    (d/create-database cfg)
    (try
      (let [conn (d/connect cfg)]
        (try (exercise conn (parse-long (or size "100000")))
             (finally (d/release conn))))
      (finally (d/delete-database cfg)))))
