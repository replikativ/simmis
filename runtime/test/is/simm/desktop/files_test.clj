(ns is.simm.desktop.files-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- rehearsal [f]
  (let [root (.toFile (Files/createTempDirectory "simmis-files-" (make-array FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(defn- id [] (str (random-uuid)))

(defn- edit [basis path text]
  {:command (id) :basis basis :path path :text text})

(defn- result [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest exact-source-history-and-acknowledgement-recovery
  (rehearsal
   (fn [root]
     (let [memory (id)
           path "A project/日本語.Markdown"
           text "# Welcome\r\n[[Home]] [[Review#Status|status]] [[Home]] ☀\n"
           first-save (assoc (edit "empty" path text) :room "team" :memory memory :generation 1)
           original (files/with-store root memory
                      (fn [c]
                        (is (= {:files [] :revision "empty"} (files/tree c)))
                        (is (= :missing (result #(files/document c {:path path}))))
                        (files/save! c "owner" first-save)))
           revision (get-in original [:receipt :revision])]
       (files/with-stores root
         (fn [lookup]
           (let [c (lookup memory)
                 noop (edit revision path text)
                 update (edit revision path "Edited")
                 linked (fn [args] (files/save! c "owner" args))]
             (is (identical? c (lookup memory)))
             (is (empty? (:files (files/tree (lookup "studio")))))
             (is (= revision (get-in (linked noop) [:receipt :revision])))
             (is (files/receipt c "owner" (:command noop)))
             (is (= 1 (count (:history (files/history c)))))
             (let [current (get-in (linked update) [:receipt :revision])]
               (is (not= revision current))
               (is (= [current revision] (mapv :revision (:history (files/history c)))))
               (is (= {:revision revision :path path :text text :links ["Home" "Review#Status"]}
                      (files/document c {:revision revision :path path})))
               (is (= "Edited" (:text (files/document c {:path path}))))
               (is (= [path] (mapv :path (:files (files/tree c revision)))))
               (is (= :missing (result #(files/tree c (id)))))
               (is (= :stale (result #(linked (edit revision path "Stale")))))
               (is (= original (linked first-save)))
               (is (files/receipt c "owner" (:command first-save)))
               (is (false? (files/receipt c "other" (:command first-save))))
               (is (= :conflict (result #(files/save! c "other" first-save))))
               (doseq [change [{:text "Different"} {:path "Other.md"} {:basis current}
                               {:room "studio"} {:generation 2}]]
                 (is (= :conflict (result #(linked (merge first-save change))))))
               (is (= current (:revision (files/tree c))))))))
       (files/with-store root memory
         (fn [c]
           (is (= original (files/save! c "owner" first-save)))
           (is (= 2 (count (:history (files/history c)))))
           (is (= text (:text (files/document c {:path path :revision revision}))))))))))

(deftest interrupted-preparation-does-not-leak-to-the-next-edit
  (rehearsal
   (fn [root]
     (let [edit-a (edit "empty" "Unpublished.md" "private")]
       (files/with-store root "team"
         (fn [c]
           (with-redefs [repo/prepare-commit (fn [& _] (throw (ex-info "interruption" {:reason :aborted})))]
             (is (= :aborted (result #(files/save! c "owner" edit-a)))))
           (is (false? (files/receipt c "owner" (:command edit-a))))
           (is (= "empty" (:revision (files/tree c))))
           (is (= :missing (result #(files/document c edit-a))))))
       (files/with-store root "team"
         (fn [c]
           (files/save! c "owner" (edit "empty" "A.md" "public"))
           (is (= ["A.md"] (mapv :path (:files (files/tree c)))))
           (repo/write! c "A.md" (.getBytes "hidden" "UTF-8"))
           (repo/write! c "Untracked.md" (.getBytes "untracked" "UTF-8"))
           (repo/stage! c ["A.md"])
           (files/save! c "owner" (edit (:revision (files/tree c)) "B.md" "visible"))
           (is (= ["A.md" "B.md"] (mapv :path (:files (files/tree c)))))
           (is (= "public" (:text (files/document c {:path "A.md"}))))))))))

(deftest exact-paths-limits-and-directory-conflicts
  (rehearsal
   (fn [root]
     (is (= :invalid (result #(files/with-store root "../escape" identity))))
     (files/with-store root "studio"
       (fn [c]
         (doseq [path ["/a.md" "." "../a.md" "a//b.md" "a/./b.md" ".git/info/a.md"
                       "a\\b.md" "C:/a.md" "a.exe" "a\nb.md" (str (apply str (repeat 510 "a")) ".md")]]
           (is (= :invalid (result #(files/save! c "owner" (edit "empty" path "")))))
           (is (= :invalid (result #(files/document c {:path path})))))
         (is (= :limit (result #(files/save! c "owner" (edit "empty" "large.md" (apply str (repeat 11000 "日")))))))
         (is (= :invalid (result #(files/save! c "owner" (edit "empty" "odd.md" (str (char 55296)))))))
         (files/save! c "owner" (edit "empty" "A.md/B.md" "content"))
         (doseq [path ["A.md" "A.md/B.md/C.md"]]
           (is (= :conflict (result #(files/save! c "owner" (edit (:revision (files/tree c)) path ""))))))
         (is (= ["A.md/B.md"] (mapv :path (:files (files/tree c))))))))))

(deftest competing-saves-have-one-winner
  (rehearsal
   (fn [root]
     (files/with-store root "team"
       (fn [c]
         (let [gate (promise)
               calls (mapv (fn [path] (future @gate (result #(files/save! c "user" (edit "empty" path path)))))
                           ["one.md" "two.md"])]
           (deliver gate true)
           (is (= #{:stale :published} (set (map #(if (:receipt @%) :published @%) calls))))
           (is (= 1 (count (:files (files/tree c)))))
           (is (= 1 (count (:history (files/history c)))))))))))

(deftest bounded-folder-and-search-projections
  (let [tree {:revision "v1" :files (mapv #(hash-map :path (format "Cases/%03d.md" %)) (range 103))}
        page (files/listing tree {:folder "Cases"})]
    (is (= [{:path "Cases" :folder? true}] (:files (files/listing tree {:folder "/"}))))
    (is (= 100 (count (:files page))))
    (is (= 3 (count (:files (files/listing tree {:folder "Cases" :after-path (:next page)})))))
    (is (= [{:path "Cases/102.md"}] (:files (files/listing tree {:search "cases/102"}))))))

(deftest backlinks-follow-the-published-revision
  (rehearsal
   (fn [root]
     (files/with-store root (id)
       (fn [c]
         (let [save (fn [p s] (get-in (files/save! c "actor" (edit (files/head c) p s)) [:receipt :revision]))
               _ (save "Home.md" "Start")
               linked (save "Docs/Welcome.md" "[[Home#Next|go]]")
               removed (save "Docs/Welcome.md" "Gone")]
           (is (= ["Docs/Welcome.md"] (files/backlinks c linked "Home.md")))
           (is (= ["Home.md"] (mapv :path (:files (files/browse c {:revision linked :path "Docs/Welcome.md" :focused true})))))
           (is (= [] (:files (files/browse c {:path "Docs/Welcome.md" :focused true}))))
           (is (= #{:revision :head :next :files} (set (keys (files/browse c {:folder "/"})))))
           (is (= [] (files/backlinks c removed "Home.md")))))))))

(deftest code-files-do-not-participate-in-wiki-indexing
  (rehearsal
   (fn [root]
     (files/with-store root "studio"
       (fn [c]
         (let [save #(files/save! c "owner" (edit (files/head c) % "[[Note]]"))]
           (save "a.clj")
           (save "a.md")
           (save "a.txt")
           (is (= ["a.md"] (files/backlinks c (files/head c) "Note.md")))
           (is (= :invalid (result #(save "Schema/managed.edn"))))))))))
