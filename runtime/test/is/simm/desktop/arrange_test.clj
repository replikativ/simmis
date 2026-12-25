(ns is.simm.desktop.arrange-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [jsonista.core :as json])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-files [f]
  (let [root (.toFile (Files/createTempDirectory "simmis-arrange-" (make-array FileAttribute 0)))
        id #(str (random-uuid))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (f {:conn conn
              :write! (fn [path text]
                        (files/save! conn "owner"
                                     (merge {:command (id) :basis (files/head conn) :path path}
                                            (if (string? text) {:text text}
                                                {:base64 (.encodeToString (java.util.Base64/getEncoder) text)}))))
              :do! (fn [kind args]
                     (let [cmd (merge {:op :arrange-files :kind kind :command (id) :basis (files/head conn)} args)]
                       (try (get-in (arrange/write! conn "owner" cmd) [:receipt :revision])
                            (catch clojure.lang.ExceptionInfo e (or (:reason (ex-data e)) (throw e))))))
              :paths #(set (map :path (:files (files/tree conn))))
              :text #(:text (files/document conn {:path %}))})))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(deftest files-are-deleted-and-brought-back
  (with-files
    (fn [{:keys [conn write! do! paths text]}]
      (write! "Notes/A.md" "# A\n")
      (write! "Notes/Deep/B.md" "[[A]]\n")
      (write! "Notes/Scan.pdf" (byte-array [37 80 68 70 45]))
      (write! "Keep.md" "[[Notes/Scan.pdf]] [[Notes/A]]\n")
      (let [before (files/head conn)
            gone (do! "delete" {:files [{:path "Notes"}]})]
        (is (string? gone))
        (is (= #{"Keep.md"} (paths)))
        (is (= 1 (count (filter #(= gone (:revision %)) (:history (files/history conn))))) "one revision for the folder")
        (is (= [] (filter #(re-find #"^Notes" (str (:kg/file %)))
                          (map #(into {} %) (kg/inbound @conn "Notes/A.md" nil)))))
        (is (= :missing (do! "delete" {:files [{:path "Notes"}]})))
        (testing "undo brings all of it back, whatever else was saved meanwhile"
          (write! "Else.md" "New")
          (is (string? (do! "undo" {:revision gone :basis gone})))
          (is (= #{"Else.md" "Keep.md" "Notes/A.md" "Notes/Deep/B.md" "Notes/Scan.pdf"} (paths)))
          (is (= "# A\n" (text "Notes/A.md")))
          (is (= {:path "Notes/A.md"} (get-in (files/browse conn {:path "Keep.md"}) [:document :destinations "wiki:Notes/A"]))))
        (testing "an earlier version returns without the ones between being lost"
          (let [_ (write! "Notes/A.md" "# Changed\n")
                changed (files/head conn)]
            (is (= :changed-since (do! "undo" {:revision gone})))
            (is (string? (do! "restore" {:path "Notes/A.md" :revision before})))
            (is (= "# A\n" (text "Notes/A.md")))
            (is (= :unchanged (do! "restore" {:path "Notes/A.md" :revision before})))
            (is (= "# Changed\n" (:text (files/document conn {:path "Notes/A.md" :revision changed}))))
            (is (= :missing (do! "restore" {:path "Nothing.md" :revision before})))))))))

(deftest moves-keep-links
  (with-files
    (fn [{:keys [conn write! do! paths text]}]
      (write! "Case/Letter.md" "See [scan](Files/Scan.pdf), [index](../Index.md) and [web](https://example.org/a.md).\n")
      (write! "Case/Files/Scan.pdf" (byte-array [37 80 68 70 45]))
      (write! "Index.md" "[[Letter]] [[Case/Letter|the letter]] ![[Case/Files/Scan.pdf]] [scan](Case/Files/Scan.pdf) `[[Case/Letter]]`\n")
      (testing "a folder"
        (let [moved (do! "move" {:files [{:path "Case" :destination "Archive/Old case"}]})]
          (is (string? moved))
          (is (= #{"Index.md" "Archive/Old case/Letter.md" "Archive/Old case/Files/Scan.pdf"} (paths)))
          (is (= "See [scan](Files/Scan.pdf), [index](../../Index.md) and [web](https://example.org/a.md).\n"
                 (text "Archive/Old case/Letter.md")) "only links that would break change")
          (is (= (str "[[Letter]] [[Archive/Old case/Letter.md|the letter]] ![[Archive/Old case/Files/Scan.pdf]] "
                      "[scan](Archive/Old%20case/Files/Scan.pdf) `[[Case/Letter]]`\n") (text "Index.md")))
          (is (= #{{:path "Archive/Old case/Letter.md"}}
                 (set (vals (select-keys (get-in (files/browse conn {:path "Index.md"}) [:document :destinations])
                                         ["wiki:Letter" "wiki:Archive/Old case/Letter.md"])))))
          (is (string? (do! "undo" {:revision moved})))
          (is (= #{"Index.md" "Case/Letter.md" "Case/Files/Scan.pdf"} (paths)))
          (is (re-find #"^\[\[Letter\]\] \[\[Case/Letter\|" (text "Index.md")))))
      (testing "a file gets another name"
        (is (string? (do! "move" {:files [{:path "Case/Letter.md" :destination "Case/Reply.md"}]})))
        (is (re-find #"^\[\[Case/Reply.md\]\] \[\[Case/Reply.md\|the letter\]\]" (text "Index.md")))
        (is (string? (do! "move" {:files [{:path "Case/Files/Scan.pdf" :destination "Scan 1.pdf"}]})))
        (is (= "See [scan](../Scan%201.pdf), [index](../Index.md) and [web](https://example.org/a.md).\n"
               (text "Case/Reply.md"))))
      (testing "refusals change nothing"
        (let [head (files/head conn)]
          (doseq [[reason from to] [[:conflict "Index.md" "Case/Reply.md"] [:conflict "Index.md" "Index.md"]
                                    [:missing "Nothing.md" "Else.md"] [:invalid "Index.md" "Index.pdf"]
                                    [:invalid "Index.md" "../Index.md"] [:managed "Index.md" "Types/index.md"]
                                    [:invalid "Index.md" "a[b].md"]]]
            (is (= reason (do! "move" {:files [{:path from :destination to}]})) (str from " to " to)))
          (is (= head (files/head conn))))))))

(deftest files-that-hold-no-text-keep-their-bytes
  (with-files
    (fn [{:keys [conn write! do! paths]}]
      (let [contents {"src/data.txt" (byte-array [0 1 -1 2])
                      "src/notes.md" (byte-array [-1 -2 0])
                      "src/long.csv" (byte-array (inc files/max-text-bytes) (byte 97))
                      "src/tool" (byte-array [127 69 76 70 0])}
            at (fn [prefix] (every? (fn [[path raw]]
                                      (java.util.Arrays/equals ^bytes raw
                                        ^bytes (.decode (java.util.Base64/getDecoder)
                                                        ^String (:base64 (files/download conn {:path (str prefix path)})))))
                                    contents))]
        (doseq [[path raw] contents] (write! path raw))
        (let [saved (files/head conn)
              moved (do! "move" {:files [{:path "src" :destination "old/src"}]})]
          (is (string? moved))
          (is (= (set (map #(str "old/" %) (keys contents))) (paths)))
          (is (at "old/"))
          (is (string? (do! "undo" {:revision moved})))
          (is (= (set (keys contents)) (paths)))
          (is (at ""))
          (is (string? (do! "delete" {:files [{:path "src"}]})))
          (doseq [path (keys contents)] (is (string? (do! "restore" {:path path :revision saved}))))
          (is (at "")))))))

(deftest typed-pages-keep-their-type-and-relations
  (with-files
    (fn [{:keys [conn write! do! text]}]
      (let [fenced #(str "```json\n" (json/write-value-as-string %) "\n```\n")
            _ (write! "Types/project.md" (fenced {"title" "Project" "fields" [{"id" "links" "type" "ref" "label" "Links" "many" true}
                                                                              {"id" "items" "type" "integer" "label" "Items"}]}))
            pin (files/head conn)
            page (fn [links] (str "```simmis\n" (json/write-value-as-string {:schema "Types/project.md" :schema-revision pin
                                                                             :values {"links" links "items" 3}})
                                  "\n```\n# Alpha\n"))
            rows #(mapv (juxt :path (comp (fn [v] (get v "items")) :values))
                        (get-in (files/browse conn {:path "Types/project.md"}) [:document :table :rows]))]
        (write! "Home.md" "Welcome\n")
        (write! "Alpha.md" (page ["Home.md"]))
        (is (= [["Alpha.md" [3]]] (rows)))
        (is (= :referenced (do! "delete" {:files [{:path "Types/project.md"}]})) "a type in use")
        (is (= :referenced (do! "delete" {:files [{:path "Home.md"}]})) "the target of a relation")
        (is (= :referenced (do! "move" {:files [{:path "Home.md" :destination "Start.md"}]})))
        (let [moved (do! "move" {:files [{:path "Alpha.md" :destination "Projects/Alpha.md"}]})]
          (is (string? moved))
          (is (= [["Projects/Alpha.md" [3]]] (rows)) "its fields move along")
          (is (string? (do! "undo" {:revision moved})))
          (is (= [["Alpha.md" [3]]] (rows))))
        (let [gone (do! "delete" {:files [{:path "Alpha.md"} {:path "Home.md"} {:path "Types/project.md"}]})]
          (is (string? gone) "together they can go")
          (is (string? (do! "undo" {:revision gone})))
          (is (= [["Alpha.md" [3]]] (rows)))
          (is (= (page ["Home.md"]) (text "Alpha.md"))))))))

(deftest the-contract-bounds-a-list-of-files
  (let [valid? #(boolean (contract/valid? {:type "array" :minItems 1 :maxItems 2 :items {:type "string"}} %))]
    (is (= [true false false false] (map valid? [["a"] [] ["a" "b" "c"] [1]])))))
