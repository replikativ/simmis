(ns is.simm.desktop.files-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [geschichte.repo :as repo]
            [datahike.api :as d]
            [is.simm.memory-query :as wiki]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.search-index :as finder]
            [is.simm.desktop.memory-query :as mq]
            [is.simm.desktop.knowledge :as kg]
            [lesart.markdown.syntax :as markdown]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.block-editor :as block]
            [is.simm.desktop.outline :as outline]
            [is.simm.workflow-eval :as workflow]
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

(deftest published-stores-are-readable-during-an-open
  (rehearsal
   (fn [root]
     (let [a (id) b (id) opening (promise) resume (promise) held (atom nil)]
       (files/with-stores root
         (fn [lookup]
           (reset! held lookup)
           (is (nil? (lookup a :existing)))
           (is (empty? (.listFiles root)))
           (let [conn (lookup a) open! @#'files/open!]
             (with-redefs-fn
               {#'files/open! (fn [root id]
                                (deliver opening true)
                                @resume
                                (open! root id))}
               (fn []
                 (let [cold (future (lookup b))]
                   (try
                     (is (= true (deref opening 10000 :timeout)))
                     (is (= [true nil] (deref (future [(identical? conn (lookup a)) (lookup b :existing)])
                                               10000 :blocked)))
                     (finally (deliver resume true)))
                   (is (identical? @cold (lookup b :existing)))))))))
       (is (= :unavailable (result #(@held a :existing))))))))

(deftest exact-source-history-and-acknowledgement-recovery
  (rehearsal
   (fn [root]
     (let [memory (id)
           path "A project/日本語.Markdown"
           text "# Welcome\r\n[[Home]] [[Review#Status|status]] [[Home]] ☀\n"
           first-save (assoc (edit "empty" path text) :room c/room :memory memory :generation 1)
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
             (is (empty? (:files (files/tree (lookup c/other-memory)))))
             (is (= revision (get-in (linked noop) [:receipt :revision])))
             (is (files/receipt c "owner" (:command noop)))
             (is (= 1 (count (:history (files/history c)))))
             (let [current (get-in (linked update) [:receipt :revision])]
               (is (not= revision current))
               (is (= [current revision] (mapv :revision (:history (files/history c)))))
               (is (= {:revision revision :path path :text text :body-from 0 :sections [{:from 0 :to 9 :kind :Heading :groups []}
                                                 {:from 11 :to 56 :kind :Paragraph :groups []}]
                       :links ["Home" "Review#Status"]}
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
                               {:room c/other-room} {:generation 2}]]
                 (is (= :conflict (result #(linked (merge first-save change))))))
               (is (= current (:revision (files/tree c))))))))
       (files/with-store root memory
         (fn [c]
           (is (= original (files/save! c "owner" first-save)))
           (is (= 2 (count (:history (files/history c)))))
           (is (= text (:text (files/document c {:path path :revision revision}))))))))))

(deftest a-pinned-query-does-not-wait-for-publication
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [conn]
         (files/save! conn "owner" (edit "empty" "A.md" "first"))
         (let [source (mq/published conn :query-description {})
               held (promise) resume (promise)
               prepare repo/prepare-commit
               save! #(files/save! conn "owner" (edit (:revision source) "A.md" "second"))]
           (with-redefs [repo/prepare-commit
                         (fn [& args]
                           (deliver held (Thread/holdsLock conn))
                           @resume
                           (apply prepare args))]
             (let [writer (future (save!))]
               (try
                 (is (true? (deref held 10000 :timeout)))
                 (is (not= (:commit source) (d/commit-id @conn)))
                 (let [read! (future (d/commit-id (mq/published conn :query-view source)))]
                   (is (= (:commit source) (deref read! 5000 :blocked))))
                 (finally (deliver resume true) @writer))))
           (is (not= (:commit source) (:commit (mq/published conn :query-description {}))))
           (is (= (:commit source) (d/commit-id (mq/published conn :query-view source))))))))))

(deftest interrupted-preparation-does-not-leak-to-the-next-edit
  (rehearsal
   (fn [root]
     (let [edit-a (edit "empty" "Unpublished.md" "private")]
       (files/with-store root c/memory
         (fn [c]
           (with-redefs [repo/prepare-commit (fn [& _] (throw (ex-info "interruption" {:reason :aborted})))]
             (is (= :aborted (result #(files/save! c "owner" edit-a)))))
           (is (false? (files/receipt c "owner" (:command edit-a))))
           (is (= "empty" (:revision (files/tree c))))
           (is (= :missing (result #(files/document c edit-a))))))
       (files/with-store root c/memory
         (fn [c]
           (files/save! c "owner" (edit "empty" "A.md" "public"))
           (is (= ["A.md"] (mapv :path (:files (files/tree c)))))
           (repo/write! c "A.md" (.getBytes "hidden" "UTF-8"))
           (repo/write! c "Untracked.md" (.getBytes "untracked" "UTF-8"))
           (is (= :stale (result #(mq/published c :query-description {}))))
           (repo/stage! c ["A.md"])
           (is (= :stale (result #(mq/published c :query-description {}))))
           (files/save! c "owner" (edit (:revision (files/tree c)) "B.md" "visible"))
           (is (= (d/commit-id @c) (:commit (mq/published c :query-description {}))))
           (is (= ["A.md" "B.md"] (mapv :path (:files (files/tree c)))))
           (is (= "public" (:text (files/document c {:path "A.md"}))))))))))

(deftest exact-paths-limits-and-directory-conflicts
  (rehearsal
   (fn [root]
     (is (= :invalid (result #(files/with-store root "../escape" identity))))
     (files/with-store root c/other-memory
       (fn [c]
         (doseq [path ["/a.md" "." "../a.md" "a//b.md" "a/./b.md" ".git/info/a.md"
                       "a\\b.md" "C:/a.md" "a\nb.md" (str (apply str (repeat 510 "a")) ".md")]]
           (is (= :invalid (result #(files/save! c "owner" (edit "empty" path "")))))
           (is (= :invalid (result #(files/document c {:path path})))))
         (is (= :limit (result #(files/save! c "owner" (edit "empty" "large.md" (apply str (repeat 88000 "日")))))))
         (is (= :invalid (result #(files/save! c "owner" (edit "empty" "odd.md" (str (char 55296)))))))
         (files/save! c "owner" (edit "empty" "A.md/B.md" "content"))
         (doseq [path ["A.md" "A.md/B.md/C.md"]]
           (is (= :conflict (result #(files/save! c "owner" (edit (:revision (files/tree c)) path ""))))))
         (is (= ["A.md/B.md"] (mapv :path (:files (files/tree c))))))))))

(deftest any-file-is-kept-and-text-is-what-its-bytes-say
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [c]
         (let [save! (fn [path value]
                       (files/save! c "owner"
                                    (merge {:command (id) :basis (files/head c) :path path}
                                           (if (bytes? value)
                                             {:base64 (.encodeToString (java.util.Base64/getEncoder) value)}
                                             {:text value}))))
               found #(mapv :path (:files (files/search c [%] nil)))
               bytes-of #(vec (.decode (java.util.Base64/getDecoder) ^String (:base64 (files/download c {:path %}))))]
           (save! "src/main.rs" "fn quokka() {}\n")
           (save! "Makefile" (.getBytes "wombat:\n\techo hi\n" "UTF-8"))
           (is (= "fn quokka() {}\n" (:text (files/document c {:path "src/main.rs"}))))
           (is (= "wombat:\n\techo hi\n" (:text (files/document c {:path "Makefile"}))))
           (is (= [["src/main.rs"] ["Makefile"]] [(found "quokka") (found "wombat")]))
           (doseq [[path raw] {"tool" (byte-array [127 69 76 70 0 1]) "latin1.txt" (byte-array [104 -23])
                               "lock.json" (byte-array (inc files/max-text-bytes) (byte 32))
                               "logo.png" (byte-array [1 2 3])}]
             (save! path raw)
             (is (= {:binary true :size (alength raw)}
                    (select-keys (files/document c {:path path}) [:binary :size :text])))
             (is (= (vec raw) (bytes-of path)))
             (is (nil? (files/source c path (files/head c)))))
           (testing "contents may change their kind, and leave search with it"
             (save! "src/main.rs" (byte-array [0 1]))
             (is (= [] (found "quokka")))
             (is (:binary (files/document c {:path "src/main.rs"})))
             (save! "src/main.rs" "fn numbat() {}\n")
             (is (= ["src/main.rs"] (found "numbat"))))))))))

(deftest competing-saves-have-one-winner
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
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
        page (files/listing nil tree {:folder "Cases"})]
    (is (= [{:path "Cases" :folder? true}] (:files (files/listing nil tree {:folder "/"}))))
    (is (= 100 (count (:files page))))
    (is (= 3 (count (:files (files/listing nil tree {:folder "Cases" :after-path (:next page)})))))
    (is (= [{:path "Cases/102.md"}] (:files (files/listing nil tree {:search "cases/102"}))))))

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
           (is (= #{:revision :head :state :next :files} (set (keys (files/browse c {:folder "/"})))))
           (is (= [] (files/backlinks c removed "Home.md")))))))))

(deftest code-files-do-not-participate-in-wiki-indexing
  (rehearsal
   (fn [root]
     (files/with-store root c/other-memory
       (fn [c]
         (let [save #(files/save! c "owner" (edit (files/head c) % "[[Note]]"))]
           (save "a.clj")
           (save "a.md")
           (save "a.txt")
           (is (= ["a.md"] (files/backlinks c (files/head c) "Note.md")))
           (is (= :invalid (result #(save "Schema/managed.edn"))))))))))

(deftest indexed-outline-and-durable-addresses
  (rehearsal
   (fn [root]
     (let [page (id) group (id) nested (id)
           path "Case.md"
           front (str "---\r\nsimmis-id: " page "\r\n---\n")
           group-text (str "<!-- simmis:block " group " -->\n\nParent\n\n<!-- simmis:block " nested
                           " -->\n\n🪶 [[Home#Status|go]] and [[Home]]\n\n<!-- /simmis:block -->\n\n<!-- /simmis:block -->\n")
           text (str front "# Heading\r\n\r\n- One\n  - Two [[Home]]\n\n" group-text
                     "\n`[[Ignore]]`\n\n```clj\n[[Ignore]]\n```\n")
           save (fn [c p s] (files/save! c "author" (edit (files/head c) p s)))
           original (files/with-store root c/memory
                      (fn [c]
                        (let [rev (get-in (save c path text) [:receipt :revision])
                              {:keys [outline references root]} (files/knowledge c {:path path})
                              [heading item child] outline
                              sub (files/knowledge c {:identity nested})
                              r (first (:references sub))]
                          (is (= page (:id root)))
                          (is (= [:Heading :BulletListItem :BulletListItem] (mapv :kind [heading item child])))
                          (is (= [page (:id heading) (:id item)] (mapv :parent [heading item child])))
                          (is (= group (get-in sub [:root :parent])))
                          (is (= nested (:group r)))
                          (is (not-any? #(= nested (:id %)) (:outline sub)))
                          (is (= :conflict (result #(save c path (str "---\nsimmis-id: " nested "\n---\nChanged kind")))))
                          (is (= 3 (count references)))
                          (is (= 2 (count (:references sub))))
                          (is (= "[[Home#Status|go]]" (subs text (:from r) (:to r))))
                          (is (= ["go" "Status" nil] ((juxt :label :fragment :resolved) r)))
                          (is (= :missing (result #(files/knowledge c {:identity (:id child)}))))
                          (is (= text (:text (files/document c {:path path}))))
                          (doseq [[other reason] [[text :conflict] [group-text :conflict]
                                                  [(str "---\nsimmis-id: " nested "\n---\n") :conflict]
                                                  [(str group-text group-text) :invalid]
                                                  ["<!-- simmis:block bogus -->\n" :invalid]]]
                            (is (= reason (result #(save c "Copy.md" other))))
                            (is (= rev (files/head c))))
                          rev)))]
       (files/with-store root c/memory
         (fn [c]
           (let [calls (atom []) parse markdown/parse]
             (with-redefs [markdown/parse (fn [s] (swap! calls conj s) (parse s))]
               (save c "Home.md" "Target")
               (is (= ["Target"] @calls)))
             (with-redefs [markdown/parse (fn [& _] (throw (Exception. "reparse")))
                           repo/read-at (fn [& _] (throw (Exception. "blob read")))
                           repo/tree-at (fn [& _] (throw (Exception. "tree scan")))]
               (is (= ["Case.md"] (files/backlinks c (files/head c) "Home.md")))
               (is (= "Home.md" (-> (files/knowledge c {:identity nested}) :references first :resolved)))
               (is (nil? (-> (files/knowledge c {:identity nested :revision original}) :references first :resolved)))))
           (save c "Pointer.md" (str "[[Case#^" nested "|stable]]"))
           (save c path "# Replaced")
           (is (= :missing (result #(files/knowledge c {:identity nested}))))
           (is (nil? (-> (files/knowledge c {:path "Pointer.md"}) :references first :resolved)))
           (save c "Moved.md" text)
           (is (= "Moved.md" (-> (files/knowledge c {:identity page}) :root :file)))
           (is (= "Moved.md" (-> (files/knowledge c {:path "Pointer.md"}) :references first :resolved)))
           (is (= ["Pointer.md"] (mapv :file (:incoming (files/knowledge c {:identity nested})))))
           (is (= ["Pointer.md"] (files/backlinks c (files/head c) "Moved.md")))
           (is (= path (-> (files/knowledge c {:identity nested :revision original}) :root :file)))
           (is (= [path] (files/backlinks c original "Home.md")))))))))

(deftest a-page-is-a-tree-of-blocks
  (let [marked (random-uuid) listed (random-uuid) item (random-uuid)
        text (str "---\ntags: [work]\ncssclass: wide\n---\n# Order\n\nIntro ^intro\n\nMarked [[Home]] ^" marked
                  "\n\n## Lines\n\n- Drill ^" item "\n  - Battery [[Stock]]\n- [ ] Call\n\n<!-- simmis:block " listed
                  " -->\n\n- Saw\n\n<!-- /simmis:block -->\n\n| a |\n|---|\n| 1 |\n\n# Notes\n\nLast\n")
        repository (random-uuid)
        read! #(kg/project repository "Order.md" % (random-uuid))
        rows (read! text)
        by-id (into {} (map (juxt :kg/id identity)) rows)
        words #(re-find #"[A-Za-z]+" (subs text (:kg/from %)))
        parent (fn [word] (let [{:kg/keys [parent]} (first (filter #(and (:kg/parent %) (not= :group (:kg/kind %)) (= word (words %))) rows))
                                ;; An identity is a block of its own around what it names.
                                up (some #(when (not= :group (:kg/kind %)) %)
                                         (iterate (comp by-id :kg/parent) (by-id parent)))]
                            (if (:kg/page up) :page (words up))))]
    (testing "a heading holds what follows, and a list item what is indented below it"
      (is (= {"Order" :page "Intro" "Order" "Lines" "Order" "Drill" "Lines" "Battery" "Drill" "Call" "Lines"
              "Notes" :page "Last" "Notes"}
             (into {} (map (juxt identity parent)) ["Order" "Intro" "Lines" "Drill" "Battery" "Call" "Notes" "Last"]))))
    (testing "a link belongs to the innermost block around it"
      (is (= {"Home" "Marked" "Stock" "Battery"}
             (into {} (for [r rows :when (:kg/target r)] [(:kg/target r) (words (by-id (:kg/source r)))])))))
    (testing "only what is written in the text keeps its identity"
      (is (= #{marked listed item} (set (keep #(when (:kg/explicit %) (:kg/id %)) rows))))
      (let [after (into #{} (map :kg/id) (read! (str "\n" (subs text (str/index-of text "# Order")))))
            page (some #(when (:kg/page %) (:kg/id %)) rows)]
        (is (= #{page marked listed item} (set (filter after (keys by-id)))))))
    (testing "the same text gives the same tree"
      (is (= (map #(dissoc % :kg/content) rows) (map #(dissoc % :kg/content) (read! text)))))))

(deftest path-shadowing-and-identical-provisional-copies
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [c]
         (let [save #(files/save! c "author" (edit (files/head c) %1 %2))
               inspect #(files/knowledge c {:path %})
               body "[[Note.md]] [[Code.txt]]"]
           (save "Note.md.md" "Long")
           (save "Code.txt.md" "Longer")
           (save "First.md" body)
           (save "Second.md" body)
           (is (not= (:root (inspect "First.md")) (:root (inspect "Second.md"))))
           (is (not= (-> (inspect "First.md") :outline first :id) (-> (inspect "Second.md") :outline first :id)))
           (is (= ["Note.md.md" "Code.txt.md"] (mapv :resolved (:references (inspect "First.md")))))
           (save "Note.md" "Short")
           (save "Code.txt" "Source")
           (is (= ["Note.md" "Code.txt"] (mapv :resolved (:references (inspect "First.md")))))
           (is (empty? (:incoming (inspect "Note.md.md"))))
           (is (empty? (:incoming (inspect "Code.txt.md"))))
           (is (= #{"First.md" "Second.md"} (set (files/backlinks c (files/head c) "Note.md"))))))))))

(deftest structural-edits
  (rehearsal
   (fn [root]
     (files/with-store root c/other-memory
       (fn [c]
         (let [head #(files/head c)
               read! #(files/document c {:path %})
               write! #(files/save! c "editor" (edit (head) %1 %2))
               command #(merge {:command (id) :basis (head) :path "A.md" :op :edit-block} %)
               apply! #(block/write! c "editor" %)
               prefix "\uFEFF---\r\ntag: example # preserve\r\n---\r\n# Title 🎨\r\n\r\n"
               original (str prefix "Prose.\r\n\r\nOther.\r\n")
               _ (write! "A.md" original)
               _ (write! "B.md" "# Destination\n")
               promote (command {:kind "promote" :position (count prefix)})
               receipt (apply! promote)
               doc (read! "A.md")
               group (first (mapcat :groups (:sections doc)))
               group-at #(get-in (files/knowledge c (merge {:identity group} %)) [:root :file])]
           (is group)
           (is (= receipt (apply! promote)))
           (is (= "A.md" (group-at {})))
           (is (.startsWith (:text doc) prefix))
           (is (not (.contains (pr-str (:sections doc)) "simmis:")))
           (is (thrown? Exception (outline/check-inline! (:text doc) (str "```\n" (:text doc)))))
           (is (= :invalid (result #(files/save! c "editor" (assoc (edit (head) "A.md" original) :inline true)))))
           (is (= :stale (result #(apply! (assoc promote :command (id))))))
           (write! "Link.md" (str "[[A#^" group "|example]]"))
           (let [prior (head)
                 move (command {:kind "move" :identity group :destination "B.md"})
                 history (count (:history (files/history c)))]
             (is (= :missing (result #(apply! (assoc move :destination "Missing.md")))))
             (is (= prior (head)))
             (is (= (apply! move) (apply! move)))
             (is (= (inc history) (count (:history (files/history c)))))
             (is (= "A.md" (group-at {:revision prior})))
             (is (= "B.md" (group-at {})))
             (is (= "B.md" (get-in (files/browse c {:path "Link.md"}) [:document :destinations (str "wiki:B.md#^" group) :path])))
             (is (= (str "[[B.md#^" group "|example]]") (:text (read! "Link.md"))))
             (let [q '[:find ?origin ?path :in $ %
                       :where (link-source ?link ?node) [?node :kg/file ?origin]
                              (bound-target ?link ?block) (page-block ?page ?block)
                              (outline-child ?heading ?block) (outline-child ?page ?heading) [?page :kg/page ?path]]]
               (is (= #{["Link.md" "B.md"]} (set (d/q q @c wiki/rules))))
               (is (= #{["Link.md" "A.md"]} (set (d/q q (kg/at @c prior) wiki/rules)))))
             (is (.contains (:text (read! "A.md")) "tag: example # preserve\r\n"))
             (is (not (.contains (:text (read! "A.md")) group)))
             (is (.contains (:text (read! "B.md")) "Prose."))
             (is (= :conflict (result #(apply! (assoc move :destination "A.md"))))))))))))

(deftest items-and-sections-are-blocks
  (rehearsal
   (fn [root]
     (files/with-store root c/other-memory
       (fn [c]
         (let [write! #(files/save! c "editor" (edit (files/head c) %1 %2))
               text #(:text (files/document c {:path %}))
               act! #(result (fn [] (:receipt (block/write! c "editor" (merge {:command (id) :basis (files/head c) :path "Order.md" :op :edit-block} %)))))
               known #(set (map (comp str :id) (:groups (outline/parse (text %)))))
               mark! (fn [words]
                       (let [before (known "Order.md")]
                         (is (:revision (act! {:kind "promote" :position (str/index-of (text "Order.md") words)})) words)
                         (first (remove before (known "Order.md")))))
               file-of #(get-in (files/knowledge c {:identity %}) [:root :file])
               original "# Order\n\n1. first\n2. second\n\n## Lines\n\n- Drill\n  - Battery\n\n    Charged.\n- Saw\n\n### Notes\n\nLate.\n\n## Next\n\nEnd.\n"
               _ (write! "Order.md" original)
               _ (write! "Stock.md" "# Stock\n\n* Hammer\n")
               battery (mark! "Battery")
               saw (mark! "Saw")
               section (mark! "## Lines")]
           (testing "only the identities were added"
             (is (= (str/replace original #"\s+" "")
                    (-> (text "Order.md") (str/replace #" \^[0-9a-f-]{36}|<!--.*?-->" "") (str/replace #"\s+" "")))))
           (testing "a section ends where the next one of its level begins"
             (let [{:keys [from to]} (outline/group (outline/parse (text "Order.md")) (parse-uuid section))
                   part (subs (text "Order.md") from to)]
               (is (str/includes? part "Late."))
               (is (not (str/includes? part "Next")))))
           (is (= :invalid (act! {:kind "promote" :position (str/index-of (text "Order.md") "Saw")})) "it has one already")
           (testing "an item takes what is below it along, and the links to it follow"
             (write! "Link.md" (str "[[Order#^" battery "|the battery]] and [[Order#Notes]]"))
             (is (:revision (act! {:kind "move" :identity battery :destination "Stock.md"})))
             (is (= (str "# Stock\n\n* Hammer\n* Battery ^" battery "\n\n  Charged.\n") (text "Stock.md")))
             (is (= "Stock.md" (file-of battery)))
             (is (= (str "[[Stock.md#^" battery "|the battery]] and [[Order#Notes]]") (text "Link.md"))))
           (testing "before another item it becomes one of that list"
             (is (:revision (act! {:path "Stock.md" :kind "move" :identity battery :destination "Order.md" :before saw})))
             (is (str/includes? (text "Order.md") (str "- Drill\n- Battery ^" battery "\n\n  Charged.\n- Saw ^" saw "\n")))
             (is (= "# Stock\n\n* Hammer\n" (text "Stock.md"))))
           (testing "a list has items of one kind, and no sections"
             (let [first-item (mark! "first")]
               (is (= :invalid (act! {:kind "move" :identity saw :destination "Order.md" :before first-item})))
               (is (= :invalid (act! {:kind "move" :identity section :destination "Order.md" :before first-item})))))
           (testing "a section moves unless a link goes by the name of a heading in it"
             (is (= :invalid (act! {:kind "move" :identity section :destination "Stock.md"})))
             (write! "Link.md" (str "[[Order#^" saw "]]"))
             (is (:revision (act! {:kind "move" :identity section :destination "Stock.md"})))
             (is (= ["Stock.md" "Stock.md" "Stock.md"] (map file-of [section saw battery])))
             (is (= (str "[[Stock.md#^" saw "]]") (text "Link.md")))
             (is (str/ends-with? (text "Order.md") "## Next\n\nEnd.\n")))
           (testing "an item with an identity can be edited away like other text"
             (let [now (text "Stock.md")
                   gone (str/replace now (re-pattern (str "- Saw \\^" saw "\n")) "")]
               (is (not= now gone))
               (is (:receipt (files/save! c "editor" (assoc (edit (files/head c) "Stock.md" gone) :inline true))))
               (is (nil? (get-in (files/browse c {:path "Link.md"}) [:document :destinations (str "wiki:Stock.md#^" saw)])))))))))))

(deftest hidden-boundaries-and-nested-transfers
  (let [outer (random-uuid) inner (random-uuid)
        group (fn [id s] (str "<!-- simmis:block " id " -->\n\n" s "\n\n<!-- /simmis:block -->\n"))
        content (group outer (str "Parent\n\n" (group inner "Child")))
        prefix "---\nname: 🪶 # keep\ntags: [notes]\n---\n"
        src (outline/parse (str prefix content))
        moved (outline/transfer {"a" src "b" (outline/parse "# Target\n")} "a" outer "b" nil)
        target (outline/parse (moved "b"))
        example (str content "---\nsimmis-id: " (id) "\n---\n# Heading")]
    (is (= [(str outer) (str inner)] (:groups (last (outline/sections target)))))
    (is (.contains (moved "a") "name: 🪶 # keep"))
    (is (.contains (moved "a") "tags: [notes]"))
    (is (thrown? Exception (outline/transfer {"a" (outline/parse example) "b" (outline/parse "")}
                                              "a" outer "b" nil)))
    (is (thrown? Exception (outline/transfer {"a" src} "a" outer "a" inner)))
    (is (thrown? Exception (outline/check-inline! content (str "```\n" content))))
    (is (= :FencedCodeBlock (:kind (first (outline/sections (outline/parse (str "```\n" content "```")))))))
    (let [target-id (random-uuid)
          second-block (group target-id "Second")
          source (outline/parse (str second-block "\n" content))
          reordered (outline/transfer {"a" source} "a" outer "a" target-id)]
      (is (= [outer inner target-id] (mapv :id (:groups (outline/parse (reordered "a")))))))))

(deftest links-to-files-without-text
  (rehearsal
   (fn [root]
     (files/with-store root c/other-memory
       (fn [c]
         (let [upload! (fn [path] (files/save! c "editor" (-> (edit (files/head c) path nil) (dissoc :text) (assoc :base64 "AAEC"))))
               note "[[Docs/Letter.pdf|letter]] [same](Letter.pdf) ![dot](<My dot.png>) ![dot](My%20dot.png) ![[Docs/My dot.png]] ![none](None.png) ![web](https://example.com/Letter.pdf) [[Docs/None.pdf]]"]
           (upload! "Docs/Letter.pdf") (upload! "Docs/My dot.png")
           (files/save! c "editor" (edit (files/head c) "Docs/Note.md" note))
           (is (= {"wiki:Docs/Letter.pdf" {:path "Docs/Letter.pdf"} "url:Letter.pdf" {:path "Docs/Letter.pdf"}
                   "url:My%20dot.png" {:path "Docs/My dot.png"} "wiki:Docs/My dot.png" {:path "Docs/My dot.png"} "wiki:Docs/None.pdf" nil "url:None.png" nil}
                  (dissoc (get-in (files/browse c {:path "Docs/Note.md"}) [:document :destinations]) "url:My dot.png")))
           (is (= {:path "Docs/My dot.png"} (get-in (files/browse c {:path "Docs/Note.md"}) [:document :destinations "url:My dot.png"])))))))))

(deftest portable-links-and-temporal-renames
  (rehearsal
   (fn [root]
     (files/with-store root c/other-memory
       (fn [c]
         (let [write! #(files/save! c "editor" (edit (files/head c) %1 %2))
               block (id)
               page "Docs/Method.md"
               target #(get-in (files/browse c {:path "Index.md"}) [:document :destinations (str "wiki:" %)])
               _ (write! page (str "---\naliases: [Counting]\n---\n# Method\n\nNotes ^sample\n\nMeasure ^" block "\n"))
               _ (write! "Index.md" "[[Method]] [[Counting|count]] [[Docs/Method#^sample]] [[Docs/Method#Method]] `[[Method]]`")
               prior (files/head c)
               cid (str (d/commit-id @c))
               ms (:published-at (files/knowledge c {:path page}))
               rename! #(arrange/write! c "editor" {:kind "move" :op :arrange-files :files [{:path page :destination %}]
                                                     :basis (files/head c) :command (id)})]
           (write! "Else.md" (str "[[#^" block "]] [[Else#^" block "]]"))
           (is (every? (comp nil? :resolved) (:references (files/knowledge c {:path "Else.md"}))))
           (write! "Sub/Read.md" "[read](../Docs/Method.md#^sample) and `[example](../Docs/Method.md)`")
           (is (= {:path page} (target "Counting") (target "Method")))
           (is (= "^sample" (:fragment (target "Docs/Method#^sample"))))
           (is (= "Method" (:fragment (target "Docs/Method#Method"))))
           (write! "Other/Method.md" "---\naliases: [Counting]\n---\nDifferent ^sample\n")
           (is (= #{page "Other/Method.md"}
                  (set (map :path (:matches (files/knowledge c {:alias "Counting"}))))))
           (is (= [{:path page}] (:matches (files/knowledge c {:alias "Counting" :revision prior}))))
           (is (= :invalid (result #(files/knowledge c {:alias "Counting" :path page}))))
           (let [base (kg/at @c prior)
                 impact (kg/link-impact base @c #{"Index.md"} "Index.md")
                 delta (into {} (map (juxt :link :status)) (:links impact))]
             (is (= :unresolved (delta "Counting")))
             (is (= :unresolved (delta "Method")))
             (is (not (contains? delta "Docs/Method#Method")))
             (is (some #{"Index.md"} (:related (kg/link-impact base @c #{page} page)))))
           (is (nil? (target "Counting")))
           (is (nil? (target "Method")))
           (is (= :conflict (result #(rename! "Other/Method.md"))))
           (is (= :conflict (result #(rename! "New/Procedure.md"))))
           (write! "Index.md" "[[Docs/Method#^sample]] [[Docs/Method#Method]] `[[Method]]`")
           (is (:receipt (rename! "New/Procedure.md")))
           (is (= "New/Procedure.md" (get-in (files/knowledge c {:identity block}) [:root :file])))
           (is (= "[[New/Procedure.md#^sample]] [[New/Procedure.md#Method]] `[[Method]]`"
                  (:text (files/document c {:path "Index.md"}))))
           (is (= "[read](../New/Procedure.md#^sample) and `[example](../Docs/Method.md)`"
                  (:text (files/document c {:path "Sub/Read.md"}))))
           (doseq [s [{:revision prior} {:as-of ms} {:db-commit cid}]]
             (let [r (files/knowledge c (assoc s :identity block))]
               (is (= page (get-in r [:root :file])))
               (is (= prior (:revision r)))))
           (is (= :missing (result #(files/knowledge c {:path page :as-of 0}))))
           (is (= :invalid (result #(files/knowledge c {:path page :as-of ms :revision prior}))))))))))


(deftest unsupported-relocations-are-atomic
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [c]
         (let [write! #(files/save! c "editor" (edit (files/head c) %1 %2))
               block (id)]
           (write! "Other.md" "Different ^sample")
           (write! "Links.md" "[[Note#^sample]] [[Note#Heading]]")
           (doseq [body ["See [[#^sample]]" "Local ^sample" "# Heading" "[read](relative.md)"]]
             (write! "Note.md" (str "Here ^sample\n\n<!-- simmis:block " block " -->\n\n"
                                    body "\n\n<!-- /simmis:block -->\n"))
             (let [basis (files/head c)]
               (is (= :invalid (result #(block/write! c "editor"
                                                    {:op :edit-block :kind "move" :identity block
                                                     :path "Note.md" :destination "Other.md"
                                                     :command (id) :basis basis}))))
               (is (= basis (files/head c)))))))))))

(deftest published-prefix-search
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [c]
         (let [query #(mapv :path (:files (finder/find-files @c (finder/words %))))
               path "Cases/Review.md"]
           (files/save! c "editor" (edit "empty" path "# Montréal

Awaiting receipt"))
           (is (= [path] (query "MONTRÉ rec")))
           (is (= [path] (query "cases rev")))
           (is (empty? (query "unknown receipt")))
           (let [pinned @c
                 rev (files/head c)
                 block (id)]
             (is (= (files/search c ["montré" "rec"] nil)
                    (files/knowledge c {:query "MONTRÉ rec" :revision rev})))
             (doseq [bad [{:query "!!!"} {:query "x" :alias "x"} {:query "y" :path path}
                          {:query "x" :as-of 1} {:query (apply str (repeat 129 "x"))}]]
               (is (= :invalid (result #(files/knowledge c bad)))))
             (files/save! c "editor" (edit (files/head c) path
                                        (str "<!-- simmis:block " block " -->\n\nSigned\n\n<!-- /simmis:block -->\n")))
             (is (= :stale (result #(files/knowledge c {:query "signed" :revision rev}))))
             (is (empty? (query "receipt")))
             (is (= path (get-in (finder/find-files pinned ["receipt"]) [:files 0 :path])))
             (is (= block (get-in (finder/find-files @c ["sign"]) [:files 0 :block])))))))
     (files/with-store root c/memory
       (fn [c]
         (is (empty? (:files (finder/find-files @c ["receipt"]))))
         (is (= "Cases/Review.md" (get-in (finder/find-files @c ["signed"]) [:files 0 :path]))))))))

(deftest workflow-bundle-is-one-published-folder
  (rehearsal
   (fn [root]
     (files/with-store root (id)
       (fn [c]
         (let [save! #(files/save! c "owner" (edit (files/head c) %1 %2))
               task (pr-str {:title "Test" :task "Copy /docs/case.md to /out/result.md"
                             :profile "developer" :params {} :capture ["/out"] :outputs ["/out/result.md"]})
               folder "workflows/demo/"]
           (is (thrown? Exception (workflow/from-memory @c "../demo")))
           (is (thrown? Exception (workflow/from-memory @c "demo")))
           (doseq [[path body] {"workflow.edn" task
                                "checker.clj" "(ns checker) (defn check [_] {:checks {:yes true} :reward 1.0})"
                                "fixtures/docs/case.md" "first"}]
             (is (:receipt (save! (str folder path) body))))
           (is (:receipt (save! "workflows/demo-extra/secret.md" "unrelated")))
           (let [snapshot @c
                 a (workflow/from-memory snapshot "demo")]
             (is (= (files/head c) (:memory-revision a)))
             (is (= #{"workflow.edn" "checker.clj" "fixtures/docs/case.md"} (set (keys (:files a)))))
             (is (:receipt (save! (str folder "fixtures/docs/case.md") "second")))
             (is (= a (workflow/from-memory snapshot "demo")))
             (is (not= (:id a) (:id (workflow/from-memory @c "demo")))))))))))
