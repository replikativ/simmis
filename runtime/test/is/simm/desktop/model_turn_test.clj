(ns is.simm.desktop.model-turn-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.model.provider :as p]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.files :as files]
            [dvergr.discourse :as d]
            [dvergr.chat.agent :as harness]
            [is.simm.desktop.model-context :as context]
            [dvergr.room.store :as store]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.participant :as participant]
            [dvergr.resource :as resource]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.rooms.journal :as journal]
            [is.simm.memory :as memory]))

(defn- uuid [] (str (random-uuid)))

;; A scripted model behind every route. `respond` receives each model step
;; as {:route :model :system :task :results :step} and answers a string (the
;; final answer) or a provider response. Each output token costs one
;; microdollar.
(defonce ^:private respond (atom nil))

(defn- role-of [m]
  (let [r (or (:message/role m) (:role m))] (if (string? r) (keyword r) r)))

(defrecord ScriptedModel []
  p/LLMProvider
  (provider-id [_] ::scripted) (api-type [_] ::scripted)
  (build-request [_ _ _] (throw (ex-info "no requests" {})))
  (create-accumulator [_ _] {}) (accumulate-event [_ state _ _ _] state) (extract-response [_ state] state)
  p/MessageFormatter
  (format-messages [_ messages _]
    (mapv (fn [m] (cond-> {:role (role-of m) :content (str (or (:message/content m) (:content m)))}
                    (:message/tool-use-id m) (assoc :tool-use-id (:message/tool-use-id m))))
          messages))
  p/DirectChat
  (direct-chat [_ messages {:keys [model]}]
    (p/before-dispatch!)
    (let [by-role (group-by :role messages)
          answer (@respond {:route (subs model (count "scripted/")) :model model
                            :system (:content (first (by-role :system)))
                            :task (:content (first (by-role :user)))
                            :results (mapv :content (by-role :tool-result))
                            :step (count (by-role :assistant))})]
      (merge {:usage {:input-tokens 0 :output-tokens 0} :usage-final? true}
             (if (string? answer)
               {:content answer :stop-reason :end-turn}
               (assoc answer :stop-reason (if (seq (:tool-calls answer)) :tool-use :end-turn)))))))

(defn- with-model*
  [respond-fn f]
  (providers/register! ::scripted (->ScriptedModel))
  (reset! respond respond-fn)
  (with-redefs [turn/model-policy
                (fn [{:keys [route]}]
                  (let [id (str "scripted/" route)]
                    (registry/register-model! {:id id :provider ::scripted :name id :context-window 200000
                                               :max-output-tokens 4096 :capabilities #{:tools}
                                               :pricing {:input 0 :output 1}})
                    {:provider ::scripted :model id}))]
    (try (f) (finally (reset! respond nil)))))

