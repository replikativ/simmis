(ns is.simm.desktop.run-tools-test
  "What a Run works with: files, programs, code and other Memories."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.media.vision :as vision]
            [dvergr.room.capacity :as capacity]
            [dvergr.sandbox.ns.io :as sandbox-io]
            [dvergr.substrate.config :as config]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.machine :as machine]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.run-authority :as authority]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.desktop.scripted :refer [uuid with-model tool-call fixture join! proposed decide! with-composite]]
            [is.simm.memory :as memory]
            [jsonista.core :as json]
            [org.replikativ.spindel.core :as sp]))

(deftest a-paused-agent-keeps-nothing-it-did-not-propose
  (fixture
   (fn [open {:keys [agent] :as req}]
     (open
      (fn [host call]
        (let [result (atom nil)
              ask (fn [code]
                    (with-model (fn [{:keys [step results]}]
                                  (if (zero? step) (tool-call "clojure_eval" {:code code} 0) (do (reset! result (last results)) "Done")))
                      (let [run (get-in (call :ask-model (assoc req :command (uuid))) [:receipt :run])]
                        (join! host)
                        (is (= :completed (:status (turn/receipt host run))))
                        @result)))
              policy! #(is (:receipt (call :set-agent {:command (uuid) :agent agent :policy %
                                                       :basis (:agent-version (call :workspace {}))})))
              kept "(do (require '[babashka.fs :as fs]) [(some? (resolve 'counter)) (fs/exists? \"/notes.md\")])"]
          (ask "(def counter (atom 1)) (spit \"/notes.md\" \"Mine\")")
          (is (= "=> [true true]" (ask kept)) "The next Run goes on from there.")
          (policy! "pause")
          (is (= :denied (:error (call :ask-model (assoc req :command (uuid))))))
          (policy! "manual")
          (is (= "=> [false false]" (ask kept)))))))))

(deftest an-assignment-finds-the-attached-memories-in-its-model-context
  (fixture
   (fn [open {:keys [agent] :as req}]
     (let [seen (atom nil)
           root (.toFile (java.nio.file.Files/createTempDirectory "simmis-memory-" (make-array java.nio.file.attribute.FileAttribute 0)))]
       (try
         (with-model (fn [{:keys [system]}] (reset! seen system) "[SKIP]")
          (do
           (open
            (fn [host _]
              (files/with-stores root
                (fn [lookup]
                  (let [host (assoc host :file-conn lookup)
                        call (c/as host (:owner host))
                        save! (fn [path]
                                (let [conn (lookup c/memory)]
                                  (is (:receipt (files/save! conn "owner" {:memory c/memory :generation 1 :command (uuid)
                                                                           :basis (files/head conn) :path path :text "# Draft"})))))]
                    (save! "Procedures/Intake.md")
                    (let [{:keys [memories]} (call :agent-memories {:agent agent})]
                      (is (= [{:id c/memory :rights #{:read :propose} :default? true :native? true
                               :operations ["simmis_memory_files" "simmis_memory_knowledge"] :files 1 :pages 1
                               :folders [{:path "Procedures" :files 1}]}]
                             (mapv #(select-keys % [:id :rights :default? :native? :operations :files :pages :folders])
                                   memories))))
                    (is (= :denied (:error (call :agent-memories {:agent (uuid)}))))
                    (let [pinned (assoc req :context-digest
                                        (get-in (call :model-context (dissoc req :command)) [:context :digest]))]
                      (testing "an edit after the preview changes what the model reads, not the pin"
                        (save! "Procedures/Review.md")
                        (let [run (get-in (call :ask-model pinned) [:receipt :run])]
                          (join! host)
                          (is (= (str "Memories attached to this room:\n- memory " c/memory " \"Project\" (project, default, read, propose): 2 files, 2 pages, 0 Clojure sources")
                                 (re-find #"Memories attached to this room:\n[^\n]*" @seen)))
                          (is (= :completed (:status (turn/receipt host run))))
                          (is (string? (:presented (turn/receipt host run))))))
                      (testing "a changed assignment makes the pin stale"
                        (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis 1 :policy "manual" :instructions "Be brief."})))
                        (is (= :stale (:error (call :ask-model (assoc pinned :command (uuid))))))))
                    (testing "a paused assignment finds nothing"
                      (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis (:agent-version (call :workspace {})) :policy "pause"})))
                      (is (= :denied (:error (call :agent-memories {:agent agent}))))))))))))
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))))

