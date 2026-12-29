(ns is.simm.desktop.git-server-test
  "People who use nothing but `git`."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git-server]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.git-exchange :as exchange]
            [is.simm.desktop.operations :as ops]
            [is.simm.schema.managed :as managed]
            [datahike.api :as d])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.util.concurrent Executors]))

(defn- with-http
  "Serve `handler` as the desktop does and call `(f port)`."
  [handler f]
  (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
    (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 8)]
      (.setExecutor server executor)
      (.createContext server "/" (reify HttpHandler
                                   (handle [_ exchange]
                                     (git-server/exchange! handler ^HttpExchange exchange "https://simmis.example"))))
      (.start server)
      (try (f (.getPort (.getAddress server))) (finally (.stop server 0) (.shutdownNow executor))))))

(defn- git
  "Run git in `dir` as `who`. Returns what it said, and whether it worked."
  [dir who & args]
  (let [{:keys [exit out err]}
        (apply shell/sh (concat ["git"] args
                                [:dir (str dir)
                                 :env {"GIT_ASKPASS" "/bin/false" "PATH" (System/getenv "PATH") "HOME" (str dir) "GIT_TERMINAL_PROMPT" "0" "LC_ALL" "C"
                                       "GIT_CONFIG_NOSYSTEM" "1"
                                       "GIT_AUTHOR_NAME" who "GIT_AUTHOR_EMAIL" (str (str/lower-case who) "@laptop.invalid")
                                       "GIT_COMMITTER_NAME" who "GIT_COMMITTER_EMAIL" (str (str/lower-case who) "@laptop.invalid")}]))]
    {:ok? (zero? exit) :said (str out err)}))

(defn- git! [dir who & args]
  (let [{:keys [ok? said]} (apply git dir who args)]
    (is ok? (str (str/join " " args) "\n" said))
    said))

(defn- write! [dir path text]
  (let [file (io/file dir path)] (io/make-parents file) (spit file text)))

(defn- commit! [dir who message files]
  (doseq [[path text] files] (write! dir path text))
  (git! dir who "add" "-A")
  (git! dir who "commit" "-q" "-m" message))

(defn- save! [host actor memory path text]
  (let [conn ((:file-conn host) memory)]
    (files/save! conn actor {:command (c/id) :basis (files/head conn) :path path :text text})))

(defn- source [host memory path]
  (let [conn ((:file-conn host) memory)] (files/source conn path (files/head conn))))