(defmacro ^:private with-model
  "Run body while every turn's route calls the scripted model, answering
   each step with (respond-fn step)."
  [respond-fn & body]
  `(with-model* ~respond-fn (fn [] ~@body)))

(defn- tool-call
  "A model step that calls tool with input and costs tokens microdollars."
  [tool input tokens]
  {:content "" :tool-calls [{:id (str (random-uuid)) :name tool :input input}]
   :usage {:input-tokens 0 :output-tokens tokens}})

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
                     (fn [desk]
                       (files/with-stores path
                         (fn [lookup]
                           (let [host (assoc desk :file-conn lookup)
                                 call (partial ops/invoke! host actor)]
                             (ops/with-memory-tools host
                               (fn []
                                 (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                                 :persona "reviewer" :policy "manual"})))
                                 (f host call)))))))))))]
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
          (with-model (fn [_]
                        (deliver entered true)
                        ;; interruptible: cancelling the Run interrupts its model call
                        (.get leave)
                        "late answer")
           (let [id (get-in (call :ask-model request) [:receipt :run])
                  stop {:command (uuid) :run id}]
              (try
                (is (= true (deref entered 5000 nil)))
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

(deftest run-outcomes-are-explicit
  (let [outcome #(#'turn/outcome (merge {:run/status :completed :run/settlement-status :merged} %) %2)]
    (is (= [:completed "answer"] ((juxt :status :answer) (outcome {:run/value "answer"} nil))))
    (is (:silent? (outcome {:run/value "[SKIP]"} nil)))
    (is (= "(+ 1 2)" (:proposal (outcome {:run/value "done"} "(+ 1 2)"))))
    (is (:silent? (outcome {:run/value ""} nil)) "a silent Run's value is empty")
    (is (= :failed (:status (outcome {:run/value (apply str (repeat 16001 "x"))} nil))))
    (is (= :cancelled (:status (outcome {:run/status :cancelled} nil))))
    (is (= :dropped (:edits (outcome {:run/value "a" :run/settlement-status :review} nil))))))

(deftest runs-are-bounded-by-money-not-by-calls
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [calls (atom 0)]
          (with-model (fn [{:keys [step]}]
                        (swap! calls inc)
                        (if (< step (dec turn/max-model-steps))
                          (tool-call "write_file" {:path (str "/step-" step ".md") :content "x"} 300)
                          {:content "twelve calls" :usage {:input-tokens 0 :output-tokens 300}}))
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
          (with-model (constantly {:content "spent" :usage {:input-tokens 0 :output-tokens 1000}})
            (do (is (:receipt (call :ask-model request)))
                 (join! host)))
          (is (zero? (:microdollars (turn/view host))))
          (is (= :limit (:error (call :ask-model (assoc request :command (uuid))))))))))))

(deftest invitations-and-explicit-history
  (fixture
   (fn [open req]
     (let [agent (:agent req) first-run (atom nil) seen (atom [])]
       (with-model (fn [{:keys [task]}]
                     (swap! seen conj task)
                     (if (= 1 (count @seen)) "Review complete" "[SKIP]"))
        (do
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
              (is (= "Can you review this draft?" (first @seen))))))
         (open
          (fn [host call]
            (is (= :denied (:error (call :ask-model (assoc req :continue-from (uuid))))))
            (let [next (get-in (call :ask-model (assoc req :continue-from @first-run)) [:receipt :run])]
              (join! host)
              (is (re-find #"(?s)Can you review this draft\?.*Review complete.*Check draft$" (last @seen)))
              (is (= [true true 0] ((juxt :silent? :settled? :charged) (turn/receipt host next))))
              (is (= 5 (count (:chat (call :workspace {})))))
              (is (= budget (:microdollars (turn/view host))))
              (is (= :denied (:error (call :ask-model (assoc req :command (uuid) :continue-from next))))))))))))))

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
            (with-model
              (fn [{:keys [route task]}]
                (swap! seen conj [route task])
                "Evidence?")
             (let [first-id (get-in (call :ask-model request) [:receipt :run])]
                (join! host)
                (let [follow (assoc request :command (uuid) :route "luna"
                                    :continue-from first-id :text "Use the survey")
                      next-id (get-in (call :ask-model follow) [:receipt :run])]
                  (join! host)
                  (is (= ["rehearsal" "Check draft"] (first @seen)))
                  (is (= "luna" (first (second @seen))))
                  (is (re-find #"(?s)Check draft.*Evidence\?.*Use the survey$" (second (second @seen))))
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
         (with-model
           (fn [{:keys [route task]}]
             (swap! seen conj [route task])
             "answer")
          (do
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
                (is (= [["rehearsal" "@ada first"]
                        ["rehearsal" "Earlier in this conversation:\n\nRequest: @ada first\n\nYou answered: answer\n\nNow the request:\n\n@ada next"]
                        ["another-provider-model" "@ada first"]] @seen))
                (is (= budget (:microdollars (turn/view host))))))))))))))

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
              (with-model (fn [{:keys [system]}]
                            (reset! seen [(some? (resource/current-payer)) system])
                            {:content "3 miles" :usage {:input-tokens 0 :output-tokens 1500}})
                (do (is (:receipt (call :ask-model (assoc req :direct session :route "luna"))))
                     (join! host)))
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
            (with-model (fn [{:keys [step]}]
                          (if (zero? step) (tool-call "propose_sci" {:code code} 0) "Proposed."))
             (do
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
                (is (= :conflict (:error (call :repl cmd))))))))))))))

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
        (let [conn ((:file-conn host) "team")
              seen (atom [])]
          (is (:receipt (files/save! conn "owner" {:memory "team" :generation 1 :command (uuid)
                                                   :basis (files/head conn) :path "Procedures/Intake.md"
                                                   :text "# Intake\nCheck the contract."})))
          (with-model
            (fn [{:keys [step system results]}]
              (swap! seen conj system)
              (case step
                0 (tool-call "read_file" {:path "/memories/team/Procedures/Intake.md"} 0)
                1 (tool-call "write_file" {:path "/memories/team/Procedures/Intake.md"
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
                  (is (re-find #"^team\n" listed))))
              (testing "the room's Memory is unchanged: the edit stays in the workspace"
                (is (= "# Intake\nCheck the contract." (:text (files/document conn {:path "Procedures/Intake.md"})))))
              (testing "the first Run starts a new session"
                (is (re-find #"Your REPL session is new" (first @seen)))))
            (reset! seen [])
            (let [ack (call :ask-model (assoc req :command (uuid) :text "Again"))
                  run (get-in ack [:receipt :run])]
              (is (:receipt ack) (pr-str ack))
              (join! host)
              (testing "the next Run continues the workspace and is told what is not adopted"
                (is (re-find #"continues from your last completed Run" (first @seen)))
                (is (re-find #"Not yet adopted into the room: /memories/team \(1 changed: Procedures/Intake.md\)"
                             (first @seen)))
                (let [[read _ listed] (read-string (get-in @(:state host) [:turns run :answer]))]
                  (is (re-find #"Check the contract twice" read))
                  (is (re-find #"kept" listed))))))))))))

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
            (let [conn ((:file-conn host) "team")
                  path "/memories/team/Procedures/Intake.md"]
              (is (:receipt (files/save! conn "owner" {:memory "team" :generation 1 :command (uuid)
                                                       :basis (files/head conn) :path "Procedures/Intake.md"
                                                       :text "# Intake\nCheck the contract."})))
              (with-model
                (fn [{:keys [step results]}]
                  (case step
                    0 (tool-call "read_file" {:path path} 0)
                    1 (do (reset! withdrawn #{:propose})
                          (tool-call "write_file" {:path path :content "changed"} 0))
                    2 (tool-call "shell" {:command (str "cat " path)} 0)
                    3 (do (reset! withdrawn #{:read :propose})
                          (tool-call "shell" {:command (str "cat " path " || echo refused")} 0))
                    4 (tool-call "clojure_eval" {:code (str "(try (slurp \"" path "\") (catch Exception e (ex-message e)))")} 0)
                    (pr-str results)))
                (let [run (get-in (call :ask-model req) [:receipt :run])]
                  (join! host)
                  (let [[read wrote shell refused evaluated]
                        (read-string (get-in @(:state host) [:turns run :answer]))]
                    (is (re-find #"Check the contract\." read) "the Run reads the Memory while it may")
                    (testing "without the propose right the next write is refused, a read is not"
                      (is (re-find #"Memory team is read-only for this Run" wrote))
                      (is (re-find #"Check the contract\." shell)))
                    (testing "without the read right the next read is refused: shell and SCI"
                      (is (not (re-find #"Check the contract" refused)))
                      (is (re-find #"refused" refused))
                      (is (re-find #"Memory team is not readable by this Run" evaluated))))))))))))))