(deftest an-agent-works-on-memories-as-files
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [conn ((:file-conn host) c/memory)
              seen (atom [])]
          (is (:receipt (files/save! conn "owner" {:memory c/memory :generation 1 :command (uuid)
                                                   :basis (files/head conn) :path "Procedures/Intake.md"
                                                   :text "# Intake\nCheck the contract."})))
          (with-model
            (fn [{:keys [step system results]}]
              (swap! seen conj system)
              (case step
                0 (tool-call "read_file" {:path (str "/memories/" c/memory "/Procedures/Intake.md")} 0)
                1 (tool-call "write_file" {:path (str "/memories/" c/memory "/Procedures/Intake.md")
                                           :content "# Intake\nCheck the contract twice."} 0)
                2 (tool-call "shell" {:command "ls /memories; cat /notes.md; echo kept > /notes.md"} 0)
                (pr-str results)))
            (let [run (get-in (call :ask-model req) [:receipt :run])]
              (join! host)
              (let [{:keys [status answer]} (get-in @(:state host) [:turns run])
                    [read wrote listed] (read-string answer)]
                (is (= :completed status))
                (testing "the Run reads the Memory the assignment may read, and only it"
                  (is (re-find #"Check the contract\." read))
                  (is (re-find #"Wrote" wrote))
                  (is (re-find (re-pattern (str "^" c/memory "\n")) listed))))
              (testing "the room's Memory is unchanged: the edit stays in the workspace"
                (is (= "# Intake\nCheck the contract." (:text (files/document conn {:path "Procedures/Intake.md"})))))
              (testing "the first Run starts a new session"
                (is (re-find #"Your REPL session is new" (first @seen)))))
            (reset! seen [])
            (let [ack (call :ask-model (assoc req :command (uuid) :text "Again"))
                  run (get-in ack [:receipt :run])]
              (is (:receipt ack) (pr-str ack))
              (join! host)
              (testing "the next Run continues the workspace and is told what nobody accepted yet"
                (is (re-find #"continues from your last completed Run" (first @seen)))
                (is (re-find (re-pattern (str "Not yet accepted into the room: /memories/" c/memory " \\(1 changed: Procedures/Intake.md\\)"))
                             (first @seen)))
                (let [[read _ listed] (read-string (get-in @(:state host) [:turns run :answer]))]
                  (is (re-find #"Check the contract twice" read))
                  (is (re-find #"kept" listed))))))))))))

(deftest an-agent-reads-selected-large-file-bytes
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [conn ((:file-conn host) c/memory)
              file (large/put! conn (java.io.ByteArrayInputStream. (byte-array [0 1 -1 3])) 4)
              save #(files/save! conn "owner" (with-meta {:command (uuid) :basis (files/head conn)
                                                          :path "draws.bin"} {::files/large %}))
              _ (save file)
              revision (files/head conn)
              code (str "(do (require '[simmis.memory :as mem] '[babashka.fs :as fs])
                             (let [id " (pr-str c/memory) " rev " (pr-str revision) "
                                   read-part (fn [id] (mem/large-bytes id rev \"draws.bin\" 1 2))]
                               (fs/write-bytes \"/scratch/part.bin\" (read-part id))
                               [(vec (fs/read-all-bytes \"/scratch/part.bin\"))
                                (try (read-part \"unattached\") :unexpected (catch Exception _ :refused))
                                (try (mem/large-bytes id rev \"draws.bin\") :unexpected (catch Exception _ :withdrawn))]))")
              read! files/large-bytes
              admit memory/admit
              withdrawn (atom false)]
          (save (large/put! conn (java.io.ByteArrayInputStream. (byte-array [4 5 6 7])) 4))
          ;; Withdraw admission while the final read is in flight.
          (with-redefs [files/large-bytes (fn [conn input]
                                            (let [bytes (read! conn input)]
                                              (when-not (:length input) (reset! withdrawn true))
                                              bytes))
                        memory/admit (fn [catalog scope room target action]
                                       (when (and (= :read action) @withdrawn)
                                         (throw (ex-info "Withdrawn" {:reason :denied})))
                                       (admit catalog scope room target action))]
            (with-model
              (fn [{:keys [step results]}]
                (if (zero? step) (tool-call "clojure_eval" {:code code} 0) (last results)))
              (let [run (get-in (call :ask-model req) [:receipt :run])]
                (join! host)
                (is @withdrawn)
                (is (= "=> [[1 -1] :refused :withdrawn]" (get-in @(:state host) [:turns run :answer])))
                (is (empty? (c/proposals host (:owner host))) "scratch never replaces the pointer"))))))))))

(deftest a-withdrawn-right-stops-the-next-file-operation
  ;; An assignment cannot change while its Run is active, so the withdrawal
  ;; is made where every operation looks: the room's admission.
  (let [withdrawn (atom #{})
        admit memory/admit]
    (with-redefs [memory/admit (fn [catalog scope room target action]
                                 (when (@withdrawn action)
                                   (throw (ex-info "Memory access refused" {:reason :denied})))
                                 (admit catalog scope room target action))]
      (fixture
       (fn [open req]
         (open
          (fn [host call]
            (let [conn ((:file-conn host) c/memory)
                  path (str "/memories/" c/memory "/Procedures/Intake.md")]
              (is (:receipt (files/save! conn "owner" {:memory c/memory :generation 1 :command (uuid)
                                                       :basis (files/head conn) :path "Procedures/Intake.md"
                                                       :text "# Intake\nCheck the contract."})))
              (with-model
                (fn [{:keys [step results]}]
                  (case step
                    0 (tool-call "clojure_eval" {:code (str "(do (require '[simmis.memory :as mem] '[datahike.api :as d]) (def held (:db (mem/open \"" c/memory "\"))) (d/commit-id held))")} 0)
                    1 (tool-call "read_file" {:path path} 0)
                    2 (do (reset! withdrawn #{:propose})
                          (tool-call "write_file" {:path path :content "changed"} 0))
                    3 (tool-call "shell" {:command (str "cat " path)} 0)
                    4 (do (reset! withdrawn #{:read :propose})
                          (tool-call "shell" {:command (str "cat " path " || echo refused")} 0))
                    5 (tool-call "clojure_eval" {:code (str "(try (slurp \"" path "\") (catch Exception e (ex-message e)))")} 0)
                    6 (tool-call "clojure_eval" {:code "(d/schema held)"} 0)
                    7 (tool-call "simmis_memory_knowledge" {:memory c/memory :query "contract"} 0)
                    8 (tool-call "clojure_eval" {:code "(dvergr.search.secondary/search held :finder/fulltext \"contract\")"} 0)
                    (pr-str results)))
                (let [run (get-in (call :ask-model req) [:receipt :run])]
                  (join! host 60000)
                  (let [[opened read wrote shell refused evaluated schema hits ranked]
                        (read-string (get-in @(:state host) [:turns run :answer]))]
                    (is (re-find #"[0-9a-f]{8}-[0-9a-f]{4}" opened))
                    (is (re-find #"Database unavailable to this Run" schema))
                    (is (re-find #"Database unavailable to this Run" ranked) ranked)
                    (is (not (str/includes? hits "Check the contract")))
                    (is (re-find #"(?i)denied|refused|error" hits))
                    (is (re-find #"Check the contract\." read) "the Run reads the Memory while it may")
                    (testing "without the propose right the next write is refused, a read is not"
                      (is (re-find (re-pattern (str "Memory " c/memory " is read-only for this Run")) wrote))
                      (is (re-find #"Check the contract\." shell)))
                    (testing "without the read right the next read is refused: shell and SCI"
                      (is (not (re-find #"Check the contract" refused)))
                      (is (re-find #"refused" refused))
                      (is (re-find (re-pattern (str "Memory " c/memory " is not readable by this Run")) evaluated))))))))))))))

(deftest an-agent-sees-what-people-changed-since-its-last-run
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              save! (fn [path text]
                      (files/save! conn "person" {:command (str (random-uuid)) :basis (files/head conn)
                                                  :path path :text text}))
              run! (fn [code]
                     (with-model
                       (fn [{:keys [step]}]
                         (if (zero? step) (tool-call "clojure_eval" {:code code} 7) "Ready"))
                       (let [run (get-in (call :ask-model (assoc request :command (uuid))) [:receipt :run])]
                         (join! host 60000)
                         (is (= :completed (get-in @(:state host) [:turns run :status])))
                         (when-let [review (when (seq (get-in @(:state host) [:turns run :reviews])) (proposed host run))]
                           (is (= :ready (get-in review [:merge :state])))
                           (assoc (select-keys review [:id :version])
                                  :paths (:paths review)
                                  :changes (mapv (juxt :path :before :after) (:changes review)))))))]
          (save! "Shared.md" "one")
          (save! "Old.md" "old")
          (let [{:keys [id] :as first-version} (run! "(spit \"Mine.md\" \"mine\")")]
            (is (= {:version 1 :paths ["Mine.md"] :changes [["Mine.md" nil "mine"]]} (dissoc first-version :id)))
            (save! "Shared.md" "two")
            (save! "New.md" "new")
            (testing "an uploaded and an edited file are there, and are not the agent's changes"
              (is (= {:id id :version 2 :paths ["Second.md"]
                      :changes [["Mine.md" nil "mine"] ["Second.md" nil "two new"]]}
                     (run! "(spit \"Second.md\" (str (slurp \"Shared.md\") \" \" (slurp \"New.md\")))"))))
            (testing "a file that people changed and changed back"
              (doseq [text ["a" "b" "c" "d" "e" "two"]] (save! "Shared.md" text))
              (is (nil? (run! "(slurp \"Shared.md\")"))))
            (testing "taking them in is no version by itself"
              (save! "New.md" "newer")
              (is (nil? (run! "(slurp \"New.md\")")))
              (is (= 2 (:version (c/proposal host (:owner host) id)))))
            (testing "a file that a person changed can be changed further"
              (is (= {:id id :version 3 :paths ["Shared.md"]
                      :changes [["Mine.md" nil "mine"] ["Second.md" nil "two new"] ["Shared.md" "two" "two three"]]}
                     (run! "(spit \"Shared.md\" (str (slurp \"Shared.md\") \" three\"))"))))
            (testing "a file both changed keeps the workspace as it was"
              (save! "Mine.md" "theirs")
              (save! "Later.md" "later")
              (with-model
                (fn [{:keys [step]}]
                  (if (zero? step)
                    (tool-call "clojure_eval" {:code "(do (require '[babashka.fs :as fs]) (spit \"Third.md\" (str (slurp \"Mine.md\") \" \" (fs/exists? \"Later.md\"))))"} 7)
                    "Ready"))
                (let [run (get-in (call :ask-model (assoc request :command (uuid))) [:receipt :run])]
                  (join! host 60000)
                  (let [{:keys [changes merge]} (proposed host run)]
                    (is (= "mine false" (some #(when (= "Third.md" (:path %)) (:after %)) changes)))
                    (is (= {:state :conflict :paths ["Mine.md"]} (select-keys merge [:state :paths])))
                    (is (= "theirs" (files/source conn "Mine.md" (files/head conn)))))))))))))))

(deftest shared-code-requires-adoption-and-explicit-activation
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              seed (bootstrap/ensure! conn c/memory nil)
              bob (uuid)
              path (str "/memories/" c/memory "/src/shared.clj")
              code "(defn shared-score [x] (+ x 37))"
              evaluate (fn [expr] (tool-call "clojure_eval" {:code expr} 0))
              activate (evaluate (str "(do (load-string (slurp " (pr-str path) ")) (shared-score 5))"))
              ask (fn [agent steps]
                    (with-model (fn [{:keys [step results]}]
                                  (or (get steps step) (pr-str results)))
                      (let [ack (call :ask-model (assoc request :agent agent :command (uuid)))
                            run (get-in ack [:receipt :run])]
                        (is run (pr-str ack))
                        (join! host 60000)
                        (get-in @(:state host) [:turns run]))))]
          (is (:receipt (call :add-agent {:command bob :basis 1 :handle "bob" :name "Bob"
                                          :policy "manual" :persona "reviewer"})))
          (let [initial (ask bob [(tool-call "read_file" {:path (str "/memories/" c/memory "/user.clj")} 0)])
                work (ask (:agent request) [(tool-call "write_file" {:path path :content code} 0) activate])
                run (:run work)
                review (proposed host run)]
            (is (= (:revision seed) (get-in (turn/receipt host run) [:project :basis])))
            (is (str/includes? (:answer initial) "(ns user)"))
            (is (str/includes? (:answer work) "42") (:answer work))
            (is (= (:revision seed) (files/head conn)))
            (is (nil? (files/source conn "src/shared.clj" (files/head conn))))
            (is (:id review) (pr-str review))
            (is (:receipt (decide! host review "accepted")))
            (is (= code (files/source conn "src/shared.clj" (files/head conn))))
            (let [seen (:answer (ask bob [(tool-call "read_file" {:path path} 0)
                                          (evaluate "(if (resolve 'shared-score) :leaked :unloaded)")]))]
              (is (str/includes? seen "shared-score [x] (+ x 37)") "an open workspace takes in what was adopted")
              (is (str/includes? seen ":unloaded") seen))
            (let [{:keys [workspaces position]} (turn/view host (:owner host))]
              (is (:receipt (call :refresh-workspace {:agent bob :workspace (workspaces bob)
                                                      :basis position :command (uuid)}))))
            (let [result (ask bob [(evaluate "(if (resolve 'shared-score) :leaked :unloaded)") activate])]
              (is (= (files/head conn) (get-in result [:project :basis])))
              (is (str/includes? (:answer result) ":unloaded") (:answer result))
              (is (str/includes? (:answer result) "42") (:answer result)))
            (is (str/includes? (:answer (ask bob [(evaluate "(shared-score 6)")])) "43")))))))))

(deftest a-hired-run-gets-the-memories-it-is-handed
  (let [asked (atom []) scope @#'authority/agent-scope
        rules (str "/memories/" c/memory "/Rules.md")
        code (fn [id opts body]
               (str "(do (require '[dvergr.agent :as agent])
                        (let [me (:run/actor (agent/observe (agent/current-run-id)))
                              team (agent/make-agent (agent/roster)
                                     {:id " id " :tools #{} :sandbox #{}
                                      :program {:kind :sci :entrypoint 'child/main :timeout-ms 30000
                                                :source " (pr-str (str "(ns child) (defn main [path & _] " body ")")) "}})]
                          [(:run/value @(agent/result (agent/hire! team " id " (merge {:task " (pr-str rules) "} " opts "))))
                           (slurp " (pr-str rules) ")]))"))
        handed #(str "{:access {" (pr-str (str "/memories/" c/memory)) " " % "}" %2 "}")
        write "(do (spit path \"Count thrice.\") (slurp path))"
        steps [["none" (code "me" "{:from :mallory :settlement :discard}" "(slurp path)")]
               ["read" (code ":a" (handed ":read" "") "(slurp path)")]
               ["read, then write" (code ":b" (handed ":read" "") write)]
               ["a fork, dropped" (code ":c" (handed ":fork" " :settlement :discard") write)]
               ["a fork" (code ":d" (handed ":fork" "") write)]]]
    (with-composite
      (fn [open agent]
        (open
          (fn [{:keys [owner] :as host} call]
            (let [conn ((:file-conn host) c/memory) results (atom [])
                  first-hire (promise) proceed (promise)]
              (is (:receipt (files/save! conn "owner" {:command (uuid) :path "Rules.md" :text "Count twice." :basis (files/head conn)})))
              (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
              (with-redefs [authority/agent-scope (fn [host initiator & more] (swap! asked conj initiator) (apply scope host initiator more))]
                (with-model (fn [{:keys [step] seen :results}]
                              (reset! results seen)
                              (when (= 1 step)
                                (deliver first-hire true)
                                (deref proceed 60000 nil))
                              (if-let [[_ code] (get steps step)]
                                (tool-call "clojure_eval" {:code code} 0)
                                "Done"))
                  (is (:receipt (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Try it"})))
                  (try
                    (is (= true (deref first-hire 60000 :timeout)))
                    (let [live (first (:runs (turn/view host owner)))]
                      (is (= :running (:status live)))
                      (is (= 1 (count (get-in live [:family :children])))))
                    (finally (deliver proceed true) (join! host 120000)))))
              (let [entry (first (:runs (turn/view host owner)))
                    tree (:family entry)]
                (is (= 5 (count (:children tree))))
                (is (= tree (:family (call :model-run {:run (:run entry) :family true}))))
                (reset! (:families (:models host)) {})
                (is (= tree (get-in (turn/view host owner) [:runs 0 :family]))
                    "The ledger can reconstruct the view after dropping the cache"))
              (let [[none read written dropped copy] (map str @results)
                    count-of (fn [re s] (count (re-seq re s)))]
                (is (= 5 (count @results)))
                (is (= [1 0] [(count-of #"Count twice" none) (count-of #"thrice" none)]) "only the hirer reads it")
                (is (= 2 (count-of #"Count twice" read)))
                (is (= [1 0] [(count-of #"Count twice" written) (count-of #"thrice" written)]) "read only")
                (is (= [1 1] [(count-of #"Count twice" dropped) (count-of #"Count thrice" dropped)]) "its fork is its own")
                (is (= 2 (count-of #"Count thrice" copy)) "and reaches the hirer's when it is merged"))
              (is (= "Count twice." (:text (files/document conn {:path "Rules.md"}))) "never the Memory itself")
              (is (= #{owner} (set @asked)) "whatever sender was given"))))))))

(defn- on-this-computer
  "A keeper for tests, which runs what they wrote themselves without any sandbox."
  []
  {:settings (fn [_ _]
               {:run (fn [{:keys [binds dir env ^java.io.OutputStream out ^java.io.OutputStream err]} argv]
                       (let [[[root at]] binds
                             ended (apply shell/sh (concat argv [:dir (str root (subs dir (count at))) :env env]))]
                         (.write out (.getBytes ^String (:out ended))) (.write err (.getBytes ^String (:err ended)))
                         (:exit ended)))})
   :session (constantly nil) :continue! (fn [_ _]) :save! (fn [_ _]) :load! (fn [_ _]) :forget! identity :end! identity :memory 1048576})

(deftest an-agent-fixes-a-python-project-and-shows-that-its-tests-pass
  (if-not (.canExecute (java.io.File. "/usr/bin/python3"))
    (println "Skipped: this machine has no Python")
    (try
     (capacity/provide! :programs {:usage (constantly nil) :set-limit! (fn [_ _]) :close! identity :name "Memory of programs" :advice ""})
     (programs/keep-in! (on-this-computer))
     (with-composite
      (fn [open agent]
        (open
          (fn [{:keys [organization owner] :as host} call]
            (let [project ((:file-conn host) c/memory)
                  test-it "cd /memories/%s && python -m unittest -q"
                  shell #(tool-call "shell" {:command (format % c/memory)} 0)
                  prompts (atom []) results (atom [])
                  ask (fn [text & steps]
                        (with-model (fn [{:keys [system step] seen :results}]
                                      (swap! prompts conj system)
                                      (swap! results into seen)
                                      (nth steps step "Done"))
                          (let [run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text text}) [:receipt :run])]
                            (join! host 90000)
                            (get-in @(:state host) [:turns run]))))]
              (doseq [[path text] {"shop.py" "def total(prices):\n    return sum(prices) + 1\n"
                                   "test_shop.py" "import unittest\nfrom shop import total\n\nclass Totals(unittest.TestCase):\n    def test_total(self):\n        self.assertEqual(3, total([1, 2]))\n"}]
                (is (:receipt (files/save! project "owner" {:command (uuid) :path path :text text :basis (files/head project)}))))
              (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
              (testing "nothing runs before an admin and the owner allow it"
                (is (= :denied (:error (call :set-programs {:command (uuid) :room c/room :programs ["python"]}))))
                (ask "Run the tests" (shell test-it))
                (is (not (re-find #"Ran 1 test" (pr-str @results))))
                (is (not (str/includes? (last @prompts) "pytest"))))
              (is (:receipt (call :allow-programs {:command (uuid) :enabled true})))
              (is (= :invalid (:error (call :set-programs {:command (uuid) :room c/room :programs ["perl"]}))))
              (is (:receipt (call :set-programs {:command (uuid) :room c/room :programs ["python"]})))
              (reset! results [])
              (let [turn (ask "@ada Fix the total" (shell test-it)
                              (tool-call "write_file" {:path (str "/memories/" c/memory "/shop.py") :content "def total(prices):\n    return sum(prices)\n"} 0)
                              (shell test-it)
                              (shell "cd /memories/%s && python -c 'raise SystemExit(3)'"))
                    {:keys [checks changes title branch]} (proposed host (:run turn))]
                (is (= ["Fix the total" "ada/fix-the-total"] [title branch]))
                (is (str/includes? (last @prompts) "pytest"))
                (is (re-find #"FAILED" (pr-str @results)) (pr-str @results))
                (is (= ["shop.py"] (mapv :path changes)) "and nothing that Python left behind")
                (testing "the proposal has what ran on its files, not what failed before"
                  (is (= [["python -m unittest -q" 0] ["python -c raise SystemExit(3)" 3]] (mapv (juxt :command :exit) checks)))
                  (is (every? (comp nat-int? :ms) checks))))
              (testing "a program that ran before the last edit says nothing about the proposal"
                (let [turn (ask "Rename it" (shell test-it)
                                (tool-call "write_file" {:path (str "/memories/" c/memory "/README.md") :content "Shop"} 0))]
                  (is (= [] (:checks (proposed host (:run turn)))))))
              (testing "and it ends when the admin stops it"
                (is (:receipt (call :allow-programs {:command (uuid) :enabled false})))
                (reset! results [])
                (ask "Run the tests again" (shell test-it))
                (is (not (re-find #"Ran 1 test" (pr-str @results))))))))))
     (finally (programs/keep-in! nil) (capacity/provide! :programs nil)))))

(deftest a-machine-reports-only-current-room-settings
  (is (nil? (machine/status)))
  (is (nil? (machine/monotonic-ms)))
  (with-redefs [capacity/status (constantly {:programs {:held 3 :limit 4 :level :ok :account "hidden"}
                                            :program-files {:held 11 :limit 20}})]
    (is (= {:image {:id "studio" :digest "abc" :commands ["blender"]}
            :programs ["python"] :commands ["machine" "python3"]
            :network {:packages? false :hosts []} :timeout-ms 50
            :room {:memory {:held 3 :limit 4 :level :ok} :disk {:held 11 :limit 20}}}
           (machine/snapshot nil {:memory 1 :disk 2} ["python"]
                             {:id "studio" :digest "abc" :commands ["blender"] :root "/private"}
                             (constantly {:packages? false :hosts [] :proxy "private"})
                             {:commands ["machine" "python3"] :timeout-ms 50 :env {"X" "private"}})))))

(deftest a-run-checks-the-command-and-its-files-separately
  (let [commands (atom [])
        seen (atom nil)
        dir (str "/memories/" c/memory)
        steps [(str "(do (require '[simmis.machine :as machine] '[simmis.programs :as p])
                         (def dir " (pr-str dir) ")
                         (defn build [cmd] (p/run {:dir dir :argv [cmd \"$a && b\"] :inputs [\"source\"] :outputs [\"product\"]}))
                         (let [s (machine/status)]
                           [(:programs s) (:image s) (get-in s [:room :memory :limit])
                            (:status (build \"skip\"))
                            (try (p/manifest dir [\"../other\"]) (catch Exception _ :invalid))]))")
               "(do (spit (str dir \"/source\") \"abc\")
                    (let [r (build \"fail\")]
                      [(:status r) (:exit r) (get-in r [:inputs \"source\" :bytes])
                       (get-in r [:outputs \"product\" :bytes]) (:unchanged r) (nat-int? (:elapsed-ms r))]))"
               "(let [r (build \"repeat\")] [(:status r) (:exit r) (:unchanged r)])"
               "(let [r (p/run {:dir dir :argv [\"empty\"] :outputs [\"absent\"]})]
                  [(:status r) (:exit r) (:missing r)])"]]
    (with-redefs [programs/installed (delay ["python"])]
      (try
        (capacity/provide! :programs {:usage (constantly nil) :set-limit! (fn [_ _]) :close! identity :name "Memory of programs" :advice ""})
        (programs/keep-in!
         (assoc (on-this-computer)
                :settings (fn [_ _]
                            {:run (fn [{:keys [binds]} [_ cmd :as argv]]
                                    (swap! commands conj argv)
                                    (if (= cmd "fail")
                                      (do (spit (io/file (ffirst binds) "product") "partial") 7)
                                      0))})))
        (with-composite
          (fn [open agent]
            (open
             (fn [host call]
               (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
               (is (:receipt (call :allow-programs {:command (uuid) :enabled true})))
               (is (:receipt (call :set-programs {:command (uuid) :room c/room :programs ["python"]})))
               (with-model
                 (fn [{:keys [step results]}]
                   (reset! seen results)
                   (if-let [code (get steps step)] (tool-call "clojure_eval" {:code code} 0) "Done"))
                 (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Build"})
                 (join! host 90000))
               (is (= ["=> [[\"python\"] {:id \"\"} 1048576 :missing-input :invalid]"
                       "=> [:failed 7 3 7 [] true]"
                       "=> [:completed 0 [\"product\"]]"
                       "=> [:missing-output 0 [\"absent\"]]"] @seen))
               (is (= [["machine" "fail" "$a && b"] ["machine" "repeat" "$a && b"] ["machine" "empty"]] @commands))))))
        (finally (programs/keep-in! nil) (capacity/provide! :programs nil))))))

(deftest what-a-run-leaves-running-goes-on-in-the-next
  ;; A machine that only counts its commands stands in for a real one (optional/is/simm/desktop/machines_test.clj).
  (let [saved (atom {}) at [::machine] state #(sp/get-in-world % at) set-state! (fn [world n] (sp/update-in-world! world at (constantly n)) n)]
    (with-redefs [programs/installed (delay ["python"])]
      (try
        (capacity/provide! :programs {:usage (constantly nil) :set-limit! (fn [_ _]) :close! identity :name "Memory of programs" :advice ""})
        (programs/keep-in! {:settings (fn [world {:keys [network]}]
                                        {:run (fn [{:keys [^java.io.OutputStream out]} _]
                                                (.write out (.getBytes (str "command " (set-state! world (inc (or (state world) 0))) (when (= {:packages? true} (network)) " with packages") "\n")))
                                                0)})
                            :session state :continue! set-state! :end! (fn [_]) :memory 1048576
                            :save! (fn [world name] (swap! saved assoc name (state world))) :forget! #(swap! saved dissoc %)
                            :load! (fn [world name] (some->> (@saved name) (set-state! world)))})
        (with-composite
          (fn [open agent]
            (open
              (fn [host call]
                (let [results (atom [])
                      shell (tool-call "shell" {:command (format "cd /memories/%s && python x.py" c/memory)} 0)
                      ask (fn [& steps]
                            (reset! results [])
                            (with-model (fn [{:keys [step] seen :results}] (swap! results into seen)
                                          (let [answer (nth steps step "Done")] (if (fn? answer) (answer) answer)))
                              (let [run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Go on"}) [:receipt :run])]
                                (join! host 90000)
                                [(get-in @(:state host) [:turns run :status]) (vec (distinct (re-seq #"command \d+" (pr-str @results))))])))]
                  (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
                  (is (:receipt (call :allow-programs {:command (uuid) :enabled true})))
                  (is (:receipt (call :set-programs {:command (uuid) :room c/room :programs ["python"]})))
                  (is (= [:completed ["command 1" "command 2"]] (ask shell shell)) (pr-str @results))
                  (is (str/includes? (pr-str @results) "command 2 with packages"))
                  (is (= [:completed ["command 3"]] (ask shell)))
                  (testing "but not what a failed Run did"
                    (is (= :failed (first (ask shell (fn [] (throw (ex-info "Provider stopped" {})))))))
                    (is (= [:completed ["command 4"]] (ask shell)))))))))
        (finally (programs/keep-in! nil) (capacity/provide! :programs nil))))))

(deftest an-agent-uses-the-search-key-without-seeing-it
  ;; The launcher's own configuration, with a made-up key in place of the variable.
  (let [specs (mapv #(-> % (dissoc :env) (assoc :value "made-up-key"))
                    (:secrets (edn/read-string (slurp "../desktop/dvergr.edn"))))
        read! (fn [url] (str "(do (require '[babashka.http-client :as http] '[env]) (try (http/get \"" url
                             "\" {:headers {\"X-Subscription-Token\" (env/get \"BRAVE_API_KEY\")}}) (catch Exception e (ex-message e))))"))
        seen (atom nil)]
    (is (= ["BRAVE_API_KEY"] (mapv :name specs)))
    (with-redefs [config/secret-specs (constantly specs)]
      (fixture
       (fn [open req]
         (open
          (fn [host call]
            (with-model
              (fn [{:keys [step results]}]
                (case step
                  0 (tool-call "clojure_eval" {:code "(do (require '[env]) (env/get \"BRAVE_API_KEY\"))"} 0)
                  ;; An address that needs no name lookup. The key check refuses before connecting.
                  1 (tool-call "clojure_eval" {:code (read! "https://1.1.1.1/")} 0)
                  2 (tool-call "clojure_eval" {:code "(System/getenv \"BRAVE_API_KEY\")"} 0)
                  (do (reset! seen results) "Done.")))
              (call :ask-model req)
              (join! host)
              (let [[held elsewhere environment] @seen]
                (is (str/includes? held "@@secret:"))
                (is (str/includes? elsewhere "not permitted for this destination") "refused for any other address")
                (is (str/includes? environment "Unable to resolve"))
                (is (not (str/includes? (pr-str @seen (call :workspace {})) "made-up-key"))))))))))))

(deftest research-proposal-and-public-read
  (binding [turn/*live?* true]
    (fixture
     (fn [open req]
       (let [calls (atom [])
             fixture! (fn [host]
                        (sandbox-io/install-http-fixture!
                         (get-in host [:control :ctx])
                         {:id (random-uuid) :env {}
                          :transport (fn [{:keys [url as]}]
                                       (swap! calls conj url)
                                       (let [json "{\"current\":{\"time\":\"2026-02-02T12:00\",\"temperature_2m\":8,\"precipitation\":1}}"]
                                         {:status 200 :headers {} :body (if (= as :bytes) (.getBytes json "UTF-8") json)}))}))]
         (open
          (fn [host call]
            (fixture! host)
            (with-model
              (fn [{:keys [step results]}]
                (case step
                  0 (tool-call "clojure_eval" {:code "(require 'dvergr.intake.web)"} 0)
                  1 (tool-call "clojure_eval" {:code "(do (require '[babashka.http-client :as http] '[cheshire.core :as json]) (get-in (json/parse-string (:body (http/get \"https://weather.invalid/test\")) true) [:current :temperature_2m]))"} 0)
                  2 (do (is (= "=> 8" (last results)))
                        (tool-call "suggest_automation" {:source "vancouver-weather" :frequency "hourly"} 0))
                  "Ready."))
              (let [id (get-in (call :ask-model (assoc req :route "luna")) [:receipt :run])
                    _ (join! host 30000)
                    events (:tool-events (turn/receipt host id))
                    approve {:action "approve" :command (uuid) :basis 0 :run id}]
                (is (= ["clojure_eval" "clojure_eval" "suggest_automation"] (mapv :tool events)))
                (is (= :web-helper (:failure (first events))))
                (is (nil? (:failure (second events))))
                (is (= [id] (mapv :run (:suggestions (automation/view host)))))
                (is (empty? (:activities (automation/view host))))
                (let [rows (:chat (call :workspace {}))]
                  (is (= [id] (keep #(get-in % [:schedule-ref :run]) rows)))
                  (is (empty? (filter #(= :automation (:author-kind %)) rows))))
                (is (= ["https://weather.invalid/test"] @calls))
                (is (= :stale (:error (call :set-monitor (assoc approve :run (uuid))))))
                (is (:receipt (call :set-monitor approve)))
                (is (:receipt (call :set-monitor approve)))
                (is (= :conflict (:error (call :set-monitor (assoc approve :action "reject")))))
                (dotimes [_ 100]
                  (when-not (get-in (automation/view host) [:activities 0 :checks 0 :output]) (Thread/sleep 40)))
                (let [{:keys [activities suggestions]} (automation/view host)
                      {:keys [plan checks]} (first activities)]
                  (is (empty? suggestions))
                  (is (= 5 (:remaining plan)))
                  (is (= :completed (:status (first checks))))
                  (is (str/includes? (str (get-in checks [0 :output :summary])) "8 °C"))
                  (is (= 2 (count @calls))))))))
         (open
          (fn [host call]
            (let [{:keys [activities basis]} (automation/view host)
                  plan (:plan (first activities))]
              (is (= :enabled (:state plan)))
              (let [rows (:chat (call :workspace {}))
                    posted (filter #(= :automation (:author-kind %)) rows)
                    offer (first (filter #(get-in % [:schedule-ref :schedule-state]) rows))]
                (is (= :enabled (get-in offer [:schedule-ref :schedule-state])))
                (is (= 1 (count posted)))
                (is (= {:activation (:id plan) :run (:run plan)} (:schedule-ref (first posted))))
                (is (= (:id offer) (:reply (first posted))))
                (is (= (:thread offer) (:thread (first posted))))
                (is (str/includes? (:text (first posted)) "8 °C")))
              (is (:receipt (call :set-monitor {:command (uuid) :basis basis :activation (:id plan) :action "stop"})))
              (is (= 2 (count @calls)))))))))))

(deftest query-published-memories-in-an-assignment
  (with-composite
    (fn [open agent]
      (open
        (fn [host call]
          (let [team ((:file-conn host) c/memory)
                studio ((:file-conn host) c/other-memory)
                customer (random-uuid)
                write! #(files/save! %1 "owner" {:command (uuid) :path %2 :text %3 :basis (files/head %1)})
                ask (fn [respond!]
                      (with-model respond!
                        (let [ack (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Join the graphs"})
                              run (get-in ack [:receipt :run])]
                          (is run (pr-str ack))
                          (join! host 90000)
                          (:answer (get-in @(:state host) [:turns run])))))
                evaluate #(tool-call "clojure_eval" {:code %} 0)
                results* (atom nil)
                lookup "(d/q '[:find ?path :where [_ :kg/page ?path]] (:db t))"]
            (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                            :persona "reviewer" :policy "manual"})))
            (is (:receipt (call :link-memory {:command (uuid) :destination c/room :memory c/other-memory
                                              :mode "attach" :permission "read"})))
            (is (:receipt (call :install-crm {:room c/room :memory c/memory :generation 1
                                              :command (uuid) :basis (files/head team) :path "Schema/managed.edn"})))
            (let [cmd {:room c/room :memory c/memory :generation 1 :basis (files/head team)
                       :path (str "Entities/" customer ".md") :kind "create" :command (uuid)
                       :text (json/write-value-as-string
                              {:roles ["customer"] :set {"party/name" "Ada" "customer/status" "Active"}})}
                  id (get-in (call :propose-file cmd) [:receipt :proposal])]
              (is id)
              (is (:receipt (decide! host (c/proposal host (:owner host) id) "accepted")))
              ;; A room agent can recover the review from the published
              ;; page in one query, without a separate history tool.
              (let [code (str (str "(do (require '[simmis.memory :as mem] '[datahike.api :as d])
                                   (d/q '[:find ?commit ?review ?actor :in $ ?path
                                          :where [?r :file-save/published ?commit ?tx]
                                                 [?r :file-save/id ?review]
                                                 [?r :file-save/actor ?actor]
                                                 [?page :kg/content _ ?tx]
                                                 [?page :kg/page ?path]]
                                        (:db (mem/open \"" c/memory "\")) ") (pr-str (:path cmd)) "))")
                    answer (ask (fn [{:keys [step results]}]
                                  (if (zero? step) (evaluate code) (first results))))]
                (is (str/includes? (str answer) id) answer)
                (is (str/includes? (str answer) (files/head team)) answer))
              (testing "and ask what the Memory defines and uses, citing the revision"
                (let [code (str "(do (require '[simmis.memory :as mem])
                                  [(mapv :kind (:rows (mem/definitions \"" c/memory "\" " (pr-str (:path cmd)) ")))
                                   (:revision (mem/impact \"" c/memory "\" " (pr-str (:path cmd)) "))])")
                      answer (ask (fn [{:keys [step results]}]
                                    (if (zero? step) (evaluate code) (first results))))]
                  (is (str/includes? (str answer) (str "[[:document] \"" (files/head team) "\"]")) answer))))
            (is (:receipt (write! team "Plan.md" "---\naliases: [Shared]\n---\nPlan")))
            (is (:receipt (write! studio "Study.md" "---\naliases: [Shared]\n---\nStudy")))
            (dh/transact studio [{:db/ident :lab/owner :db/valueType :db.type/string
                                  :db/cardinality :db.cardinality/one}
                                 {:db/ident :lab/customer :db/valueType :db.type/uuid
                                  :db/cardinality :db.cardinality/one}])
            (dh/transact studio [{:lab/owner "studio-reader" :lab/customer customer}
                                 {:lab/owner "other-reader" :lab/customer (random-uuid)}])
            (d/post! (:control ((:lookup host) c/other-room)) (d/message :owner :team "Elsewhere"))
            (ask (fn [{:keys [system step results]}]
                   (case step
                     0 (do (is (str/includes? system "mem/open is not a subscription"))
                           (evaluate (str "(do (require '[simmis.memory :as mem] '[datahike.api :as d])
                                         (require '[is.simm.memory-query :as wiki] '[is.simm.room-query :as room])
                                         (def t (mem/open \"" c/memory "\")) (def s (mem/open \"" c/other-memory "\"))
                                         (d/q '[:find ?name ?path :in $ % ?fields ?type
                                                :where [?p :simmis.row/type ?type] (property ?p ?fields :party/name ?name)
                                                       (record-page ?p ?page) [?page :kg/page ?path]]
                                              (:db t) wiki/rules (:fields t) (get-in t [:types :customer])))")))
                     1 (evaluate "(d/q '[:find ?a ?b :in $a $b :where [$a ?x :kg/name ?n] [$b ?y :kg/name ?n]
                                                    [$a ?x :kg/page ?a] [$b ?y :kg/page ?b]] (:db t) (:db s))")
                     2 (evaluate "(do (require '[dvergr.search.secondary :as ft])
                                     (defn matched [db text]
                                       (d/q '[:find ?path :in $ % [[?e ?score]]
                                              :where (file-page ?e ?page) [?page :kg/page ?path]]
                                            db wiki/rules (ft/search db :finder/fulltext text)))
                                     (let [db (:db s)]
                                       [(d/q '[:find ?v :where [_ :lab/owner ?v]] db)
                                        (select-keys (d/schema db) [:kg/page :geschichte.commit/id :lab/owner])
                                        (uuid? (d/commit-id db))
                                        (set (keys s))
                                        (:properties s)
                                        (some (fn [p]
                                                (when (= \"party/name\" (:key p))
                                                  [(:kind p) (:required p)]))
                                              (:properties t))]))")
                     3 (do (write! team "New.md" "Changed")
                           (evaluate (str "[" lookup " (matched (:db t) \"plan\") (matched (:db t) \"changed\")]")))
                     4 (let [example (second (re-find #"Example: (\(defn pages .*?\)\)\)) \(pages " system))]
                         (is (some? example))
                         (evaluate (str "(do " example (str " [(pages \"" c/memory "\") (matched (:db (mem/open \"" c/memory "\")) \"changed\")])"))))
                     5 (evaluate "(mem/open \"unattached\")")
                     6 (evaluate "(do (def log-db (room/db))
                                      [(empty? (d/q '[:find ?m :where [?m :message/content \"Elsewhere\"]] log-db))
                                       (uuid? (d/commit-id log-db))
                                       (boolean (seq (d/q '[:find ?r :where [?r :run/id _]] log-db)))
                                       (boolean (seq (ft/search log-db :room/fulltext \"graphs\")))])")
                     7 (evaluate "(d/q '[:find ?name ?owner :in $ $ref % ?fields
                                         :where (property ?row ?fields :party/name ?name)
                                                [?row :simmis.row/id ?id]
                                                [$ref ?entry :lab/customer ?id]
                                                [$ref ?entry :lab/owner ?owner]]
                                        (:db t) (:db s) wiki/rules (:fields t))")
                     (do (reset! results* results) "done"))))
            (let [[attr joined attrs pinned fresh denied room-result linked] @results*]
              (is (str/includes? (str attr) "Ada") attr)
              (is (str/includes? (str attr) "Entities/") attr)
              (is (str/includes? (str joined) "[\"Plan.md\" \"Study.md\"]") joined)
              (let [[owners schema commit? exposed studio-properties team-name]
                    (edn/read-string (str/replace-first (str attrs) #"^=> " ""))]
                (is (= #{["studio-reader"] ["other-reader"]} owners))
                (is (= #{:kg/page :geschichte.commit/id :lab/owner} (set (keys schema))))
                (is (true? commit?))
                (is (= #{:db :revision :fields :properties :types} exposed))
                (is (= [] studio-properties))
                (is (= ["text" true] team-name)))
              (is (= 2 (count (re-seq #"Plan.md" (str pinned)))) pinned)
              (is (= 2 (count (re-seq #"New.md" (str fresh)))) fresh)
              (is (str/includes? (str pinned) "Plan.md") pinned)
              (is (not (str/includes? (str pinned) "New.md")) pinned)
              (is (str/includes? (str fresh) "New.md") fresh)
              (is (str/includes? (str denied) "error") denied)
              (is (str/includes? (str room-result) "[true true true true]") room-result)
              (is (str/includes? (str linked) "[\"Ada\" \"studio-reader\"]") linked)
              (is (not (str/includes? (str linked) "other-reader")) linked))
            (let [result (ask (fn [{:keys [step results]}]
                                (if (zero? step) (evaluate "(d/commit-id log-db)") (first results))))]
              (is (str/includes? (str result) "current Run") result))
            (let [result (ask (fn [{:keys [step results]}]
                                (if (zero? step) (evaluate lookup) (first results))))]
              (is (str/includes? (str result) "current Run") result))
            (let [result (ask (fn [{:keys [step results]}]
                                (if (zero? step) (evaluate (str "(pages \"" c/memory "\")")) (first results))))]
              (is (str/includes? (str result) "New.md") result))))))))

(deftest inference-in-the-assignment-repl
  (binding [turn/*live?* true]
    (fixture
     (fn [open req]
       (open
        (fn [host call]
          (with-model
            (fn [{:keys [step results]}]
              (case step
                0 (tool-call "clojure_eval"
                    {:code "(do (require '[org.replikativ.spindel.core :refer [task await]] '[infer :refer [sample]] '[dist])
                                (defn demand [] (task (sample (dist/poisson 20))))
                                (count (:posterior/values @(task (await (infer/run demand {:method :smc :particles 8 :seed 17}))))))"} 0)
                (do (is (= "=> 8" (last results))) "Simulated.")))
            (let [id (get-in (call :ask-model (assoc req :route "luna")) [:receipt :run])]
              (join! host 30000)
              (is (= :completed (:status (turn/receipt host id))))
              (is (= ["clojure_eval"] (mapv :tool (:tool-events (turn/receipt host id)))))))))))))

(deftest git-reads-each-runs-mounted-memory
  (with-composite
    (fn [open agent]
      (open
        (fn [host call]
          (doseq [[memory name] {c/memory "team" c/other-memory "studio"}]
            (let [conn ((:file-conn host) memory)]
              (is (:receipt (files/save! conn "owner"
                              {:command (uuid) :basis (files/head conn)
                               :path (str name ".md") :text name})))))
          (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                         :persona "reviewer" :policy "manual"})))
          (is (:receipt (call :link-memory {:command (uuid) :destination c/room :memory c/other-memory
                                           :mode "attach" :permission "propose"})))
          (with-model
            (fn [{:keys [step results]}]
              (if (zero? step)
                (tool-call "shell"
                  {:command (str "echo scratch > /scratch.md; echo revised > /memories/" c/memory "/team.md; "
                                 "cd /memories/" c/memory " && git status --short && git diff; "
                                 "cd /memories/" c/other-memory " && git log --oneline")} 0)
                (first results)))
            (let [run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Inspect"})
                              [:receipt :run])]
              (join! host 60000)
              (let [{:keys [status answer]} (get-in @(:state host) [:turns run])]
                (is (= :completed status))
                (is (str/includes? answer "team.md"))
                (is (str/includes? answer "+revised"))
                (is (str/includes? answer "Save studio.md"))
                (is (not (str/includes? answer "scratch.md")))
                (is (= "team" (:text (files/document ((:file-conn host) c/memory) {:path "team.md"}))))))))))))

(deftest agents-find-files-by-the-paths-they-are-given
  (c/with-rooms {}
    (fn [{owner :owner open :open}]
      (open
       (fn [host]
         (let [call (c/as host owner) agent (uuid) found (atom nil)
               wiki (c/native host owner (:room-id host))
               root (str "/memories/" (:memory wiki))]
           (is (:receipt (call :save-file (merge {:command (uuid) :path "Trips/Lisbon.md" :text "# Lisbon"
                                                  :basis (:revision (call :files wiki))} wiki))))
           (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
           (with-model (fn [{:keys [step results]}]
                         (case (long step)
                           0 (tool-call "glob" {:pattern (str root "/**/*.md")} 1)
                           1 (tool-call "glob" {:pattern "**/Lisbon.md" :path root} 1)
                           (do (reset! found results) "done")))
             (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Find it"})
             (join! host))
           (is (= 2 (count @found)))
           (is (every? #(str/includes? % "Trips/Lisbon.md") @found) (pr-str @found))))))))

(deftest a-run-can-replay-the-picture-recipe
  (let [guide (slurp (io/resource "is/simm/desktop/worlds.md"))
        recipe (second (re-find #"(?s)## Compose pictures from bytes.*?```clojure\n(.*?)```" guide))
        quoted (atom nil)
        seen (atom nil)]
    (is (some? recipe))
    (fixture
     (fn [open req]
       (open
        (fn [host call]
          (with-model
            (fn [{:keys [step results system]}]
              (case step
                0 (do
                    (is (str/includes? system "art/compose"))
                    (tool-call "clojure_eval"
                               {:code "(do (require '[simmis.art :as art] '[babashka.fs :as fs])
                                          (doseq [p [\"Reference.png\" \"Draft.png\"]]
                                            (fs/write-bytes p (:png (art/compose 4 4 [] {})))))"} 0))
                1 (tool-call "clojure_eval" {:code (str "(do " recipe ")")} 1)
                2 (tool-call "clojure_eval"
                             {:code "(let [{:keys [recipe paths result]} (read-string (slurp \"Review.edn\"))
                                           inputs (into {} (map (fn [[k p]] [k (fs/read-all-bytes p)]) paths))
                                           replay (apply art/compose (conj recipe inputs))]
                                       [(count (:sources result))
                                        (:fits-wallet? (vision/estimate \"Review.png\" {:model \"scripted/rehearsal\" :max-tokens 128}))
                                        (= result (dissoc replay :png))
                                        (= (:sha256 result) (:sha256 (art/inspect (fs/read-all-bytes \"Review.png\"))))])"} 2)
                (do (reset! seen results) "Reviewed.")))
            (with-redefs [vision/estimate (fn [bytes mime opts]
                                            (reset! quoted [(pos? (alength ^bytes bytes)) mime opts])
                                            {:reservation-microdollars 100 :fits-wallet? false})]
              (call :ask-model req)
              (join! host))
            (is (= [true "image/png" {:model "scripted/rehearsal" :max-tokens 128}] @quoted))
            (is (= "=> [2 false true true]" (last @seen)) (pr-str @seen)))))))))

(deftest a-run-selects-shared-sources-and-helpers-use-their-own-forks
  (let [folder (str "/memories/" c/memory)
        price (fn [n] (str "(ns coast.price) (defn fare [n] (* " n " n))"))
        routes "(ns coast.routes (:require [coast.price :as p])) (defn total [n] (inc (p/fare n)))"
        child (fn [access]
                (let [source (str "(ns helper (:require [simmis.memory :as mem]))
                                   (defn main [id & _]
                                     (try "
                                  (when (= :fork access)
                                    (str "(spit " (pr-str (str folder "/src/coast/price.cljc")) " " (pr-str (price 5)) ")"))
                                  "  (mem/with-sources [id] #(require 'coast.routes :reload))
                                     ((resolve 'coast.routes/total) 4)
                                     (catch Exception e (:reason (ex-data e)))))")]
                  (str "(let [team (a/make-agent (a/roster)
                                    {:id :reader :tools #{} :sandbox #{}
                                     :program {:kind :sci :entrypoint 'helper/main :timeout-ms 30000
                                               :source " (pr-str source) "}})]
                          (:run/value @(a/result (a/hire! team :reader
                                         {:task id :access " (pr-str (if access {folder access} {})) "
                                          :settlement :discard}))))")))
        steps [(str "(do (require '[babashka.fs :as fs] '[simmis.memory :as mem] '[dvergr.agent :as a])
                         (def id " (pr-str c/memory) ")
                         (fs/create-dirs \"src/coast\")
                         (spit \"src/coast/price.cljc\" " (pr-str (price 2)) ")
                         (spit \"src/coast/routes.clj\" " (pr-str routes) ")
                         (try (require 'coast.routes) :implicit (catch Exception _ :unloaded)))")
               "(do (mem/with-sources [id] #(require '[coast.routes :as trips]))
                    (trips/total 4))"
               (str "(do (spit \"src/coast/price.cljc\" " (pr-str (price 3)) ")
                         (mem/with-sources [id] #(require 'coast.price :reload))
                         (trips/total 4))")
               "(do (spit \"src/coast/extra.clj\" \"(ns coast.extra)\")
                    (try (mem/with-sources [id] #(throw (ex-info \"stop\" {}))) (catch Exception _ nil))
                    (try (require 'coast.extra) :implicit (catch Exception _ :unloaded)))"
               (child nil) (child :read) (child :fork)
               "(do (mem/with-sources [id] #(require 'coast.price :reload)) (trips/total 4))"]]
    (fixture
     (fn [open req]
       (open
        (fn [host call]
          (let [seen (atom nil)]
            (with-model
              (fn [{:keys [step results]}]
                (reset! seen results)
                (if-let [code (get steps step)] (tool-call "clojure_eval" {:code code} 0) "Done"))
              (let [run (get-in (call :ask-model req) [:receipt :run])]
                (join! host 120000)
                (is (= :completed (:status (turn/receipt host run))))
                (is (= ["=> :unloaded" "=> 9" "=> 13" "=> :unloaded" "=> :denied" "=> 13" "=> 21" "=> 13"] @seen))
                (is (= {"src/coast/price.cljc" (price 3) "src/coast/routes.clj" routes
                        "src/coast/extra.clj" "(ns coast.extra)"}
                       (into {} (map (juxt :path :after)) (:changes (proposed host run))))))))))))))

(deftest a-run-composes-the-shipped-library-with-its-own-code
  (let [source "(ns coast.review (:require [simmis.camera :as camera]))
                (defn picture [trial] (camera/draw \"street\" (:frames trial) {}))"
        steps [(str "(do (require '[babashka.fs :as fs] '[simmis.memory :as mem]
                                 '[simmis.simulation :as sim] '[simmis.library :as lib])
                         (fs/create-dirs \"coast\")
                         (spit \"coast/review.clj\" " (pr-str source) ")
                         (mem/with-sources [" (pr-str c/memory) "] #(require '[coast.review :as review]))
                         (def trial (sim/trial \"(defn init [_] {}) (defn step [s _ _] s)\" {:seconds 1}))
                         [(string? (lib/source 'simmis.scene)) (count (:frames trial))])")
               "(let [r (review/picture trial)]
                  [(count (:frame-sha256 r)) (get-in r [:scene :html-text])])"]
        seen (atom nil)]
    (fixture
     (fn [open req]
       (open
        (fn [host call]
          (with-redefs [world-tools/camera (atom (fn [{:keys [code]}] {:html-text code}))]
            (with-model
              (fn [{:keys [step results]}]
                (reset! seen results)
                (if-let [code (get steps step)] (tool-call "clojure_eval" {:code code} 0) "Done"))
              (call :ask-model req)
              (join! host)
              (is (= ["=> [true 3]" "=> [3 \"street\"]"] @seen))))))))))
