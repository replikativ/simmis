(ns is.simm.desktop.model-turn-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.files :as files]
            [dvergr.discourse :as d]
            [dvergr.chat.agent :as harness]
            [is.simm.desktop.model-context :as context]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.room.store :as store]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.participant :as participant]
            [dvergr.resource :as resource]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.rooms.journal :as journal]))

(defn- uuid [] (str (random-uuid)))

(def ^:private budget
  "The default room budget in microdollars. Rehearsal and admissions charge nothing."
  (long allowance/default-microdollars))

(defn- fixture [exercise]
  (let [path (.toFile (java.nio.file.Files/createTempDirectory "simmis-run-" (make-array java.nio.file.attribute.FileAttribute 0)))
        actor (uuid) agent (uuid)
        open (fn [f]
               (ledger/with-studio path
                 (fn [room]
                   (ops/with-workspace room nil actor {actor "Owner"} nil (constantly nil)
                     (fn [host]
                       (let [call (partial ops/invoke! host actor)]
                         (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                         :persona "reviewer" :policy "manual"})))
                         (f host call)))))))]
    (try (exercise open {:command (uuid) :agent agent :route "rehearsal" :text "Check draft"})
         (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))

(defn- join! [host]
  (when-let [worker (:worker @(:active (:models host)))]
    (is (not= :timeout (deref worker 15000 :timeout)))))

(defn- native [host id]
  (let [control (:control host)]
    (store/-load-run (:store control) (:id control) (parse-uuid id))))

(deftest context-preview-is-passive-and-can-bind-dispatch
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [before @(:state host)
              args (dissoc request :command)
              preview (call :model-context args)
              pinned (assoc request :context-digest (get-in preview [:context :digest]))]
          (is (string? (:context-digest pinned)))
          (is (= preview (call :model-context args)))
          (is (not-any? preview [:messages :text :prompt :evidence]))
          (is (= :denied (:error (call :model-context (assoc args :agent (uuid))))))
          (is (= :stale (:error (call :ask-model (assoc pinned :text "Changed")))))
          (is (= before @(:state host)))
          (is (= budget (:microdollars (turn/view host))))
          (let [id (get-in (call :ask-model pinned) [:receipt :run])]
            (join! host)
            (is (= (:context preview) (:context (turn/receipt host id))))
            (is (= budget (:microdollars (turn/view host)))))))))))

(deftest governed-replay
  (fixture
   (fn [open request]
     (let [ack (atom nil)]
       (open
        (fn [host call]
          (is (= :denied (:error (call :ask-model (assoc request :route "luna")))))
          (is (= :denied (:error (call :ask-model (assoc request :agent (uuid))))))
          (is (= budget (:microdollars (turn/view host))))
          (reset! ack (call :ask-model request))
          (is (:receipt @ack))
          (is (= @ack (call :ask-model request)))
          (is (= :conflict (:error (call :ask-model (assoc request :text "Changed")))))
          (join! host)
          (let [id (get-in @ack [:receipt :run])
                result (:run (call :model-run {:run id}))]
            (is (= [:completed true 0 true] ((juxt :status :settled? :charged :published?) result)))
            (is (= :completed (:run/status (native host id))))
            (is (= [id id] (mapv #(get-in % [:model-run :run]) (:chat (call :workspace {})))))
            (is (= ["Owner" "Ada"] (mapv :author (:chat (call :workspace {})))))
            (is (= (:trigger result) (:reply (last (:chat (call :workspace {})))))))))
       (open
        (fn [host call]
          (is (= budget (:microdollars (turn/view host))))
          (is (= @ack (call :ask-model request)))
          (is (= 2 (count (:chat (call :workspace {})))))
          (is (= budget (:microdollars (turn/view host))))))))))

(deftest stop-before-physical-join
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [entered (promise) leave (java.util.concurrent.CompletableFuture.)]
          (with-redefs [turn/exchange! (fn [_ _ emit!]
                                        (dispatch/admit-model-dispatch!)
                                        (emit! "preview")
                                        (deliver entered true)
                                        (.join leave)
                                        {:content "late answer"})]
            (let [id (get-in (call :ask-model request) [:receipt :run])
                  stop {:command (uuid) :run id}]
              (try
                (is (= true (deref entered 5000 nil)))
                (is (= "preview" (get-in (call :workspace {}) [:models :runs 0 :preview])))
                (is (= :busy (:error (call :ask-model (assoc request :command (uuid))))))
                (is (= :busy (:error (call :set-agent {:agent (:agent request) :basis 1 :command (uuid) :policy "pause"}))))
                (is (:receipt (call :stop-model stop)))
                (is (:receipt (call :stop-model stop)))
                (is (= :stopping (:status (turn/receipt host id))))
                (is (not (:settled? (turn/receipt host id))))
                (finally (.complete leave true) (join! host)))
              (is (= [:cancelled true 0] ((juxt :status :settled? :charged) (turn/receipt host id))))
              (is (= :cancelled (:run/status (native host id))))
              (is (= 1 (count (:chat (call :workspace {})))))
              (is (= budget (:microdollars (turn/view host))))))))))))