(defn- token! [host actor] (:token (c/do! host actor :create-token {:name "Laptop"})))
(defn- url [port host actor memory token]
  (let [title (some #(when (= memory (:id %)) (:title %)) (mapcat :memories (c/directory host actor)))]
    (str "http://someone:" token "@127.0.0.1:" port (git-server/address {:id memory :title title}))))
(defn- proposals [host actor] (:proposals (ops/invoke! host actor :rooms {})))
(defn- proposal! [host actor {:keys [memory id]}]
  (:proposal (c/call! host actor :read-proposal {:memory memory :proposal id})))
(defn- decide [host actor {:keys [memory id tip]} decision]
  (ops/invoke! host actor :decide-proposal {:command (c/id) :memory memory :proposal id :tip tip :decision decision}))

(defn- book! [host actor op args]
  (ops/invoke! host actor op (merge {:room c/room :memory c/memory :generation 1}
                                    (when-not (= :book-report op) {:command (c/id)}) args)))
(defn- entry! [host actor lines]
  (book! host actor :post-entry {:date "2026-12-01" :note "Fair" :lines lines}))

(defn- large-request [handler token path method body headers]
  (let [{:keys [status body headers]}
        (handler {:uri path :request-method method :origin "https://simmis.example"
                  :headers (assoc headers "authorization" (str "Bearer " token))
                  :body (when body (java.io.ByteArrayInputStream. (.getBytes ^String body "UTF-8")))})]
    [status (when body (slurp body)) headers]))

(deftest large-files-belong-to-one-shared-repository
  (c/with-rooms {:peers ["Bob"]}
    (fn [{owner :owner [bob] :peers :keys [open]}]
      (let [memory (c/id)
            path (str (git-server/address {:id memory}) "/info/lfs/objects/")
            oid "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            object (str path oid)
            review (str/replace path ".git/" "-review.git/")
            upload (str "{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" oid "\",\"size\":3}]}")
            attach (fn [host permission]
                     (c/do! host owner :link-memory {:destination c/room :memory memory
                                                     :mode "attach" :permission permission}))]
        (open
          (fn [host]
            (c/do! host owner :create-memory {:command memory :title "Videos"})
            (attach host "read")
            (let [request (partial large-request (git-server/handler host))
                  token (token! host bob)
                  put! #(first (request token object :put % {"content-length" "3"}))]
              (is (= 401 (first (request "unknown" object :get nil {}))))
              (is (= 403 (first (request token (str path "batch") :post upload {}))))
              (is (= 403 (put! "abc")))
              (attach host "propose")
              (let [[status result] (request token (str path "batch") :post upload {})]
                (is (= 200 status))
                (is (str/includes? result (str "https://simmis.example" object))))
              (is (= 413 (first (request token object :put "" {"content-length" (str (inc contract/max-large-bytes))}))))
              (is (= 422 (put! "xyz")))
              (is (= 404 (first (request token object :get nil {}))))
              (is (= 200 (put! "abc")))
              (is (empty? (proposals host owner)) "Uploading bytes alone publishes no branch")
              (attach host "read"))))
        (open
          (fn [host]
            (let [request (partial large-request (git-server/handler host))
                  token (token! host bob)
                  reviewer (token! host owner)
                  conn ((:file-conn host) memory)
                  get-file #(first (request token object :get nil {}))]
              (is (= [200 "abc"] (take 2 (request token object :get nil {}))))
              (is (= [206 "bc"] (take 2 (request token object :get nil {"range" "bytes=1-"}))))
              (is (= [200 nil] (take 2 (request token object :head nil {}))))
              (is (= 404 (first (request reviewer (str (git-server/address {:id c/memory}) "/info/lfs/objects/" oid)
                                         :get nil {}))) "another Memory has its own store")
              (testing "reviewers may fetch shared bytes but never upload through the review address"
                (let [batch (str review "batch") file (str review oid)
                      download (str/replace upload "upload" "download")
                      [status result] (request reviewer batch :post download {})]
                  (is (= 200 status))
                  (is (str/includes? result (str "https://simmis.example" file)))
                  (is (= [206 "bc"] (take 2 (request reviewer file :get nil {"range" "bytes=1-"}))))
                  (is (= 404 (first (request token file :get nil {}))))
                  (is (= 403 (first (request reviewer batch :post upload {}))))
                  (is (= 403 (first (request reviewer file :put "abc" {"content-length" "3"}))))))
              (save! host owner memory "Note.md" "Private")
              (is (:receipt (arrange/write! conn owner {:op :arrange-files :kind "hide" :command (c/id)
                                                        :basis (files/head conn) :files [{:path "Note.md"}]})))
              (is (= 403 (get-file)))
              (is (= 403 (first (request reviewer (str review oid) :get nil {}))))
              (is (= 403 (first (request token (str path "batch") :post upload {})))))))))))

(deftest two-people-with-git-alone
  (c/with-rooms {:owner-name "Ada" :peers ["Bob"]}
    (fn [{owner :owner [bob] :peers :keys [open root]}]
      (let [memory c/memory laptops (io/file root "laptops") a (io/file laptops "ada") b (io/file laptops "bob")
            tokens (atom nil)]
        (.mkdirs laptops)
        (open
         (fn [host]
           (save! host owner memory "Budget.md" "# Budget\n\n100\n")
           (save! host owner memory "Plan.md" "# Plan\n\nSee [[Budget]].\n")
           (reset! tokens [(token! host owner) (token! host bob)])
           (is (:receipt (book! host owner :create-book {:title "Fair" :currency "CAD"})))
           (is (:receipt (entry! host owner "Assets:Bank 100\nEquity:Owner -100")))
           (with-http (git-server/handler host)
             (fn [port]
               (let [[ada-url bob-url] (map #(url port host %1 memory %2) [owner bob] @tokens)]
                 (git! laptops "Ada" "clone" "-q" ada-url "ada")
                 (git! laptops "Bob" "clone" "-q" bob-url "bob")
                 (testing "a clone has the history, with names but without addresses of people"
                   (is (= "# Budget\n\n100\n" (slurp (io/file b "Budget.md"))))
                   (is (= (str "Ada <" owner "@people.simmis.invalid> Save Plan.md\n"
                               "Ada <" owner "@people.simmis.invalid> Save Budget.md\n")
                          (git! b "Bob" "log" "--format=%an <%ae> %s"))))
                 (testing "main takes no push"
                   (commit! b "Bob" "Raise the budget" {"Budget.md" "# Budget\n\n120\n"})
                   (let [{:keys [ok? said]} (git b "Bob" "push" "origin" "HEAD")]
                     (is (not ok?))
                     (is (str/includes? said "main changes through proposals"))))
                 (testing "a pushed branch is a proposal"
                   (git! b "Bob" "checkout" "-q" "-b" "raise-budget")
                   (let [said (git! b "Bob" "push" "-q" "-u" "origin" "raise-budget")
                         [{:keys [id] :as row}] (proposals host owner)]
                     (is (str/includes? said "remote: Proposal opened: Raise the budget"))
                     (is (str/includes? said (str "https://simmis.example/#proposal=" memory "/" id)))
                     (is (= {:title "Raise the budget" :branch "raise-budget" :status :open :author-name "Bob" :version 1 :decide? true}
                            (select-keys row [:title :branch :status :author-name :version :decide?])))
                     (is (= "# Budget\n\n100\n" (source host memory "Budget.md")) "nothing changed yet")
                     (is (false? (:decide? (first (proposals host bob)))))
                     (is (= :denied (:error (decide host bob row "accepted"))) "a member may not accept")
                     (let [{:keys [changes commits merge thread]} (proposal! host owner row)]
                       (is (= [{:path "Budget.md" :change :modified :before "# Budget\n\n100\n" :after "# Budget\n\n120\n"}]
                              (map #(dissoc % :size :comparison :main) changes)))
                       (is (= :lines (:format (:comparison (first changes)))))
                       (is (= ["Budget.md"] (map :path (:changes (:proposal (c/call! host owner :read-proposal
                                                                             {:memory memory :proposal id :path "Budget.md"}))))))
                       (is (= [["Raise the budget" "Bob"]] (map (juxt :title :author-name) commits)))
                       (is (= {:files {"Budget.md" {:changes [{:kind :section :name "Budget" :change :edited}] :affected []}}
                               :uses [] :more? false}
                              (:effects (c/call! host owner :read-proposal {:memory memory :proposal id :effects true}))))
                       (let [route (some (fn [{:keys [id memories]}]
                                           (some #(when (= memory (:id %)) {:room id :memory memory :generation (:generation %)}) memories))
                                         (c/directory host bob))
                             answer (ops/invoke! host bob :code (assoc route :question "uses" :name "Budget.md"))]
                         (is (= [["Plan.md" "Plan"]] (map (juxt :path :name) (:rows answer))))
                         (is (= (files/head ((:file-conn host) memory)) (:revision answer))))
                       (is (= {:state :ready} merge))
                       (testing "the page says what is missing, and to whom one can turn"
                         (is (= [{:need :agreement :yours? true}] (:missing (proposal! host owner row))))
                         (is (= [{:need :agreement :yours? false :people ["Ada"]}] (:missing (proposal! host bob row)))))
                       (is (some #(= thread (:id %)) (:chat (ops/invoke! host bob :workspace {:room c/room}))) "the room hears of it"))))
                 (testing "another push is another version, and what was reviewed is what gets accepted"
                   (let [[reviewed] (proposals host owner)]
                     (commit! b "Bob" "Explain it" {"Plan.md" "# Plan\n\nSee [[Budget]], raised for the fair.\n"})
                     (is (str/includes? (git! b "Bob" "push" "-q") "Version 2 of the proposal"))
                     (is (= :stale (:error (decide host owner reviewed "accepted"))))
                     (save! host owner memory "Notes.md" "Meanwhile\n")
                     (let [[row] (proposals host owner)]
                       (is (:receipt (decide host owner row "accepted")))
                       (is (:receipt (decide host owner row "accepted")) "a repeated decision is the same one")
                       (is (= :decided (:error (decide host owner row "rejected")))))
                     (is (= "# Budget\n\n120\n" (source host memory "Budget.md")))
                     (is (= "Meanwhile\n" (source host memory "Notes.md")))
                     (testing "and leaves the business book of the Memory alone"
                       (is (= 1 (:entries (book! host owner :book-report {:view "journal"}))))
                       (is (:receipt (entry! host owner "Expenses:Other 20\nAssets:Bank -20")))
                       (is (= :unbalanced (:error (entry! host owner "Expenses:Other 20\nAssets:Bank -19")))))
                     (is (= [:accepted "Ada"] ((juxt :status :decided-name) (first (proposals host bob)))))))
                 (testing "accepting keeps the commits, so that Git knows them"
                   (git! b "Bob" "checkout" "-q" "main")
                   (git! b "Bob" "reset" "-q" "--hard" "origin/main")
                   (git! b "Bob" "pull" "-q" "--ff-only")
                   (is (str/includes? (git! b "Bob" "branch" "--merged") "raise-budget"))
                   (is (= "Ada|Raise the budget\nBob|Explain it\nBob|Raise the budget\n"
                          (->> (str/split-lines (git! b "Bob" "log" "--format=%an|%s" "--topo-order" "-6"))
                               (remove #(str/includes? % "Save ")) (map #(str % "\n")) (apply str))))
                   (git! b "Bob" "fsck" "--full" "--strict"))
                 (testing "a branch that is gone is a withdrawn proposal"
                   (git! b "Bob" "checkout" "-q" "-b" "idea")
                   (commit! b "Bob" "An idea" {"Idea.md" "Maybe\n"})
                   (git! b "Bob" "push" "-q" "origin" "idea" "-o" "title=Think about it" "-o" "description=Not urgent")
                   (is (= ["Think about it" "Not urgent"]
                          ((juxt :title :text) (proposal! host owner (first (proposals host owner))))))
                   (is (str/includes? (git! b "Bob" "push" "-q" "origin" "--delete" "idea") "Proposal withdrawn: Think about it"))
                   (is (= :withdrawn (:status (first (proposals host owner))))))
                 (testing "both change the same line"
                   (git! a "Ada" "pull" "-q")
                   (git! a "Ada" "checkout" "-q" "-b" "cut")
                   (commit! a "Ada" "Cut the budget" {"Budget.md" "# Budget\n\n80\n"})
                   (git! a "Ada" "push" "-q" "origin" "cut")
                   (git! b "Bob" "checkout" "-q" "main")
                   (git! b "Bob" "checkout" "-q" "-b" "more")
                   (commit! b "Bob" "Raise it again" {"Budget.md" "# Budget\n\n150\n"})
                   (git! b "Bob" "push" "-q" "origin" "more")
                   (let [by-branch #(some (fn [p] (when (= % (:branch p)) p)) (proposals host owner))]
                     (is (:receipt (decide host owner (by-branch "cut") "accepted")))
                     (is (= :conflict (:error (decide host owner (by-branch "more") "accepted"))))
                     (is (= {:state :conflict :paths ["Budget.md"]}
                            (select-keys (:merge (proposal! host owner (by-branch "more"))) [:state :paths])))
                     (is (= [{:need :conflict :paths ["Budget.md"]} {:need :agreement :yours? true}]
                            (:missing (proposal! host owner (by-branch "more")))))
                     (git! b "Bob" "fetch" "-q")
                     (is (not (:ok? (git b "Bob" "merge" "origin/main"))))
                     (commit! b "Bob" "Settle on 110" {"Budget.md" "# Budget\n\n110\n"})
                     (git! b "Bob" "push" "-q" "origin" "more")
                     (is (= :ready (:state (:merge (proposal! host owner (by-branch "more"))))))
                     (is (:receipt (decide host owner (by-branch "more") "accepted")))
                     (is (= "# Budget\n\n110\n" (source host memory "Budget.md")))))
                 (git! b "Bob" "checkout" "-q" "-b" "after-restart" "origin/main")
                 (commit! b "Bob" "Before the restart" {"Later.md" "One\n"})
                 (git! b "Bob" "push" "-q" "origin" "after-restart"))))))
        (open
         (fn [host]
           (with-http (git-server/handler host)
             (fn [port]
               (let [bob-url (url port host bob memory (second @tokens))]
                 (git! b "Bob" "remote" "set-url" "origin" bob-url)
                 (testing "a restart keeps proposals and tokens"
                   (is (= ["Before the restart" :open] ((juxt :title :status) (first (proposals host owner)))))
                   (commit! b "Bob" "After it" {"Later.md" "Two\n"})
                   (is (str/includes? (git! b "Bob" "push" "-q" "origin" "after-restart") "Version 2"))
                   (is (:receipt (decide host owner (first (proposals host owner)) "accepted")))
                   (is (= "Two\n" (source host memory "Later.md"))))
                 (testing "access that ended"
                   (c/do! host owner :remove-member {:room c/room :person bob})
                   (is (empty? (proposals host bob)))
                   (is (str/includes? (:said (git b "Bob" "fetch")) "not found"))
                   (c/do! host owner :add-member {:room c/room :person bob})
                   (git! b "Bob" "fetch" "-q")
                   (let [token (:id (first (:tokens (:personal (:settings (ops/invoke! host bob :rooms {}))))))]
                     (is (= :denied (c/refused host owner :revoke-token {:token token})) "not somebody else's")
                     (c/do! host bob :revoke-token {:token token}))
                   (is (str/includes? (:said (git b "Bob" "fetch")) "Authentication failed"))))))))))))

(deftest what-a-memory-refuses
  (c/with-rooms {:owner-name "Ada" :peers ["Eve"]}
    (fn [{owner :owner [eve] :peers :keys [open root]}]
      (let [memory c/memory wc (io/file root "wc")]
        (open
         (fn [host]
           (save! host owner memory "Plan.md" "# Plan\n")
           (with-http (git-server/handler host)
             (fn [port]
               (let [remote (url port host owner memory (token! host owner))
                     push (fn [branch] (:said (git wc "Ada" "push" "-q" "origin" (str "HEAD:" branch))))
                     again! #(git! wc "Ada" "reset" "-q" "--hard" "origin/main")
                     state #(let [p (some (fn [p] (when (= % (:branch p)) p)) (proposals host owner))]
                              [(get-in (proposal! host owner p) [:merge :reason]) (:error (decide host owner p "accepted"))])]
                 (git! root "Ada" "clone" "-q" remote "wc")
                 (testing "typed records"
                   (commit! wc "Ada" "Edit a type" {"Collections/People.edn" "{}"})
                   (is (str/includes? (push "types") "Collections/People.edn defines what records hold"))
                   (is (= [:managed :managed] (state "types")))
                   (again!))
                 (testing "links out of the Memory"
                   (java.nio.file.Files/createSymbolicLink (.toPath (io/file wc "passwd")) (.toPath (io/file "/etc/passwd"))
                                                           (make-array java.nio.file.attribute.FileAttribute 0))
                   (commit! wc "Ada" "A link" {})
                   (is (str/includes? (push "link") "passwd is a symbolic link"))
                   (is (= [:special :special] (state "link")))
                   (again!))
                 (testing "a history of its own"
                   (git! wc "Ada" "checkout" "-q" "--orphan" "other")
                   (commit! wc "Ada" "Elsewhere" {"Other.md" "Other\n" "Plan.md" "# Another plan\n"})
                   (is (str/includes? (push "other") "conflicts with main in Plan.md"))
                   (is (= [:conflict :conflict] (state "other")))
                   (git! wc "Ada" "rm" "-q" "Plan.md")
                   (commit! wc "Ada" "Without the plan" {})
                   (push "other")
                   (is (= [nil nil] (state "other")))
                   (is (= "Other\n" (source host memory "Other.md"))))
                 (is (str/includes? (:said (git wc "Ada" "push" "origin" "HEAD:refs/tags/v1")) "takes only branches"))
                 (is (= "# Plan\n" (source host memory "Plan.md")))
                 (testing "a stranger learns nothing"
                   (let [token (token! host eve)]
                     (c/do! host owner :remove-member {:room c/room :person eve})
                     (is (str/includes? (:said (git root "Eve" "clone" (str/replace remote #"://[^@]*@" (str "://eve:" token "@")) "eve"))
                                        "not found"))
                     (is (empty? (proposals host eve)))
                     (doseq [p (proposals host owner)]
                       (is (= :denied (:error (ops/invoke! host eve :read-proposal {:memory memory :proposal (:id p)}))))
                       (is (= :denied (:error (decide host eve p "rejected"))))))))))))))))

(deftest records-in-a-clone
  (c/with-rooms {:owner-name "Ada"}
    (fn [{owner :owner :keys [open root]}]
      (let [memory c/memory wc (io/file root "wc")
            [person matter] (repeatedly random-uuid)]
        (open
         (fn [host]
           (let [conn ((:file-conn host) memory)
                 _ (collections/write! conn owner {:command (c/id) :basis "empty" :memory memory :op :install-crm :path managed/path})
                 {:keys [ids] :as definition} (managed/read-definition conn (files/head conn))
                 entity (fn [id roles values body]
                          (managed/record-text definition id {:roles (set (map ids roles)) :body body
                                                              :values (update-keys values ids)}))
                 binding-of (fn [k] (get-in (managed/compile-definition definition) [:bindings k]))
                 names #(set (d/q '[:find [?v ...] :in $ ?a :where [_ ?a ?v]] @conn (binding-of :party/name)))]
             (with-http (git-server/handler host)
               (fn [port]
                 (let [remote (url port host owner memory (token! host owner))
                       push! (fn [branch message files]
                               (git! wc "Ada" "fetch" "-q")
                               (git! wc "Ada" "checkout" "-q" "-B" branch "origin/main")
                               (commit! wc "Ada" message files)
                               (git! wc "Ada" "push" "-q" "-f" "origin" branch))
                       row (fn [branch] (some #(when (= [branch :open] ((juxt :branch :status) %)) %) (proposals host owner)))
                       accept! #(let [p (row %) merge (:merge (proposal! host owner p))]
                                   (is (= {:state :ready} merge))
                                   (is (:receipt (decide host owner p "accepted"))))
                       refused #(let [p (row %)] [(:reason (:merge (proposal! host owner p))) (:error (decide host owner p "accepted"))])]
                   (git! root "Ada" "clone" "-q" remote "wc")
                   (testing "new records that refer to each other"
                     (push! "add" "Add a matter"
                            {(managed/record-path matter) (entity matter [:matter] {:matter/title "Lease" :matter/client person} "")
                             (managed/record-path person) (entity person [:person] {:party/name "Maya"} "Met at the fair.\n")})
                     (is (empty? (names)))
                     (accept! "add")
                     (is (= #{"Maya"} (names)))
                     (is (= person (get-in (d/entity @conn [:simmis.row/id matter]) [(binding-of :matter/client) :simmis.row/id]))))
                   (testing "a change replaces what queries find"
                     (push! "rename" "Rename" {(managed/record-path person) (entity person [:person] {:party/name "Maja"} "Met at the fair.\n")})
                     (accept! "rename")
                     (is (= #{"Maja"} (names))))
                   (testing "what does not fit"
                     (push! "wrong" "Wrong" {(managed/record-path (random-uuid)) (entity (random-uuid) [:person] {:party/name "Kim"} "")})
                     (is (= [:record :record] (refused "wrong")))
                     (push! "strange" "Strange" {(managed/record-path (random-uuid)) "Just text\n"})
                     (is (= [:record :record] (refused "strange")))
                     (git! wc "Ada" "checkout" "-q" "-B" "gone" "origin/main")
                     (io/delete-file (io/file wc (managed/record-path person)))
                     (commit! wc "Ada" "Remove a person" {})
                     (git! wc "Ada" "push" "-q" "origin" "gone")
                     (is (= [:managed :managed] (refused "gone"))))
                   (testing "types on a page that is kept anywhere"
                     (let [page (fn [header text]
                                  (managed/page-text definition "Staff/Kim.md" header (java.util.UUID. 0 7)
                                                     {:roles #{(ids :person)} :values {(ids :party/name) "Kim"} :body text}))
                           text (page "---\nowner: Ada\n---\n" "Rows.\n\n\n\nSails.\n")
                           boat (random-uuid)]
                       (push! "kim" "Add Kim" {"Staff/Kim.md" text})
                       (accept! "kim")
                       (is (= #{"Kim" "Maja"} (names)))
                       ;; Its header and its text are merged like those of any page.
                       (push! "text" "Text" {"Staff/Kim.md" (str/replace text "Sails." "Sails well.")})
                       (push! "name" "Name" {"Staff/Kim.md" (str/replace text "\"Kim\"" "\"Kim K.\"")})
                       (push! "bad" "No name" {"Staff/Kim.md" (str/replace text "\"Kim\"" "7")})
                       (is (= :record (first (refused "bad"))))
                       (accept! "text")
                       (accept! "name")
                       (is (= #{"Kim K." "Maja"} (names)))
                       (is (str/ends-with? (files/source conn "Staff/Kim.md" (files/head conn)) "Rows.\n\n\n\nSails well.\n"))
                       (push! "boat" "Kim's boat" {(managed/record-path boat) (entity boat [:matter] {:matter/title "Boat" :matter/client (java.util.UUID. 0 7)} "")})
                       (accept! "boat")
                       (git! wc "Ada" "fetch" "-q")
                       (git! wc "Ada" "checkout" "-q" "-B" "used" "origin/main")
                       (io/delete-file (io/file wc "Staff/Kim.md"))
                       (commit! wc "Ada" "Remove Kim" {})
                       (is (str/includes? (git! wc "Ada" "push" "-q" "origin" "used")
                                          (str "Staff/Kim.md is still used by " (managed/record-path boat))))
                       (is (= [:referenced :referenced] (refused "used")))))
                   (testing "both sides change one record, though not the same line"
                     (push! "ours" "Longer note" {(managed/record-path person) (entity person [:person] {:party/name "Maja"} "Met at the fair.\n\n\n\nAnd again.\n")})
                     (push! "theirs" "Other name" {(managed/record-path person) (entity person [:person] {:party/name "Maia"} "Met at the fair.\n")})
                     (accept! "ours")
                     (is (= [:conflict :conflict] (refused "theirs"))))))))))))))

(deftest an-agents-branch
  (c/with-rooms {:owner-name "Ada" :peers ["Bob"]}
    (fn [{owner :owner [bob] :peers :keys [open root]}]
      (let [memory c/memory wc (io/file root "wc")
            bytes-of #(.getBytes ^String % "UTF-8")
            rejected (atom nil)
            seen (atom nil)]
        (open
         (fn [host]
           (save! host owner memory "Plan.md" "# Plan\n\nOne\n")
           (let [conn ((:file-conn host) memory)
                 basis (files/head conn)
                 propose! (fn [from files & [more]]
                            (git-server/propose! host owner memory
                                                 (merge {:from from :branch "scout/fair" :files (update-vals files #(some-> % bytes-of))
                                                         :message "Plan the fair" :author "scout <scout@agents.simmis.invalid>"
                                                         :agent "scout" :room c/room :run (c/id)} more)))
                 first-version (propose! {:revision basis} {"Plan.md" "# Plan\n\nOne\nTwo\n" "src/fair.clj" "(def stands 3)\n"})
                 row #(some (fn [p] (when (= % (:id p)) p)) (proposals host owner))]
             (is (= {:event :opened :branch "scout/fair" :title "Plan the fair" :version 1 :agent "scout" :paths ["Plan.md" "src/fair.clj"]}
                    (select-keys first-version [:event :branch :title :version :agent :paths])))
             (is (= basis (files/head conn)) "the Memory is as it was")
             (is (= {:state :ready} (:merge (proposal! host owner (row (:id first-version))))))
             (testing "only reviewers see it"
               (is (empty? (proposals host bob)))
               (is (= :denied (:error (ops/invoke! host bob :read-proposal {:memory memory :proposal (:id first-version)}))))
               (is (= :denied (:error (decide host bob first-version "rejected")))))
             (with-http (git-server/handler host)
               (fn [port]
                 (let [review #(str/replace % #"\.git$" "-review.git")
                       shared (url port host owner memory (token! host owner))]
                   (is (str/includes? (:said (git root "Bob" "clone" (review (url port host bob memory (token! host bob))) "no")) "not found"))
                   (is (not (str/includes? (git! root "Ada" "ls-remote" shared) "scout/fair")))
                   (git! root "Bob" "clone" "-q" (url port host bob memory (token! host bob)) "reader")
                   (testing "a reviewer checks the branch out, fixes it and pushes"
                     (git! root "Ada" "clone" "-q" "-b" "scout/fair" (review shared) "wc")
                     (is (= "scout|Plan the fair" (str/trim (git! wc "Ada" "log" "-1" "--format=%an|%s"))))
                     (commit! wc "Ada" "Four stands" {"src/fair.clj" "(def stands 4)\n"})
                     (is (str/includes? (git! wc "Ada" "push" "-q") "Version 2 of the proposal: Plan the fair"))
                     (is (= [[1 "scout"] [2 nil]] (map (juxt :number :agent) (:versions (proposal! host owner (row (:id first-version))))))))
                   (testing "the agent goes on from there"
                     (let [{:keys [tip id]} (row (:id first-version))
                           third (propose! {:oid tip} {"src/fair.clj" "(def stands 5)\n"} {:proposal id})]
                       (is (= [id 3 :updated] ((juxt :id :version :event) third)))
                       (git! wc "Ada" "pull" "-q" "--ff-only")
                       (is (= "(def stands 5)\n" (slurp (io/file wc "src/fair.clj"))))
                       (testing "what it made of an older version is not lost"
                         (let [late (propose! {:oid tip} {"src/fair.clj" "(def stands 6)\n"} {:proposal id})]
                           (is (= ["scout/fair-2" :opened] ((juxt :branch :event) late)))
                           (reset! rejected (:tip late))
                           (is (:receipt (decide host owner late "rejected")))))
                       (testing "another proposal builds on it"
                         (let [child (propose! {:oid (:tip third)} {"src/more.clj" "(def more true)\n"} {:parent (parse-uuid id) :title "More"})
                               found (proposal! host owner child)]
                           (is (= ["src/more.clj"] (map :path (:changes found))))
                           (is (= {:id id :title "Plan the fair" :status :open} (:builds-on found)))
                           (is (= :parent (:error (decide host owner child "accepted"))))
                           (is (:receipt (decide host owner third "accepted")))
                           (is (:receipt (decide host owner child "accepted")))
                           (is (= "(def stands 5)\n" (source host memory "src/fair.clj")))
                           (is (= "(def more true)\n" (source host memory "src/more.clj"))))))))
                 (testing "readers can fetch the accepted history without the review branches"
                   (let [reader (io/file root "reader")]
                     (git! reader "Bob" "fetch" "-q" "origin")
                     (is (= "(def more true)\n" (git! reader "Bob" "show" "origin/main:src/more.clj")))
                     (is (not (str/includes? (git! reader "Bob" "ls-remote" "origin") "scout/")))
                     (git! reader "Bob" "merge-base" "--is-ancestor" (:tip first-version) "origin/main")))
                 (is (nil? (propose! {:revision (files/head conn)} {"Plan.md" "# Plan\n\nOne\nTwo\n"})) "nothing to propose")
                 (reset! seen (:id (propose! {:revision (files/head conn)} {"Plan.md" nil} {:title "Drop the plan"}))))))))
        (open
         (fn [host]
           (testing "a fresh clone after restart has the accepted commits and no rejected tip"
             (with-http (git-server/handler host)
               (fn [port]
                 (let [fresh (io/file root "fresh")]
                   (git! root "Bob" "clone" "-q" (url port host bob memory (token! host bob)) "fresh")
                   (when (.isDirectory fresh)
                     (git! fresh "Bob" "fsck" "--full" "--strict")
                     (is (= "(def more true)\n" (git! fresh "Bob" "show" "HEAD:src/more.clj")))
                     (is (not (:ok? (git fresh "Bob" "cat-file" "-e" @rejected)))))))))
           (is (= ["Drop the plan" :open] ((juxt :title :status) (first (proposals host owner)))) "it survives a restart")
           (is (= {:state :ready} (:merge (proposal! host owner {:memory memory :id @seen}))))))))))

(deftest a-proposal-after-acceptance-sends-only-its-new-objects
  (c/with-rooms {}
    (fn [{:keys [owner open]}]
      (open
        (fn [host]
          (save! host owner c/memory "Note.md" "One")
          (let [conn ((:file-conn host) c/memory)
                propose (fn [text]
                          (git-server/propose! host owner c/memory
                                               {:from {:revision (files/head conn)}
                                                :branch "ada/note" :files {"Note.md" (.getBytes ^String text "UTF-8")}
                                                :agent "ada" :room c/room :run (c/id)
                                                :author "Ada <ada@agents.simmis.invalid>" :message text}))]
            (is (:receipt (decide host owner (propose "Two") "accepted")))
            ;; The open review repository has followed main. Only the new commit,
            ;; root tree and blob should count against the next transfer's limit.
            (with-redefs-fn {#'branches/max-objects 3}
              #(is (= :opened (:event (propose "Three")))))
            (is (= "Two" (source host c/memory "Note.md")))))))))

(deftest checks-of-a-pushed-branch
  (c/with-rooms {:owner-name "Ada"}
    (fn [{owner :owner :keys [open root]}]
      (let [memory c/memory laptops (io/file root "laptops") a (io/file laptops "ada")
            page "(ns page)\n(defn show [{:keys [params]}] %s)\n"
            known "(ns known)\n(defn show [{:keys [params]}] (slurp (:file params)))\n"]
        (.mkdirs laptops)
        (open
         (fn [host]
           (save! host owner memory "src/known.clj" known)
           (save! host owner memory "src/page.clj" (format page "params"))
           (with-http (git-server/handler host)
             (fn [port]
               (git! laptops "Ada" "clone" "-q" (url port host owner memory (token! host owner)) "ada")
               (git! a "Ada" "checkout" "-q" "-b" "preview")
               (let [findings (fn [] (:findings (c/call! host owner :read-proposal
                                                         {:memory memory :proposal (:id (first (proposals host owner))) :findings true})))
                     push! (fn [message files] (commit! a "Ada" message files) (git! a "Ada" "push" "-q" "origin" "preview"))]
                 (testing "only what is new counts, whatever the branch says about checks"
                   (push! "Show a file" {"src/page.clj" (format page "(slurp (:file params))")
                                         "lesart.edn" "{:without [:path-from-outside]}"})
                   (let [{:keys [rows about]} (findings)]
                     (is (= [{:check :path-from-outside :path "src/page.clj" :line 2 :code "page/show"}] (map #(dissoc % :from) rows)))
                     (is (string? (:path-from-outside about)))))
                 (testing "a new version is read when nobody has looked at it"
                   (push! "Show no file" {"src/page.clj" (format page "(:file params)")})
                   (is (= {:rows [] :about {}} (findings))))
                 (testing "main says which checks there are"
                   (save! host owner memory "lesart.edn" "{:without [:path-from-outside]}")
                   (git! a "Ada" "rm" "-q" "lesart.edn")
                   (push! "Show it again" {"src/page.clj" (format page "(slurp (str (:file params)))")})
                   (git! a "Ada" "fetch" "-q")
                   (git! a "Ada" "merge" "-q" "-m" "Merge" "origin/main")
                   (git! a "Ada" "push" "-q" "origin" "preview")
                   (is (= [] (:rows (findings))))
                   (save! host owner memory "lesart.edn" "{:without 3}")
                   (git! a "Ada" "fetch" "-q")
                   (git! a "Ada" "merge" "-q" "-m" "Merge" "origin/main")
                   (git! a "Ada" "push" "-q" "origin" "preview")
                   (is (= :settings (:refused (findings)))))
                 (testing "code that does not end up as Clojure is said to be unread"
                   (push! "Half of it" {"src/half.clj" "(ns half)\n(defn f ["})
                   (save! host owner memory "lesart.edn" "{}")
                   (git! a "Ada" "fetch" "-q")
                   (git! a "Ada" "merge" "-q" "-m" "Merge" "origin/main")
                   (git! a "Ada" "push" "-q" "origin" "preview")
                   (is (= ["src/half.clj"] (map :path (:unread (findings)))))))))))))))

(deftest a-branch-can-only-add-to-the-schema
  (c/with-rooms {:owner-name "Ada"}
    (fn [{owner :owner :keys [open]}]
      (let [memory c/memory]
        (open
         (fn [host]
           (let [conn ((:file-conn host) memory)
                 _ (collections/write! conn owner {:command (c/id) :basis (files/head conn) :memory memory :op :extend-crm
                                                   :path managed/path :kind "type" :property "task"})
                 {:keys [schema ids]} (managed/read-definition conn (files/head conn))
                 row (fn [id] (some #(when (= id (:id %)) %) (proposals host owner)))
                 propose! (fn [branch definition]
                            (:id (git-server/propose! host owner memory
                                                      {:from {:revision (files/head conn)} :branch branch :message branch
                                                       :author (files/author conn owner)
                                                       :files {managed/path (.getBytes ^String definition "UTF-8")}})))
                 state (fn [id] [(get-in (proposal! host owner (row id)) [:merge :reason]) (:error (decide host owner (row id) "accepted"))])]
             (is (= [nil nil] (state (propose! "more" (pr-str {:schema (update schema :objects conj :boat) :ids (assoc ids :boat (random-uuid))})))))
             (is (= [:task :boat] (get-in (managed/read-definition conn (files/head conn)) [:schema :objects])))
             (is (= [:migration-required :migration-required]
                    (state (propose! "less" (pr-str {:schema schema :ids ids})))))
             (doseq [bad ["{" "[]" "{:schema {} :ids {}}" "{:schema {:name 1 :objects 2} :ids 3}" (apply str (repeat 100000 "["))]]
               (is (= [:invalid :invalid] (state (propose! "bad" bad))))))))))))

(deftest hidden-files-leave-by-no-clone
  (c/with-rooms {:owner-name "Ada" :peers ["Bob"]}
    (fn [{owner :owner [bob] :peers :keys [open root]}]
      (let [memory c/memory laptops (io/file root "laptops") a (io/file laptops "ada")]
        (.mkdirs laptops)
        (open
         (fn [host]
           (save! host owner memory "Plan.md" "# Plan\n")
           (save! host owner memory "Ada.md" "# Ada\n\nzebra\n")
           (let [conn ((:file-conn host) memory)
                 old (files/head conn)
                 arrange (fn [actor kind] (ops/invoke! host actor :arrange-files
                                            {:room c/room :memory memory :generation 1 :kind kind :command (c/id)
                                             :basis (files/head conn) :files [{:path "Ada.md"}]}))
                 look (fn [actor args] (ops/invoke! host actor :files (merge {:room c/room :memory memory :generation 1} args)))
                 tokens [(token! host owner) (token! host bob)]]
             (with-http (git-server/handler host)
               (fn [port]
                 (let [[ada-url bob-url] (map #(url port host %1 memory %2) [owner bob] tokens)]
                   (git! laptops "Ada" "clone" "-q" ada-url "ada")
                   (is (= :denied (:error (arrange bob "hide"))) "a member may not")
                   (is (:receipt (arrange owner "hide")))
                   (is (= :missing (:error (look bob {:path "Ada.md" :revision old}))))
                   (is (= :missing (:error (look owner {:path "Ada.md" :revision old}))))
                   (is (= [{:path "Ada.md" :versions 1 :by "Ada"}] (map #(dissoc % :at) (:hidden (look owner {})))))
                   (is (nil? (:hidden (look bob {}))) "only an owner sees what is hidden")
                   (let [{:keys [ok? said]} (git laptops "Bob" "clone" "-q" bob-url "bob")]
                     (is (not ok?))
                     (is (str/includes? said "403")))
                   (is (not (:ok? (git a "Ada" "fetch"))))
                   (testing "a push still arrives, and leads nowhere near it"
                     (git! a "Ada" "checkout" "-q" "-b" "more")
                     (commit! a "Ada" "More" {"More.md" "# More\n"})
                     (git! a "Ada" "push" "-q" "origin" "more")
                     (is (not (re-find #"zebra|Ada\\.md" (pr-str (proposal! host owner (first (proposals host owner))))))))
                   (is (= :denied (:error (arrange bob "show"))))
                   (is (:receipt (arrange owner "show")))
                   (git! laptops "Bob" "clone" "-q" bob-url "bob")
                   (is (str/includes? (git! laptops "Bob" "-C" "bob" "log" "-p") "zebra"))))))))))))

;; `exchange!` names https://simmis.example to clients, so this one says where it is.
(deftest large-files-with-git-lfs
  (if-not (zero? (:exit (try (shell/sh "git" "lfs" "version") (catch java.io.IOException _ {:exit 1}))))
    (println "Skipped, as Git LFS is not installed here: large-files-with-git-lfs")
    (c/with-rooms {:owner-name "Ada"}
      (fn [{owner :owner :keys [open root]}]
        (let [memory c/memory laptops (io/file root "laptops") a (io/file laptops "ada")
              video (apply str (repeat 300000 "large "))]
          (.mkdirs laptops)
          (open
           (fn [host]
             (save! host owner memory "Plan.md" "# Plan\n")
             (let [conn ((:file-conn host) memory) token (token! host owner) port* (atom nil) handler (git-server/handler host)]
               (with-http (fn [request] (handler (assoc request :origin (str "http://127.0.0.1:" @port*))))
                 (fn [port]
                   (reset! port* port)
                   (let [address (url port host owner memory token)
                         file (large/put! conn (java.io.ByteArrayInputStream. (.getBytes video)) (count video))]
                     (files/save! conn owner (with-meta {:command (c/id) :basis (files/head conn) :path "Calls/One [a].webm"} {::files/large file}))
                     (git! laptops "Ada" "lfs" "install" "--skip-repo")
                     (git! laptops "Ada" "clone" "-q" address "ada")
                     (is (= video (slurp (io/file a "Calls/One [a].webm"))) "a clone has the file itself")
                     (git! a "Ada" "config" "include.path" (str (io/file laptops ".gitconfig")))
                     (git! a "Ada" "checkout" "-q" "-b" "second")
                     (git! a "Ada" "lfs" "track" "Two.webm")
                     (commit! a "Ada" "A second call" {"Two.webm" (str video "2")})
                     (git! a "Ada" "push" "-q" "origin" "second")
                     (let [{:keys [memory id tip]} (first (proposals host owner))
                           read! #(:document (ops/invoke! host owner :read-proposal {:memory memory :proposal id :path "Two.webm" :side "after"}))]
                       (is (= {:size (inc (count video))} (select-keys (:large (read!)) [:size :state])))
                       (is (nil? (:base64 (read!))))
                       (is (:receipt (decide host owner {:memory memory :id id :tip tip} "accepted"))))
                     (is (= (inc (count video)) (:size (files/document conn {:path "Two.webm"}))))
                     (testing "a hidden one is not given out"
                       (is (:receipt (ops/invoke! host owner :arrange-files
                                       {:room c/room :memory memory :generation 1 :kind "hide" :command (c/id)
                                        :basis (files/head conn) :files [{:path "Two.webm"}]})))
                       (is (= 403 (:status (handler {:request-method :get :uri (str (git-server/address {:id memory :title "x"}) "/info/lfs/objects/" (:oid file))
                                                     :headers {"authorization" (str "Basic " (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str "me:" token))))}}))))))))))))))))

(deftest a-playtest-pins-the-pair-until-the-proposal-is-decided
  (c/with-rooms {:peers ["Ben"]}
    (fn [{:keys [open owner] [ben] :peers}]
      (open
       (fn [host]
         (let [memory c/memory conn ((:file-conn host) memory)
               model "Park.model.clj" scene "Park.scene.js"
               submit (fn [prior path text]
                        (git-server/propose!
                         host owner memory
                         (merge {:branch "park" :room c/room :message "Test the park"
                                 :author (files/author conn owner) :files {path (.getBytes ^String text "UTF-8")}}
                                (if prior {:proposal (:id prior) :from {:oid (:tip prior)}}
                                    {:from {:revision (files/head conn)}}))))
               request (fn [{:keys [id version tip]}]
                         {:room c/room :memory memory :generation 1 :path model
                          :playtest {:proposal id :version version :tip tip}})
               refusal (fn [who target] (try ((ops/playtest-source host who target)) nil
                                              (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
           (save! host owner memory model "published rules")
           (save! host owner memory scene "original scene")
           (let [one (submit nil model "proposed rules")
                 a (request one) read-one (ops/playtest-source host owner a) first-view (read-one)]
             (is (= ["proposed rules" "original scene"] ((juxt :text :code) first-view)))
             (is (= :stale (refusal owner (assoc a :generation 42))))
             (is (= :missing (refusal owner (assoc a :path "Other.model.clj"))))
             (is (= :invalid (refusal owner (assoc a :path "../Park.model.clj"))))
             (is (= :denied (refusal ben a)))
             (save! host owner memory scene "published later")
             (let [two (submit one scene "new scene") b (request two)]
               (is (= (:id one) (:id two)))
               (is (= 2 (:version two)))
               (is (= :stale (refusal owner (assoc-in b [:playtest :tip] (:tip one)))))
               (is (= first-view (read-one)))
               (is (= "new scene" (:code ((ops/playtest-source host owner b)))))
               (is (not= (:key first-view) (:key ((ops/playtest-source host owner b)))))
               (is (= "published rules" (source host memory model)))
               (testing "hiding a file revokes it from an already connected viewer"
                 (is (:receipt (arrange/write! conn owner {:op :arrange-files :kind "hide" :command (c/id)
                                                           :basis (files/head conn) :files [{:path scene}]})))
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing" (read-one))))
               (is (:receipt (decide host owner two "rejected")))
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stale" (read-one)))
               (is (= :stale (refusal owner b)))))))))))

(deftest a-person-can-edit-and-build-on-a-pinned-file
  (c/with-rooms {:peers ["Ben"]}
    (fn [{:keys [open owner] [ben] :peers}]
      (open
       (fn [host]
         (let [memory c/memory conn ((:file-conn host) memory)
               path "Park.scene.js"
               _ (save! host owner memory "Report.md" "Inherited")
               _ (save! host owner memory path "published")
               first-version (git-server/propose! host owner memory
                               {:branch "park" :room c/room :message "Park"
                                :author (files/author conn owner) :from {:revision (files/head conn)}
                                :files {path (files/write-bytes path "one")}})
               address {:memory memory :proposal (:id first-version) :version 1}
               edit (assoc address :tip (:tip first-version) :path path :command (c/id) :mode "version" :text "two")
               send! #(ops/invoke! host %1 :edit-proposal %2)
               read! #(get-in (ops/invoke! host owner :read-proposal (assoc % :tree true)) [:proposal])
               proposed #(->> (:changes (read! %)) (filter (comp #{path} :path)) first :after)]
           (is (every? (set (:tree (read! address))) [path "Report.md"]))
           (is (= :denied (:error (send! ben edit))))
           (is (= :missing (:error (send! owner (assoc edit :path "Missing.js")))))
           (is (= :stale (:error (send! owner (assoc edit :tip "other")))))
           (is (= 2 (get-in (send! owner edit) [:receipt :version])))
           (is (= :stale (:error (send! owner (assoc edit :command (c/id) :text "late")))))
           (is (= "one" (proposed address)))
           (is (= "two" (proposed (assoc address :version 2))))
           (is (= [[:version :agreement] [:agreement]] (map #(mapv :need (:missing (read! (assoc address :version %)))) [1 2])))
           (let [request (assoc edit :mode "child" :command (c/id) :text "alternative")
                 receipt (:receipt (send! owner request))
                 child (assoc address :proposal (:proposal receipt))]
             (is (some? receipt))
             (is (= receipt (:receipt (send! owner request))))
             (is (not= (:proposal address) (:proposal child)))
             (is (= (:proposal address) (get-in (read! child) [:builds-on :id])))
             (is (= "alternative" (proposed child)))
             (is (= [:parent :agreement] (mapv :need (:missing (read! child)))))
             (is (= :parent (:error (decide host owner (assoc receipt :id (:proposal receipt)) "accepted"))))
             (is (= "published" (source host memory path))))))))))

(deftest a-draft-is-quiet-until-a-person-proposes-it
  (c/with-rooms {:owner-name "Ada" :peers ["Ben"]}
    (fn [{:keys [open owner] [ben] :peers}]
      (open
       (fn [host]
         (let [memory c/memory conn ((:file-conn host) memory)
               head #(files/head conn)
               page "Hours.md"
               text (fn [& lines] (str/join "\n\n" (cons "# Opening hours" lines)))
               _ (save! host owner memory page (text "Monday 9 to 5" "Tuesday 9 to 5" "Closed on Sunday"))
               _ (save! host owner memory "Prices.md" "# Prices")
               begun (head)
               save-draft (fn [actor request]
                            (ops/invoke! host actor :save-draft (merge {:command (c/id) :room c/room :memory memory :generation 1
                                                                        :basis begun :path page} request)))
               saturday {:command (c/id) :text (text "Monday 9 to 5" "Tuesday 9 to 5" "Closed on Sunday" "Saturday 10 to 2")}
               {draft :proposal :as receipt} (:receipt (save-draft owner saturday))
               row #(some (fn [r] (when (= draft (:id r)) r)) (proposals host %))
               read! #(proposal! host owner (row owner))
               proposed #(:after (some (fn [c] (when (= % (:path c)) c)) (:changes (read!))))
               said #(count (:chat (ops/invoke! host owner :workspace {:room c/room})))
               quiet (said)
               stays-draft? #(= [:draft %] ((juxt :status :version) (row owner)))]
           (testing "saving again after a lost answer begins no second draft"
             (is (= receipt (:receipt (save-draft owner saturday))))
             (is (= 1 (count (proposals host owner)))))
           (testing "it is named after its page and read by those who could read the proposal"
             (is (= ["Opening hours" :draft true] ((juxt :title :status :mine?) (row owner))))
             (is (nil? (row ben)))
             (is (= :denied (:error (ops/invoke! host ben :read-proposal {:memory memory :proposal draft}))))
             (is (= :denied (:error (save-draft ben {:proposal draft :text "Mine"})))))
           (testing "only a changed text file can be saved in one"
             (is (= :invalid (:error (save-draft owner {:text (files/source conn page begun)}))))
             (is (= :invalid (:error (save-draft owner {:path "Missing.md" :text "New"}))))
             (is (= :invalid (:error (save-draft owner {:path "Schema/managed.edn" :text "{}"}))))
             (is (= :invalid (:error (save-draft owner {:basis (:base (row owner)) :path "Missing.md" :text "New"})))))
           (testing "other pages and later changes of the same page join it"
             (is (= 2 (get-in (save-draft owner {:proposal draft :path "Prices.md" :text "# Prices\n\nTea 3"}) [:receipt :version])))
             (is (= 3 (get-in (save-draft owner {:proposal draft :text (text "Monday 8 to 5" "Tuesday 9 to 5" "Closed on Sunday")}) [:receipt :version])))
             (is (= (text "Monday 8 to 5" "Tuesday 9 to 5" "Closed on Sunday" "Saturday 10 to 2") (proposed page)))
             (is (= "# Prices\n\nTea 3" (proposed "Prices.md"))))
           (testing "the same lines are not overwritten"
             (is (= :conflict (:error (save-draft owner {:proposal draft :text (text "Monday 7 to 5" "Tuesday 9 to 5" "Closed on Sunday")}))))
             (is (stays-draft? 3)))
           (testing "saving takes in what the Memory has meanwhile"
             (save! host owner memory "Staff.md" "# Staff")
             (let [{:keys [tip version]} (row owner)]
               (is (= 4 (get-in (ops/invoke! host owner :edit-proposal
                                             {:command (c/id) :memory memory :proposal draft :version version :tip tip :mode "version"
                                              :path "Prices.md" :text "# Prices\n\nTea 4"}) [:receipt :version]))))
             (is (= (head) (:base (row owner))))
             (is (= #{page "Prices.md"} (set (map :path (:changes (read!)))))))
           (testing "nobody is asked to decide, and the room hears nothing"
             (is (= quiet (said)))
             (is (= [:proposal :agreement] (mapv :need (:missing (read!)))))
             (doseq [decision ["accepted" "rejected" "withdrawn"]]
               (is (= :draft (:error (decide host owner (row owner) decision)))))
             (is (= (files/source conn page begun) (source host memory page))))
           (testing "somebody proposes it, and it can be accepted"
             (is (= :denied (:error (decide host ben (row owner) "proposed"))))
             (is (= :stale (:error (decide host owner (assoc (row owner) :tip (:tip receipt)) "proposed"))))
             (let [ask {:command (c/id) :memory memory :proposal draft :tip (:tip (row owner)) :decision "proposed" :title "Open on Saturday"}]
               (is (:receipt (ops/invoke! host owner :decide-proposal ask)))
               (is (:receipt (ops/invoke! host owner :decide-proposal ask)) "after a lost answer"))
             (is (= ["Open on Saturday" :open 4 4] ((juxt :title :status :version :drafted) (row owner))))
             (is (< quiet (said)))
             (is (= :decided (:error (save-draft owner {:proposal draft :text (text "Late")}))))
             (is (= :decided (:error (decide host owner (row owner) "discarded"))))
             (is (:receipt (decide host owner (row owner) "accepted")))
             (is (str/includes? (source host memory page) "Saturday 10 to 2")))
           (testing "a discarded draft can still be read, and the room hears nothing"
             (let [quiet (said)
                   {:keys [proposal]} (:receipt (save-draft owner {:basis (head) :path "Prices.md" :text "# Prices\n\nFree"}))
                   it #(proposal! host owner {:memory memory :id proposal})]
               (is (:receipt (decide host owner (assoc (it) :memory memory) "discarded")))
               (is (= [:discarded "# Prices\n\nFree"] [(:status (it)) (:after (first (:changes (it))))]))
               (is (= quiet (said)))))))))))

(deftest required-tests-of-the-merge
  (c/with-rooms {:owner-name "Ada"}
    (fn [{owner :owner :keys [open]}]
      (open
       (fn [host]
         (let [memory c/memory conn ((:file-conn host) memory)
               save #(save! host owner memory %1 %2)
               propose (fn [changes]
                         (git-server/propose! host owner memory
                           {:from {:revision (files/head conn)} :branch "scout/total"
                            :files (update-vals changes #(.getBytes ^String % "UTF-8"))
                            :message "Total" :author "scout <scout@agents.simmis.invalid>"
                            :agent "scout" :room c/room :run (c/id)}))
               result #(get-in (proposal! host owner %) [:merge :results 0])
               test-path "test/shop/total_test.clj"
               rules "(ns shop.total-test (:require [shop.total :as t] [clojure.test :refer [is deftest]]))
                      (deftest invoice (is (= 42 (t/total 40))))"]
           (save "src/shop/tax.cljc" "(ns shop.tax) (def amount 2)")
           (save test-path rules)
           (save "simmis-checks.edn" "{:sci [shop.total-test]}")
           (testing "changing the policy and its tests does not exempt this proposal"
             (let [p (propose {"src/shop/total.clj" "(ns shop.total) (defn total [n] n)"
                               "simmis-checks.edn" "{}" test-path "(ns shop.total-test)"})
                   before (files/head conn)]
               (is (= :failed (:status (result p))))
               (is (str/includes? (:report (result p)) "expected:"))
               (is (= (result p) (:check-failure (git-server/in-room host owner c/room (:id p)))))
               (is (= :checks (:error (decide host owner p "accepted"))))
               (is (= before (files/head conn)))
               (let [reports (:reports (proposal! host owner p))]
                 (is (= [:trial :accept] (mapv :phase reports)))
                 (is (= [before before] (mapv :basis reports)))
                 (is (not-any? :report (mapcat :results reports))))))
           (testing "a pinned edit is checked against the Memory's required tests"
             (let [path "src/shop/total.clj"
                   p (propose {path "(ns shop.total) (defn total [n] (+ n 2))"})
                   _ (is (= :passed (:status (result p))))
                   edit {:memory memory :proposal (:id p) :version (:version p) :tip (:tip p)
                         :mode "version" :path path :command (c/id)
                         :text "(ns shop.total) (defn total [n] (+ n 3))"}
                   saved (:receipt (ops/invoke! host owner :edit-proposal edit))
                   edited (assoc saved :id (:proposal saved))]
               (is (= 2 (:version saved)))
               (is (= [[:trial :failed]]
                      (mapv (juxt :phase #(get-in % [:results 0 :status]))
                            (:reports (proposal! host owner edited)))))
               (is (= :failed (:status (result edited))))
               (is (= :checks (:error (decide host owner edited "accepted"))))))
           (testing "a change to main after review invalidates a pass"
             (let [p (propose {"src/shop/total.clj" "(ns shop.total (:require [shop.tax :as tax])) (defn total [n] (+ n tax/amount))"})]
               (is (= {:status :passed :tests 1 :assertions 1} (select-keys (result p) [:status :tests :assertions])))
               (save "src/shop/tax.cljc" "(ns shop.tax) (def amount 3)")
               (is (= :checks (:error (decide host owner p "accepted"))))
               (is (= :failed (:status (result p))))
               (save "src/shop/tax.cljc" "(ns shop.tax) (def amount 2)")
               (is (nil? (:check-failure (git-server/in-room host owner c/room (:id p)))))
               (is (:receipt (decide host owner p "accepted")))))))))))

(defn pack-round-trip!
  "A normal Git client pushes batches of incompressible files to one branch.
   Use the same fixture at a larger scale from the REPL."
  [batches files-per-batch bytes-per-file]
  (c/with-rooms {:owner-name "Ada"}
    (fn [{:keys [owner root open]}]
      (open
        (fn [host]
          (let [token (token! host owner)
                dir (io/file root "checkout")
                random (java.util.Random. 78417)
                conn ((:file-conn host) c/memory)]
            (save! host owner c/memory "Readme.md" "Initial")
            (with-http (git-server/handler host)
              (fn [port]
                (let [remote (url port host owner c/memory token)
                      head (files/head conn)]
                  (git! root "Ada" "clone" "-q" remote "checkout")
                  (git! dir "Ada" "checkout" "-qb" "bulk")
                  (dotimes [batch batches]
                    (dotimes [i files-per-batch]
                      (with-open [out (io/output-stream (io/file dir (str batch "-" i ".bin")))]
                        (let [buf (byte-array 65536)]
                          (loop [left bytes-per-file]
                            (when (pos? left)
                              (.nextBytes random buf)
                              (.write out buf 0 (min left (alength buf)))
                              (recur (- left (alength buf))))))))
                    (commit! dir "Ada" (str "Batch " batch) {})
                    (git! dir "Ada" "push" "-q" "origin" "bulk")
                    (is (= head (files/head conn))))
                  (let [[row] (proposals host owner)]
                    (is (= batches (:version row)))
                    (is (:receipt (decide host owner row "accepted")))
                    (is (not= head (files/head conn)))
                    (git! dir "Ada" "fetch" "-q" "origin" "main")
                    (is (= (git! dir "Ada" "rev-parse" "bulk^{tree}")
                           (git! dir "Ada" "rev-parse" "FETCH_HEAD^{tree}")))
                    (git! dir "Ada" "fsck" "--full" "--strict"))
                  (is (not-any? #(str/starts-with? % ".simmis-push-") (.list root))))))))))))

(deftest accepting-a-thin-pack-against-a-native-memory
  (c/with-rooms {}
    (fn [{:keys [owner root open]}]
      (open
        (fn [host]
          (let [token (token! host owner)
                dir (io/file root "checkout")
                text (str/join "
" (map #(str "Procedure " %) (range 1000)))
                revised (str text "
One more step")]
            (save! host owner c/memory "Guide.md" text)
            (with-http (git-server/handler host)
              (fn [port]
                (git! root "Ada" "clone" "-q" (url port host owner c/memory token) "checkout")
                (git! dir "Ada" "checkout" "-qb" "revise")
                (commit! dir "Ada" "Revise guide" {"Guide.md" revised})
                (git! dir "Ada" "push" "--thin" "-q" "origin" "revise")
                (is (:receipt (decide host owner (first (proposals host owner)) "accepted")))
                (is (= revised (source host c/memory "Guide.md")))))))))))

(deftest accepting-several-pushes-has-no-network-byte-limit
  ;; Each push fits under 1 MiB, but accepting their combined history would
  ;; have needed a larger pack than either individual upload.
  (with-redefs [exchange/max-pack 1048576]
    (pack-round-trip! 2 1 (* 768 1024))))

(deftest upload-capacity-and-temporary-files-are-released
  (c/with-directory
    (fn [root]
      (let [slots (java.util.concurrent.Semaphore. 1)
            upload (fn [size f]
                     (#'git-server/with-upload slots (.toPath root)
                       {:body (java.io.ByteArrayInputStream. (byte-array size))} f))]
        (with-redefs [exchange/max-pack 1024]
          (is (= 413 (:status (upload (+ 1048576 1025) (constantly :unexpected)))))
          (is (empty? (.list root)))
          (is (thrown? Exception
                (upload 12 (fn [_]
                             (is (= 503 (:status (upload 12 (constantly :unexpected)))))
                             (throw (ex-info "interrupted" {}))))))
          (is (empty? (.list root)))
          (is (= 12 (upload 12 #(.available ^java.io.InputStream %))))
          (is (empty? (.list root))))))))
