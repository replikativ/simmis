(ns is.simm.desktop.draft-evaluation-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.batches :as batches]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.draft-evaluation :as evaluation]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.desktop.scripted :refer [fixture join! tool-call uuid with-model]]
            [jsonista.core :as json]))

(defn- draft! [host call path]
  (let [conn ((:file-conn host) c/memory)]
    (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn) :path path :text "Initial"})
    (get-in (call :save-draft {:command (uuid) :memory c/memory :basis (files/head conn)
                               :path path :text "Draft"}) [:receipt :proposal])))

(defn- editor [path text]
  (fn [{:keys [step]}]
    (case step
      0 (tool-call "read_file" {:path path} 0)
      1 (tool-call "write_file" {:path path :content text} 0)
      "Done")))

(defn- client [host]
  (let [session (mcp/session host (:owner host))
        rpc #(mcp/handle! session {:jsonrpc "2.0" :id 1 :method %1 :params %2})]
    (rpc "initialize" {:protocolVersion "2025-06-18" :capabilities {}
                       :clientInfo {:name "test" :version "1"}})
    (mcp/handle! session {:jsonrpc "2.0" :method "notifications/initialized"})
    (fn [tool args]
      (let [reply (rpc "tools/call" {:name (str "simmis_" (name tool)) :arguments args})]
        (is (false? (get-in reply [:result :isError])))
        (json/read-value (get-in reply [:result :content 0 :text]) json/keyword-keys-object-mapper)))))

(deftest a-check-is-specific-to-the-reference-and-draft
  (let [draft {:id "draft" :version 1 :tip "head" :status :draft :memory c/memory :paths ["Plan.md"]}
        checks (fn [answer] {[c/room c/memory "Plan.md"] [(evaluation/text-check "Plan" {:equals answer})]})
        registry (checks "yes")
        offer (first (evaluation/choices registry c/room draft))
        turn {:run "r" :status :completed :revision-plan {:evaluation offer}}]
    (is (= :interrupted (:phase (evaluation/progress turn nil))))
    (is (empty? (evaluation/choices registry c/room (assoc draft :status :open))))
    (is (empty? (evaluation/choices registry c/room (assoc draft :changes [{:path "Plan.md" :change :removed}]))))
    (is (thrown? Exception (evaluation/resolve! (checks "no") c/room draft (:id offer))))
    (is (thrown? Exception (evaluation/resolve! registry c/room (assoc draft :tip "other") (:id offer))))
    (is (thrown? Exception ((:check (evaluation/resolve! registry c/room draft (:id offer))) (byte-array [-1]))))))

(deftest a-measured-revision-through-mcp-survives-restart
  (fixture
   (fn [open req]
     (let [saved (atom nil) path "Plan.md"]
       (open
        (fn [host _]
          (let [room (:room-id host)
                started (promise)
                release (promise)
                checker (update (evaluation/text-check "Check handoff" {:equals "Expected"})
                                :check (fn [check]
                                         (fn [bytes]
                                           (deliver started true)
                                           (deref release 30000 false)
                                           (check bytes))))
                configured (assoc host :draft-checks {[room c/memory path] [checker]})
                call (c/as configured (:owner host))
                client! (client configured)
                id (draft! host call path)
                target {:memory c/memory :proposal id}
                offer (get-in (client! :read-proposal target) [:proposal :evaluations 0])
                params (assoc req :review id :evaluation (:id offer))
                preview (dissoc params :command)]
            (is (= ["Check handoff" path 1] ((juxt :label :path :cases) offer)))
            (is (= #{:id :label :path :cases} (set (keys offer))))
            (is (nil? (get-in ((c/as host (:owner host)) :read-proposal target) [:proposal :evaluations])))
            (is (= :stale (:error ((c/as host (:owner host)) :ask-model params))))
            (is (= :invalid (:error (call :ask-model (assoc params :stack true)))))
            (is (= :invalid (:error (call :ask-model (assoc params :repair 1)))))
            (is (empty? (:turns @(:state host))))
            (with-model (editor path "Expected")
              (let [digest #(get-in (call :model-context %) [:context :digest])
                    pin (digest preview)
                    request (assoc params :room room :context-digest pin)
                    _ (is (and pin (not= pin (digest (dissoc preview :evaluation)))))
                    receipt (:receipt (client! :ask-model request))
                    run (:run receipt)]
                (is (string? run))
                (try
                  (is (= true (deref started 30000 false)))
                  (is (= :checking (get-in (call :model-run {:run run}) [:run :measurement :phase])))
                  (is (= :stale (:error (call :stop-model {:run run :command (uuid)}))))
                  (finally (deliver release true)))
                (join! host)
                (let [score (get-in (call :model-run {:run run}) [:run :measurement])]
                  (is (= [:matched 1 2] [(:phase score) (get-in score [:score :passed]) (get-in score [:output :version])]))
                  (is (= "matched" (get-in (client! :model-run {:room room :run run}) [:run :measurement :phase])))
                  (is (= score (get-in (call :workspace {}) [:models :runs 0 :measurement])))
                  (is (= receipt (:receipt (client! :ask-model request))))
                  (is (= :stale (:error (call :ask-model (assoc params :command (uuid))))))
                  (is (= 1 (count (:turns @(:state host)))))
                  (reset! saved [run score])))))))
       (open
        (fn [host call]
          (let [[run score] @saved
                conn ((:file-conn host) c/memory)]
            (is (= score (get-in (call :model-run {:run run}) [:run :measurement])))
            (is (:receipt (call :arrange-files {:room c/room :memory c/memory :generation 1
                                                :kind "hide" :command (uuid) :basis (files/head conn)
                                                :files [{:path path}]})))
            (is (nil? (get-in (call :model-run {:run run}) [:run :measurement])))
            (is (nil? (get-in (call :workspace {}) [:models :runs 0 :measurement]))))))))))

(deftest a-model-comes-with-a-repeatability-check
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [path "Town.model.clj" draft (draft! host call path)
              offer (get-in (call :read-proposal {:memory c/memory :proposal draft}) [:proposal :evaluations 0])
              request (assoc req :review draft :evaluation (:id offer))
              code "(defn init [_] 1) (defn step [s _ _] (inc s)) (defn view [s] {:metrics {:total s}})"]
          (is (= path (:path offer)))
          (with-model (editor path code)
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (is run)
              (join! host)
              (is (= :matched (get-in (call :model-run {:run run}) [:run :measurement :phase])))
              (is (= :draft (get-in (call :read-proposal {:memory c/memory :proposal draft}) [:proposal :status])))))))))))