(deftest crash-cuts
  (fixture
   (fn [open request]
     (let [lost (uuid) post! d/post!]
       (open
        (fn [host call]
          (with-redefs [d/post! (fn [room m]
                                  (if (= :team (:to m)) (throw (ex-info "before reply" {})) (post! room m)))]
            (is (:receipt (call :ask-model request)))
            (when-let [worker (:worker @(:active (:models host)))]
              (try @worker (catch Exception _ nil))))
          (is (= 1 (count (:chat (call :workspace {})))))
          (journal/record! host turn/fold {:op :ask-model :run lost :command (uuid) :route "rehearsal"})))
       (open
        (fn [host call]
          (is (= :interrupted (:status (turn/receipt host lost))))
          (is (= 2 (count (:chat (call :workspace {})))))
          (is (= budget (:microdollars (turn/view host))))
          (is (:receipt (call :ask-model request)))
          (is (= 2 (count (:chat (call :workspace {})))))))))))

(deftest provider-completion-is-explicit
  (let [probe #(#'turn/answer {:route "luna" :model "codex-subscription-luna-6"} %)
        response {:id "complete" :content "answer" :stop-reason :end-turn}]
    (is (= :completed (:status (probe response))))
    (is (:usage-incomplete? (probe response)))
    (doseq [partial [(dissoc response :id) (assoc response :stop-reason :max-tokens)
                     (assoc response :tool-calls [{:name "external"}]) (assoc response :content "")]]
      (is (thrown? Exception (probe partial))))))

(deftest runs-are-bounded-by-money-not-by-calls
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [calls (atom 0)]
          (with-redefs [turn/exchange! (fn [_ _ _]
                                        (dotimes [_ 12]
                                          (dispatch/admit-model-dispatch!)
                                          (resource/charge-spend! 300M)
                                          (swap! calls inc))
                                        {:content "twelve calls"})]
            (let [ack (call :ask-model request)
                  id (get-in ack [:receipt :run])]
              (join! host)
              (is (= 12 @calls) "no call cap: only money bounds a Run")
              (is (= [:completed true 3600] ((juxt :status :settled? :charged) (turn/receipt host id))))
              (is (= (- budget 3600) (:microdollars (turn/view host))) "the unused split returned to the room")
              (is (= ack (call :ask-model request)))
              (is (= 12 @calls))))))))))

