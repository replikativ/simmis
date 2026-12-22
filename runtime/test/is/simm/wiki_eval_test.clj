(ns is.simm.wiki-eval-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [is.simm.desktop.knowledge :as kg]
            [dvergr.catalog.wiki-gen :as gen]
            [is.simm.desktop.wiki-context :as context]
            [is.simm.wiki-eval :as wiki]))

(deftest graph-retrieval-across-generated-organizations
  (let [worlds (wiki/evaluate (gen/seeds :dev 3) {} {:graph context/reading-list})]
    (doseq [{:keys [reference arms]} worlds]
      (is (every? true? (vals (:checks reference))))
      (is (seq (:graph arms)))
      (doseq [{:keys [found? overview? ambiguous? chars]} (:graph arms)]
        (is found?)
        (is (if ambiguous? (not overview?) overview?))
        (is (<= chars 1800))))
    (is (= 3 (:ambiguous (wiki/totals worlds :graph))))))

(deftest no-sources-no-hints
  (is (empty? (context/reading-list nil [])))
  (is (nil? (context/guidance []))))

(deftest graph-evidence-is-bounded-and-does-not-change-link-resolution
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        _ (d/create-database cfg)
        conn (d/connect cfg)]
    (try
      (d/transact conn kg/schema)
      (let [repository (random-uuid)
            docs (into {"Projects/Atlas.md" "# Shared Name"
                        "Other.md" "# Shared Name"
                        "Index.md" "[[Shared Name]] [[Projects/Atlas]]"}
                       (for [i (range 25)] [(str "Plans/Report-" i ".md") "---\naliases: [Repeated]\n---\nBody"]))
            db (d/db-with @conn (vec (mapcat (fn [[p text]] (kg/project repository p text (random-uuid))) docs)))
            hints #(context/reading-list db [{:text %}])
            same (first (hints "Shared Name"))]
        (is (:ambiguous same))
        (is (= #{"Projects/Atlas.md" "Other.md"} (set (:paths same))))
        (is (nil? (get (kg/destinations db "Index.md") "wiki:Shared Name")))
        (is (= "Projects/Atlas.md" (get-in (hints "[[Projects/Atlas|here]]") [0 :paths 0])))
        (is (= ["Index.md"] (:referenced-by (last (hints "[[Projects/Atlas]]")))))
        (is (:ambiguous (first (hints "Repeated"))))
        (is (= 3 (count (:paths (first (hints "Repeated"))))))
        (let [batch (vec (repeat 6 {:text (apply str (for [i (range 25)] (str "[[Plans/Report-" i "]] ")))}))
              result (context/reading-list db batch)]
          (is (<= (count (pr-str result)) 1800))
          (is (<= (count result) 10))
          (is (= result (context/reading-list db batch)))))
      (finally (d/release conn) (d/delete-database cfg)))))