(deftest a-coordinator-programs-an-experiment-inside-a-run
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [program
              "(do
                 (require '[dvergr.agent :as agent])
                 (let [team (agent/make-agent (agent/roster)
                              {:id :carrier :tools #{} :sandbox #{}
                               :program {:kind :sci :entrypoint 'carrier/main :timeout-ms 30000
                                         :source \"(ns carrier) (defn main [task] (min 2 (:orders task)))\"}})
                       cases (mapv (fn [n]
                                     (agent/environment
                                      {:id (keyword \"delivery\" (str \"case-\" n)) :task {:orders n}
                                       :verifier {:id :checks/expect :version 1}
                                       :expect {:equals n}
                                       :world {:isolation :ctx :settlement :discard}})) [1 3])
                       experiment (agent/experiment
                                   {:id :delivery/test
                                    :dataset (agent/dataset {:id :delivery/orders :environments cases})
                                    :candidates [(agent/lookup team :carrier)] :repetitions 1})
                       result @(agent/run-experiment! team experiment {:parallelism 2})]
                   [(:status result) (sort (map :reward (get-in result [:scorecard :scorecard/entries])))]))"
              seen (atom nil)]
          (with-model (fn [{:keys [step results]}]
                        (if (zero? step) (tool-call "clojure_eval" {:code program} 0)
                            (do (reset! seen results) "Done")))
            (is (:receipt (call :ask-model request)))
            (join! host 120000)
            (is (re-find #"\[:completed \(0\.0 1\.0\)\]" (str @seen)) (str @seen)))))))))

(deftest a-limited-revision-cannot-refill-between-calls
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [id (draft! host call "Plan.md")
              req (assoc request :review id :max-microdollars 4096)
              calls (atom 0)]
          (with-model (fn [{:keys [system task]}]
                        (swap! calls inc)
                        (is (re-find #"Proposal ID " (str system task)))
                        (when (> @calls 1) (throw (ex-info "Unexpected refill" {})))
                        (tool-call "read_file" {:path "Plan.md"} 300))
            (let [preview (dissoc req :command)
                  digest (get-in (call :model-context preview) [:context :digest])]
              (is digest)
              (is (= :invalid (:error (call :ask-model (assoc req :repair 1)))))
              (is (= :invalid (:error (call :ask-model (assoc req :helper-reserve 1)))))
              (is (= :stale (:error (call :ask-model (assoc req :max-microdollars 9000 :context-digest digest)))))
              (let [run (get-in (call :ask-model (assoc req :context-digest digest)) [:receipt :run])]
                (is run)
                (join! host)
                (let [r (:run (call :model-run {:run run}))]
                  (is (= 1 @calls))
                  (is (= 4096 (:budget-at-start r)))
                  (is (= 300 (:charged r)))
                  (is (= 1 (get-in r [:accounting :refused])))))))))))))

(deftest a-workflow-preview-binds-the-output-and-check-through-mcp
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [path "Team.clj" output "Result.txt"
              source "(ns workflow) (defn run [{:keys [folder]}] (spit (str folder \"/Result.txt\") \"Done\") \"Ready\")"
              room (:room-id host)
              configured (assoc host :draft-checks {[room c/memory output] [(evaluation/text-check "Result" {:equals "Done"})]})
              client! (client configured)
              local (c/as configured (:owner host))
              conn ((:file-conn host) c/memory)
              _ (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn) :path path :text "Initial"})
              id (get-in (call :save-draft {:command (uuid) :memory c/memory :basis (files/head conn)
                                            :path path :text source}) [:receipt :proposal])
              target {:memory c/memory :proposal id}
              proposal (:proposal (client! :read-proposal target))
              doc (:document (client! :read-proposal (assoc target :path path :version 1 :side "after")))
              program {:path path :source-id (:source-id doc) :timeout-ms 30000 :output output}
              params (assoc (dissoc req :command) :room room :review id :workflow program :max-microdollars 1000000)
              preview (client! :model-context params)
              check (first (:evaluations preview))
              reviewed (assoc params :evaluation (:id check))
              digest (get-in (client! :model-context reviewed) [:context :digest])
              request (assoc reviewed :command (uuid) :context-digest digest)]
          (is (some #(= (:agent req) (:id %)) (:rehearsal-agents proposal)))
          (is (= [source (:source-id doc)] ((juxt :after :source-id) (first (:changes proposal)))))
          (is (= (:tip proposal) (get-in preview [:context :review-basis :tip])))
          (is (some #(and (:propose? %) (= c/memory (:memory %))) (:access preview)))
          (is (= output (:path check)))
          (is (not= digest (get-in preview [:context :digest])))
          (is (= :invalid (:error (local :model-context (assoc-in params [:workflow :output] "../elsewhere")))))
          (doseq [changed [(dissoc request :evaluation)
                           (assoc request :text "Another task")
                           (assoc-in request [:workflow :source-id] (uuid))
                           (assoc-in request [:workflow :output] "Other.txt")]]
            (is (= :stale (:error (local :ask-model changed)))))
          (is (empty? (:turns @(:state host))))
          (let [receipt (:receipt (client! :ask-model request))]
            (is (:run receipt))
            (join! host)
            (let [entry (:run (client! :model-run {:room room :run (:run receipt)}))]
              (is (= "matched" (get-in entry [:measurement :phase])) (pr-str (select-keys entry [:status :failure-detail :failure :settlement-status]))))
            (is (= receipt (:receipt (client! :ask-model request))))
            (is (= :stale (:error (local :ask-model (assoc request :command (uuid))))))
            (is (= 1 (count (:turns @(:state host))))))))))))

(defn- cancel-and-resume! [host run]
  (let [service (batches/service nil)
        sample worlds/verified-sample
        gate (promise) sampling (promise) stopped (promise) done (promise)
        watch (fn [_ _ _ s]
                (let [m (get-in s [:turns run :measurement])]
                  (case (:phase m)
                    :sampling (deliver sampling m)
                    :batch-stopped (deliver stopped m)
                    (when (empty? (:experiments s)) (deliver done m)))))]
    (add-watch (:state host) ::phase watch)
    (try
      (with-redefs [worlds/verified-sample
                    (fn [text seed seconds inputs]
                      (when (= 27 seed) (deref gate 30000 false))
                      (sample text seed seconds inputs))]
        (ops/with-experiment-supervision (assoc host :batches service)
          (fn [root]
            (let [{:keys [output job]} (deref sampling 30000 nil)
                  {:keys [review memory evaluation]} (get-in @(:state host) [:turns run :revision-plan])
                  pin (merge output (select-keys job [:attempt :batch_id])
                             {:memory memory :proposal review :generation 1 :path (:path evaluation)})
                  action #(get-in ((c/as root (:owner host)) :simulation-job (assoc pin :batch %)) [:job])]
              (is (:batch_id job))
              (when job
                (is (= :cancelled (:status (action "cancel"))))
                (deliver gate true)
                (is (= :cancelled (get-in (deref stopped 30000 nil) [:job :status])))
                (is (nil? (:score (deref stopped 0 nil))))
                (let [resumed (action "resume")]
                  (is (= (:batch_id job) (:batch_id resumed)))
                  (is (not= (:attempt job) (:attempt resumed)))
                  (is (= (:attempt resumed) (get-in (deref done 30000 nil) [:job :attempt])))))))))
      (finally
        (deliver gate true)
        (remove-watch (:state host) ::phase)
        (batches/close! service)))))

(deftest a-published-workflow-can-finish-its-experiment-after-reopen
  (fixture
   (fn [open req]
     (let [path "Team.clj" output "Result.model.clj"
           model "(defn init [_] {}) (defn step [s _ _] s) (defn view [_] {:metrics {:orders 7}})"
           source (str "(ns workflow) (defn run [{:keys [folder]}] (spit (str folder \"/" output "\") "
                       (pr-str model) ") \"Ready\")")
           batch {:seconds 1 :workers 1 :seed 27 :repetitions 3}
           run (atom nil) settled (atom nil)]
       ;; End the first process after publication, before any observation.
       (open
        (fn [host call]
          (let [conn ((:file-conn host) c/memory)
                room (:room-id host)
                client! (client host)
                _ (doseq [p [path "Result.scene.js" output]]
                    (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                     :path p :text "Initial"}))
                id (get-in (call :save-draft {:command (uuid) :memory c/memory :basis (files/head conn)
                                              :path path :text source}) [:receipt :proposal])
                doc (:document (client! :read-proposal {:memory c/memory :proposal id :version 1
                                                         :path path :side "after"}))
                workflow {:path path :source-id (:source-id doc) :timeout-ms 30000 :output output}
                params (assoc (dissoc req :command) :room room :review id :workflow workflow :max-microdollars 100000)
                offer (first (:evaluations (client! :model-context params)))
                preview (assoc params :evaluation (:id offer) :workflow (assoc workflow :batch batch))
                digest (get-in (client! :model-context preview) [:context :digest])
                request (assoc preview :command (uuid) :context-digest digest)]
            (is (= :invalid (:error (call :model-context (dissoc preview :evaluation)))))
            (is (= :invalid (:error (call :model-context (assoc-in preview [:workflow :batch :workers] 3)))))
            (is (= :invalid (:error (call :model-context (assoc-in preview [:workflow :batch :verify] false)))))
            (is (= :stale (:error (call :ask-model (assoc-in request [:workflow :batch :seed] 28)))))
            (with-redefs [batches/engine (update batches/engine :version inc)]
              (is (= :stale (:error (call :ask-model request)))))
            (is (empty? (:turns @(:state host))))
            (reset! run (get-in (client! :ask-model request) [:receipt :run]))
            (join! host)
            (is (= :batch-ready (get-in (call :model-run {:run @run}) [:run :measurement :phase])))
            (is (= #{@run} (:experiments @(:state host)))))))
       (open
        (fn [host call]
          (cancel-and-resume! host @run)
          (let [{:keys [phase job score] :as result} (get-in (call :model-run {:run @run}) [:run :measurement])]
            (is (= :matched phase) (pr-str result))
            (is (= batch (:batch result)))
            (is (= 1 (:passed score)))
            (is (and (:repeatable? job) (:batch_id job) (:result-id job)))
            (is (= 3 (:done job)))
            (is (= 7.0 (get-in job [:means "orders"])))
            (reset! settled result))))
       (open
        (fn [host call]
          (is (empty? (:experiments @(:state host))))
          (is (= @settled (get-in (call :model-run {:run @run}) [:run :measurement])))
          (is (= [@run] (keys (:turns @(:state host)))))))))))

(deftest sharing-an-agent-does-not-share-workflow-approval
  (c/with-rooms {:peers ["Reviewer"]}
    (fn [{:keys [owner peers open]}]
      (open
       (fn [host]
         (let [call (c/as host owner) guest (c/as host (first peers)) agent (uuid)
               _ (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                 :persona "reviewer" :policy "manual"})))
               _ (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis 1 :ask "room"
                                                 :policy "contextual" :route "rehearsal"})))
               id (draft! host call "Team.clj")
               request {:agent agent :review id :text "Run" :route "rehearsal" :max-microdollars 1000000
                        :workflow {:path "Team.clj" :source-id (uuid) :timeout-ms 10000}}]
           (is (some #(= agent (:id %)) (:agents (guest :workspace {}))))
           (is (= :denied (:error (guest :model-context request))))
           (is (= :denied (:error (guest :ask-model (assoc request :command (uuid) :context-digest (uuid))))))
           (is (empty? (:turns @(:state host))))))))))

(deftest saving-the-workflow-page-invalidates-an-earlier-preview
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [path "Team.clj"
              scope {:memory c/memory :generation 1}
              change! (fn [scope text]
                        (call :save-file (assoc scope :basis (:revision (call :files scope))
                                              :command (uuid) :path path :text text)))
              original "(ns workflow)\n;; initial\n\n(defn run [_] \"First\")"
              program "(ns workflow)\n;; proposed\n\n(defn run [_] \"First\")"
              _ (is (:receipt (change! scope original)))
              draft (get-in (change! (assoc scope :proposal "new") program) [:receipt :proposal])
              target {:memory c/memory :proposal draft}
              _ (is (:receipt (change! scope "(ns workflow)\n;; initial\n\n(defn run [_] \"Updated\")")))
              read! #(first (get-in (call :read-proposal target) [:proposal :changes]))
              source-id (:source-id (read!))
              ask (assoc req :review draft :max-microdollars 1000000
                         :workflow {:path path :source-id source-id :timeout-ms 5000})
              digest (get-in (call :model-context (dissoc ask :command)) [:context :digest])]
          (is (= "(ns workflow)\n;; proposed\n\n(defn run [_] \"Updated\")"
                 (get-in (call :files (assoc scope :proposal draft :path path)) [:document :text])))
          (is (= program (:after (read!))) "the inspected source is the saved version")
          (is (and source-id digest))
          (is (:receipt (change! (assoc scope :proposal draft) "(ns workflow) (defn run [_] \"Second\")")))
          (is (not= source-id (:source-id (read!))))
          (is (= :stale (:error (call :ask-model (assoc ask :context-digest digest)))))
          (is (empty? (:turns @(:state host))))))))))
