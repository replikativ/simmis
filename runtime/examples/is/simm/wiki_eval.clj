(ns is.simm.wiki-eval
  "Measure Simmis graph discovery against Dvergr's generated organizations.
   Use the native reference, gold, checker and splits. No model or room IO."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.catalog.wiki-gen :as gen]
            [dvergr.catalog.wiki-v4 :as v4]
            [hasch.core :as hasch]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.wiki-context :as context]))

(defn- graph [empty-db seed pages]
  (let [repository (hasch/uuid [::project seed])]
    (d/db-with empty-db
               (vec (mapcat (fn [[path text]]
                              (kg/project repository (subs path (count "/wiki/")) text (hasch/uuid text)))
                            pages)))))

(defn- probes [db pages discover]
  (let [overview (some #(when (str/starts-with? % "/wiki/overviews/") (subs % 6)) (keys pages))]
    (mapv (fn [[path text]]
            (let [target (subs path 6)
                  title (second (re-find #"(?m)^# (.+)" text))
                  hints (discover db [{:text (str title " has a new report.")}])
                  match (some #(when (some #{target} (:paths %)) %) hints)
                  linked (some #(and (= target (:page %)) (some #{overview} (:referenced-by %))) hints)]
              {:target target :found? (boolean match) :ambiguous? (boolean (:ambiguous match))
               :overview? (boolean linked) :chars (count (pr-str hints))}))
          (filter #(str/starts-with? (key %) "/wiki/atoms/") pages))))

(defn evaluate
  "A map of named retrieval functions on the same frozen graph per seed.
   Counts measure retrieval only. Reference quality uses Dvergr's verifier."
  [seeds options candidates]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (d/create-database cfg)
        conn (d/connect cfg)]
    (try
      (d/transact conn kg/schema)
      (mapv (fn [seed]
              (let [world (gen/world seed options)
                    pages (v4/reference-wiki world)
                    grade (v4/score-wiki-v4 {:pages pages :sources (gen/documents world) :gold (gen/gold world)})
                    db (graph @conn seed pages)]
                {:world (hasch/uuid world) :reference (select-keys grade [:checks :reward])
                 :arms (update-vals candidates #(probes db pages %))}))
            seeds)
      (finally (d/release conn) (d/delete-database cfg)))))

(defn totals [rows arm]
  (let [all (mapcat #(get-in % [:arms arm]) rows)]
    {:probes (count all) :found (count (filter :found? all))
     :ambiguous (count (filter :ambiguous? all)) :overview (count (filter :overview? all))
     :max-chars (reduce max 0 (map :chars all))}))