(deftest an-empty-room-refuses-before-starting-a-run
  (fixture
   (fn [open request]
     (binding [allowance/*grants* [{:id :initial :microdollars 1000}]]
       (open
        (fn [host call]
          (with-redefs [turn/exchange! (fn [_ _ _] (resource/charge-spend! 1000M) {:content "spent"})]
            (is (:receipt (call :ask-model request)))
            (join! host))
          (is (zero? (:microdollars (turn/view host))))
          (is (= :limit (:error (call :ask-model (assoc request :command (uuid))))))))))))

(deftest invitations-and-explicit-history
  (fixture
   (fn [open req]
     (let [agent (:agent req) first-run (atom nil) seen (atom [])]
       (with-redefs [turn/exchange! (fn [{:keys [messages]} _ _]
                                     (dispatch/admit-model-dispatch!)
                                     (swap! seen conj (mapv :content messages))
                                     {:content (if (= 1 (count @seen)) "Review complete" "[SKIP]")})]
         (open
          (fn [host call]
            (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid) :policy "contextual"})))
            (doseq [text ["Ambient secret" "Thanks!" "Can you review this draft?"]]
              (is (:receipt (call :post {:command (uuid) :text text}))))
            (let [chat (:chat (call :workspace {}))
                  ask {:agent agent :command (uuid) :route "rehearsal" :message (:id (last chat))}]
              (is (= [nil nil [agent]] (mapv :invitations chat)))
              (is (= budget (:microdollars (turn/view host))))
              (is (= :denied (:error (call :ask-model (assoc ask :message (:id (first chat)))))))
              (reset! first-run (get-in (call :ask-model ask) [:receipt :run]))
              (is (string? @first-run))
              (join! host)
              (is (= :conflict (:error (call :ask-model (assoc ask :command (uuid))))))
              (is (= 4 (count (:chat (call :workspace {})))))
              (is (= ["Can you review this draft?"] (rest (first @seen)))))))
         (open
          (fn [host call]
            (is (= :denied (:error (call :ask-model (assoc req :continue-from (uuid))))))
            (let [next (get-in (call :ask-model (assoc req :continue-from @first-run)) [:receipt :run])]
              (join! host)
              (is (= ["Can you review this draft?" "Review complete" "Check draft"] (rest (last @seen))))
              (is (= [true true 0] ((juxt :silent? :settled? :charged) (turn/receipt host next))))
              (is (= 5 (count (:chat (call :workspace {})))))
              (is (= budget (:microdollars (turn/view host))))
              (is (= :denied (:error (call :ask-model (assoc req :command (uuid) :continue-from next)))))))))))))

(deftest continuation-bounds-and-revocation
  (let [req {:agent "agent" :actor "user" :continue-from "9" :model "local-rehearsal" :text "Next"}
        published {:actor "user" :agent "agent" :status :completed :published? true
                   :text "Question" :answer "Answer" :response "reply"}
        ids (mapv str (range 1 10))
        turns (into {} (map-indexed (fn [i id] [id (assoc published :history (subvec ids 0 i))]) ids))
        proof {:revision "pin"}
        file {:proof proof :text "private file"}
        host {:state (atom {:turns (update turns "1" assoc :source proof :citation "file")})
              :read-source (constantly file)}
        row (context/prepare host req)]
    (is (= (subvec ids 1) (:history row)))
    (is (:trimmed? row))
    (is (= "reply" (:parent row)))
    (is (= 1 (get-in row [:context :prior-sources])))
    (is (= (concat (mapcat identity (repeat 8 ["Question" "Answer"])) ["Next"])
           (map :content (rest (context/messages host row)))))
    (doseq [change [{:agent "other"} {:actor "peer"} {:status :cancelled} {:published? false}]]
      (is (thrown? Exception (context/prepare (update host :state #(atom (update-in @% [:turns "9"] merge change))) req))))
    (is (thrown? Exception (context/messages (assoc host :read-source (constantly nil)) row)))
    (is (thrown? Exception (context/messages host (assoc row :text "Changed"))))
    (is (thrown? Exception (context/prepare host (assoc req :text (apply str (repeat 40001 "x"))))))
    ;; Even with a recorded manifest and no original exchange left in the window.
    (swap! (:state host) assoc-in [:turns "10"] (merge row published))
    (is (thrown? Exception (context/prepare (assoc host :read-source (constantly nil))
                                            (assoc req :continue-from "10"))))))

(deftest dvergr-context-reserves-output-and-only-authorized-tools
  (let [req {:agent "a" :actor "u" :model "small" :text "New task"}
        prior (assoc req :status :completed :published? true :text (apply str (repeat 3000 "Q")) :answer "A")
        host {:state (atom {:turns {"1" prior}})}
        plan (context/prepare host req)
        budget (:context plan)
        exact (+ (:estimated-input budget) context/output-limit)]
    (is (= [] (:tools budget)))
    (is (= ["propose_sci"] (get-in (context/prepare host (assoc req :proposals true)) [:context :tools])))
    (with-redefs [harness/turn-window (constantly exact)]
      (let [narrow (context/prepare host (assoc req :continue-from "1"))]
        (is (:trimmed? narrow))
        (is (= [] (:history narrow)))
        (is (= ["system" "user"] (map :role (context/messages host narrow)))))
      (is (thrown? Exception (context/prepare host (assoc req :proposals true)))))
    (with-redefs [harness/turn-window (constantly (dec exact))]
      (is (thrown? Exception (context/prepare host req))))))

(deftest route-switch-keeps-context-and-accounting
  (binding [turn/*live?* true]
    (fixture
     (fn [open request]
       (open
        (fn [host call]
          (let [seen (atom [])]
            (with-redefs [turn/exchange!
                          (fn [{:keys [messages route]} _ _]
                            (dispatch/admit-model-dispatch!)
                            (swap! seen conj [route (mapv :content (rest messages))])
                            {:id "complete" :stop-reason :end-turn :content "Evidence?"})]
              (let [first-id (get-in (call :ask-model request) [:receipt :run])]
                (join! host)
                (let [follow (assoc request :command (uuid) :route "luna"
                                    :continue-from first-id :text "Use the survey")
                      next-id (get-in (call :ask-model follow) [:receipt :run])]
                  (join! host)
                  (is (= [["rehearsal" ["Check draft"]]
                          ["luna" ["Check draft" "Evidence?" "Use the survey"]]] @seen))
                  (is (= [first-id] (:history (turn/receipt host next-id))))
                  (is (= next-id (get-in (call :ask-model follow) [:receipt :run])))
                  (is (= budget (:microdollars (turn/view host))))
                  (let [[question answer follow-up reply] (:chat (call :workspace {}))]
                    (is (= (:id question) (:thread follow-up) (:thread reply)))
                    (is (= (:id answer) (:reply follow-up)))
                    (is (= (:id follow-up) (:reply reply))))))))))))))

(deftest saved-model-conversation
  (binding [turn/*extra-models* ["another-provider-model"]]
    (fixture
     (fn [open request]
       (let [session (uuid)
             seen (atom [])
             send (assoc request :direct session :text "@ada first")
             configure (fn [call route command]
                         (call :set-agent {:command command :basis (:agent-version (call :workspace {}))
                                           :agent (:agent request) :policy "contextual" :route route}))]
         (with-redefs [turn/exchange!
                       (fn [{:keys [model messages]} _ _]
                         (dispatch/admit-model-dispatch!)
                         (swap! seen conj [model (mapv :content (rest messages))])
                         {:id "ok" :stop-reason :end-turn :content "answer"})]
           (open
            (fn [host call]
              (is (= :denied (:error (configure call "missing" (uuid)))))
              (is (:receipt (configure call "rehearsal" session)))
              (is (= session (:session (last (:agents (call :workspace {}))))))
              (is (:receipt (call :ask-model send)))
              (join! host)
              (is (:receipt (call :post {:command (uuid) :text "ambient"})))))
           (open
            (fn [host call]
              (let [follow (assoc send :command (uuid) :text "@ada next")
                    switch (uuid)]
                (is (:receipt (call :ask-model follow)))
                (join! host)
                (is (:receipt (call :ask-model follow)))
                (is (:receipt (configure call "another-provider-model" switch)))
                (is (= :denied (:error (call :ask-model (assoc follow :command (uuid))))))
                (is (:receipt (call :ask-model (assoc send :route "another-provider-model"
                                                       :command (uuid) :direct switch))))
                (join! host)
                (is (= [["local-rehearsal" ["@ada first"]]
                        ["local-rehearsal" ["@ada first" "answer" "@ada next"]]
                        ["another-provider-model" ["@ada first"]]] @seen))
                (is (= budget (:microdollars (turn/view host)))))))))))))

(deftest assignment-interpreters
  (fixture
   (fn [open {:keys [agent]}]
     (open
      (fn [host call]
        (let [other (uuid)
              evaluate (fn [id code]
                         (let [cmd {:room "team" :text code :command (uuid) :agent id}]
                           (is (:receipt (call :repl cmd)))
                           (deref (:worker @(:notebook host)) 10000 :timeout)
                           (is (:receipt (call :repl cmd)))
                           (:execution (call :execution {:command (:command cmd)}))))]
          (is (:receipt (call :add-agent {:command other :basis 1 :name "Bea" :handle "bea"
                                          :persona "reviewer" :policy "manual"})))
          (is (= :complete (:status (evaluate agent "(def counter (atom 1))"))))
          (is (= :complete (:status (evaluate other "(def counter (atom 12))"))))
          (is (= "2" (:value (evaluate agent "(swap! counter inc)"))))
          (is (= "2" (:value (evaluate agent "@counter"))))
          (is (= "12" (:value (evaluate other "@counter"))))
          (let [child (d/fork-room (:control host) {:isolation :ctx})
                endpoint (get-in @(:state host) [:roster agent :actor])]
            (try
              (is (= "3" (:value (participant/evaluate! child endpoint "(swap! counter inc)"
                                                         {:timeout-ms 3000 :authorize! (constantly nil)
                                                          :output-limit 4000 :realize? true}))))
              (is (= "2" (:value (evaluate agent "@counter"))))
              (finally (d/discard child))))
          (is (= :denied (:error (call :repl {:room "team" :agent (uuid) :command (uuid) :text "0"}))))
          (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis (:agent-version (call :workspace {})) :policy "pause"})))
          (is (= :denied (:error (call :repl {:room "team" :agent agent :command (uuid) :text "0"}))))
          (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis 3 :policy "manual"})))
          (is (= :failed (:status (evaluate agent "@counter"))))))))))

(deftest funded-assignment
  (fixture
   (fn [open {:keys [agent] :as req}]
     (let [grant [{:id :initial :microdollars 5000}]
           seen (atom nil)]
       (binding [allowance/*grants* grant turn/*live?* true]
         (open
          (fn [host call]
            (let [session (uuid)]
              (is (:receipt (call :set-agent {:command session :basis 1 :agent agent :policy "contextual"
                                              :instructions "Always give units." :route "luna"})))
              (with-redefs [turn/exchange! (fn [turn _ _]
                                             (reset! seen [(some? (resource/current-payer)) (-> turn :messages first :content)])
                                             (dispatch/admit-model-dispatch!)
                                             (resource/charge-spend! 1500M)
                                             {:id "done" :stop-reason :end-turn :content "3 miles"})]
                (is (:receipt (call :ask-model (assoc req :direct session :route "luna"))))
                (join! host))
              (is (true? (first @seen)))
              (is (re-find #"Always give units" (or (second @seen) "")))
              (is (= :completed (-> host turn/view :runs first :status)))
              (is (= 1500 (-> host turn/view :runs first :charged)))
              (is (= 3500 (:microdollars (turn/view host)))))))
         (open (fn [host _] (is (= 3500 (:microdollars (turn/view host)))))))
       (open (fn [host _] (is (= 3500 (:microdollars (turn/view host))))))))))

(deftest reviewed-sci
  (binding [turn/*live?* true]
    (fixture
     (fn [open {:keys [agent] :as req}]
       (open
        (fn [host call]
          (let [code "(+ 3 4)"
                propose (fn []
                          (let [run (get-in (call :ask-model (assoc req :command (uuid) :route "luna")) [:receipt :run])]
                            (join! host)
                            (is (= code (get-in (call :model-run {:run run}) [:run :proposal])))
                            (is (false? (:recorded (call :execution {:command run}))))
                            {:room "team" :command run :text code :agent agent :decision "approved"}))]
            (is (:receipt (call :set-agent {:agent agent :command (uuid) :basis 1 :policy "contextual" :proposals true})))
            (with-redefs [turn/exchange! (fn [_ _ _]
                                           (dispatch/admit-model-dispatch!)
                                           {:id "proposal" :stop-reason :tool-use
                                            :tool-calls [{:name "propose_sci" :input {:code code}}]})]
              (let [cmd (propose)]
                (is (= :denied (:error (call :repl (assoc cmd :text "(+ 2 3)")))))
                (is (:receipt (call :repl cmd)))
                (deref (:worker @(:notebook host)) 10000 :timeout)
                (is (= "7" (get-in (call :execution {:command (:command cmd)}) [:execution :value])))
                (is (:receipt (call :repl cmd)))
                (is (= :conflict (:error (call :repl (assoc cmd :decision "rejected"))))))
              (let [cmd (propose)]
                (is (:receipt (call :repl (assoc cmd :decision "rejected"))))
                (deref (:worker @(:notebook host)) 10000 :timeout)
                (is (= :rejected (get-in (call :execution {:command (:command cmd)}) [:execution :status])))
                (is (= :conflict (:error (call :repl cmd)))))))))))))

(deftest an-assignment-finds-the-attached-memories-in-its-model-context
  (fixture
   (fn [open {:keys [agent] :as req}]
     (let [seen (atom nil)
           root (.toFile (java.nio.file.Files/createTempDirectory "simmis-memory-" (make-array java.nio.file.attribute.FileAttribute 0)))]
       (try
         (with-redefs [turn/exchange! (fn [{:keys [messages]} _ _]
                                       (dispatch/admit-model-dispatch!)
                                       (reset! seen (:content (first messages)))
                                       {:content "[SKIP]"})]
           (open
            (fn [host _]
              (files/with-stores root
                (fn [lookup]
                  (let [host (assoc host :file-conn lookup)
                        call (partial ops/invoke! host (:owner host))
                        save! (fn [path]
                                (let [conn (lookup "team")]
                                  (is (:receipt (files/save! conn "owner" {:memory "team" :generation 1 :command (uuid)
                                                                           :basis (files/head conn) :path path :text "# Draft"})))))]
                    (save! "Procedures/Intake.md")
                    (let [{:keys [memories]} (call :agent-memories {:agent agent})]
                      (is (= [{:id "team" :rights #{:read :propose} :default? true :native? true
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
                          (is (= "Memories attached to this room:\n- memory team (default, read): 2 files, 2 pages, 0 Clojure sources"
                                 (second (re-find #"(?s)\n\n(Memories attached.*)$" @seen))))
                          (is (= :completed (:status (turn/receipt host run))))
                          (is (string? (:presented (turn/receipt host run))))))
                      (testing "a changed assignment makes the pin stale"
                        (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis 1 :policy "manual" :instructions "Be brief."})))
                        (is (= :stale (:error (call :ask-model (assoc pinned :command (uuid))))))))
                    (testing "a paused assignment finds nothing"
                      (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis (:agent-version (call :workspace {})) :policy "pause"})))
                      (is (= :denied (:error (call :agent-memories {:agent agent})))))))))))
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))))
