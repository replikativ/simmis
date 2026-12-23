(ns is.simm.desktop.link-probe
  "Exercise the production Memory writer and index on a disposable local store."
  (:require [clojure.java.io :as io]
            [datahike.api :as d]
            [is.simm.desktop.block-editor :as block]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def target #uuid "32611f82-a953-48b3-9e13-c5f8e487f32e")
(def source #uuid "14331f82-a953-48b3-9e13-c5f8e487f32e")
(defn group [id body] (str "<!-- simmis:block " id " -->\n\n" body "\n\n<!-- /simmis:block -->\n"))

(def incoming
  '[:find ?file ?group ?offset ?label ?destination
    :in $ ?id
    :where [?edge :kg/destination ?id] [?edge :kg/file ?file]
           [?edge :kg/group ?group] [?edge :kg/from ?offset] [?edge :kg/label ?label]
           [?block :kg/id ?id] [?block :kg/explicit true] [?block :kg/file ?destination]])

(def children
  '[:find ?order ?kind ?id
    :in $ ?parent
    :where [?node :kg/parent ?parent] [?node :kg/ordinal ?order]
           [?node :kg/kind ?kind] [?node :kg/id ?id]])

(defn exercise [conn]
  (let [cmd #(hash-map :basis (files/head conn) :command (str (random-uuid)) :path %)
        write! #(files/save! conn "reviewer" (assoc (cmd %1) :text %2))
        _ (write! "Research/Method.md"
                  (str "---\naliases: [Counting]\n---\n# Method\n\n## Measure\n\n"
                       (group target "Count signups.") "\nShort anchor. ^sample\n"))
        _ (write! "Research/Results.md" "# Results\n")
        _ (write! "Review.md"
                  (group source
                         (str "[[Research/Method|procedure]] [[Research/Method#Measure]]\n"
                              "[[Research/Method#^" target "|original]] [[Research/Method.md#^" target "|again]]\n"
                              "[[Research/Method#^sample]] [[Method]] [[Counting]] [[Missing]]\n"
                              "![[Research/Method]] [regular](Research/Method.md) `[[Literal]]`")))
        prior (files/head conn)
        cid (str (d/commit-id @conn))
        instant (:published-at (files/knowledge conn {:path "Review.md"}))
        refs #(mapv (fn [e] (select-keys e [:kind :target :fragment :label :resolved]))
                    (:references (files/knowledge conn {:path "Review.md"})))
        before (refs)
        _ (block/write! conn "reviewer"
                        (assoc (cmd "Research/Method.md") :op :edit-block :kind "move"
                               :identity (str target) :destination "Research/Results.md"))
        after (refs)
        db @conn
        old (d/q incoming (kg/at db prior) target)
        now (d/q incoming db target)]
    (prn :before before :after after :prior-incoming old :current-incoming now
         :children (d/q children db target))
    (doseq [selector [{:db-commit cid} {:as-of instant} {:revision prior}]]
      (let [result (files/knowledge conn (assoc selector :identity (str target)))]
        (assert (= prior (:revision result)))
        (assert (= "Research/Method.md" (get-in result [:root :file])))))
    (assert (= 2 (count old) (count now)))
    (assert (= #{"Research/Method.md"} (set (map last old))))
    (assert (= #{"Research/Results.md"} (set (map last now))))
    (assert (= #{"original" "again"} (set (map #(nth % 3) now))))
    (assert (= #{:Paragraph} (set (map second (d/q children db target)))))
    (assert (= 10 (count after)))
    (assert (= ["Research/Method.md" "Research/Method.md" "Research/Results.md" "Research/Results.md"
                "Research/Method.md" "Research/Method.md" "Research/Method.md" nil "Research/Method.md" "Research/Method.md"] (mapv :resolved after)))))

(defn -main [& _]
  (let [root (.toFile (Files/createTempDirectory "link-probe" (make-array FileAttribute 0)))]
    (try (files/with-store root (str (random-uuid)) exercise)
         (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))
