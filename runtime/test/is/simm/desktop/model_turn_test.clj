(ns is.simm.desktop.model-turn-test
  (:require [clojure.java.shell :as shell]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [jsonista.core :as json]
            [datahike.api :as dh]
            [dvergr.model.provider :as p]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.transcript :as transcript]
            [is.simm.desktop.bootstrap :as bootstrap]
            [dvergr.discourse :as d]
            [dvergr.sandbox.ns.io :as sandbox-io]
            [dvergr.substrate.config :as config]
            [is.simm.desktop.automation :as automation]
            [dvergr.chat.agent :as harness]
            [is.simm.desktop.model-context :as context]
            [is.simm.desktop.rehearsal :as rehearsal]
            [dvergr.agent.checkpoint :as checkpoint]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gw]
            [dvergr.agent.workspace :as ws]
            [dvergr.agent.run :as native-run]
            [dvergr.room.capacity :as capacity]
            [dvergr.room.store :as store]
            [dvergr.room.operation :as operation]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.company :as c]
            [is.simm.schema.managed :as managed]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.room-journal :as digest]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.participant :as participant]
            [is.simm.desktop.steps :as steps]
            [dvergr.resource :as resource]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.programs :as programs]
            [org.replikativ.spindel.core :as sp]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.office-test :as office]
            [is.simm.rooms.journal :as journal]
            [is.simm.room-query :as room-query]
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
  p/BoundedDirectChat
  (dispatch-extent [_ messages opts]
    {:body messages :body-bytes (alength (.getBytes (pr-str messages) "UTF-8"))
     :max-output 4096 :opts opts})
  p/DirectChat
  (direct-chat [_ messages {:keys [model on-text]}]
    (p/before-dispatch!)
    (let [by-role (group-by :role messages)
          answer (@respond {:on-text on-text :users (mapv :content (by-role :user)) :route (subs model (count "scripted/")) :model model
                            :system (:content (first (by-role :system)))
                            :task (:content (first (by-role :user)))
                            :results (mapv :content (by-role :tool-result))
                            :step (count (by-role :assistant))})]
      (when (> (get-in answer [:usage :output-tokens] 0) 4096)
        (throw (ex-info "Script exceeded its declared output" {})))
      (merge {:usage {:input-tokens 0 :output-tokens 0} :usage-final? true}
             (if (string? answer)
               {:content answer :stop-reason :end-turn}
               (assoc answer :stop-reason (if (seq (:tool-calls answer)) :tool-use :end-turn)))))))

(defn- with-model*
  [respond-fn f]
  (providers/register! ::scripted (->ScriptedModel))
  (reset! respond respond-fn)
  (with-redefs [context/model-policy
                (fn [{:keys [route]}]
                  (let [id (str "scripted/" route)]
                    (registry/register-model! {:id id :provider ::scripted :name id :context-window 200000
                                               :max-output-tokens 4096 :capabilities #{:tools}
                                               :pricing {:input 0 :output (if (= route "expensive") 300 1)}})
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
  "What the owner may spend. Rehearsal and admissions charge nothing."
  c/allowance)

(defn- fixture
  "One room with one assignment. `open` calls back with the host and the
   owner's commands."
  [exercise]
  (c/with-rooms {}
    (fn [{actor :owner reopen :open}]
      (let [agent (uuid)
            open (fn [f]
                   (reopen
                    (fn [host]
                      (let [call (c/as host actor)]
                        (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                        :persona "reviewer" :policy "manual"})))
                        (f host call)))))]
        (exercise open {:command (uuid) :agent agent :route "rehearsal" :text "Check draft"})))))

(defn- join!
  ([host] (join! host 60000))
  ([host timeout]
   (when-let [worker (:worker @(:active (:models host)))]
     (is (not= :timeout (deref worker timeout :timeout))))))

(defn- native [host id]
  (let [control (:control host)]
    (store/-load-run (:store control) (:id control) (parse-uuid id))))

(defn- proposed
  "What a Run proposed, as its owner reads it."
  [host run] (c/proposal host (:owner host) (first (get-in @(:state host) [:turns run :reviews]))))

(defn- texts "The proposed text by path." [proposal] (into {} (map (juxt :path :after)) (:changes proposal)))

(defn- decide! [host proposal decision] (c/decide! host (:owner host) proposal decision))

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
          (is (empty? (ws/workspaces (:control host))))
          (is (some #{"read_file"} (get-in preview [:context :tools])))
          (is (not-any? preview [:messages :text :prompt :evidence]))
          (is (= :denied (:error (call :model-context (assoc args :agent (uuid))))))
          (is (= :stale (:error (call :ask-model (assoc pinned :text "Changed")))))
          (is (= before @(:state host)))
          (is (= budget (:microdollars (turn/view host (:owner host)))))
          (let [id (get-in (call :ask-model pinned) [:receipt :run])]
            (join! host)
            (is (= (:context preview) (:context (turn/receipt host id))))
            (is (= (get-in preview [:context :prompt-id]) (str (get-in (turn/receipt host id) [:harness :prompt-id]))))
            (is (= budget (:microdollars (turn/view host (:owner host))))))))))))

(deftest governed-replay
  (fixture
   (fn [open request]
     (let [ack (atom nil) harness (atom nil)]
       (open
        (fn [host call]
          (is (= :denied (:error (call :ask-model (assoc request :route "luna")))))
          (is (= :denied (:error (call :ask-model (assoc request :agent (uuid))))))
          (is (= budget (:microdollars (turn/view host (:owner host)))))
          (reset! ack (call :ask-model request))
          (is (:receipt @ack))
          (is (= @ack (call :ask-model request)))
          (is (= :conflict (:error (call :ask-model (assoc request :text "Changed")))))
          (join! host)
          (let [id (get-in @ack [:receipt :run])
                result (:run (call :model-run {:run id}))]
            (let [row (first (:rows (call :run-history {:room c/room})))]
              (is (= [id (:trigger result) (:message result)] ((juxt :run :trigger :response) row)))
              (is (not-any? row [:harness :text :context :preview])))
            (is (= [:completed true 0 true] ((juxt :status :settled? :charged :published?) result)))
            (let [db @(:conn host)
                  rows (fn [query] (dh/q query db room-query/rules))]
              (is (= #{[(parse-uuid (:trigger result))] [(parse-uuid (:message result))]}
                     (set (rows '[:find ?id :in $ % :where (post ?m) [?m :message/id ?id]]))))
              (is (= #{[(parse-uuid id) (parse-uuid (:trigger result))]}
                     (set (rows '[:find ?id ?request :in $ %
                                  :where (run-post ?r ?answer) (reply ?answer ?parent)
                                         [?parent :message/id ?request] [?r :run/id ?id]]))))
              (is (= #{[:_runs]}
                     (set (rows '[:find ?to :in $ % :where (run-trigger ?r ?m) [?m :message/to ?to]]))))
              (is (seq (dh/q '[:find ?role ?text :in $ % ?id
                               :where [?r :run/id ?id] (run-trace ?r ?m)
                                      [?m :message/role ?role] [?m :message/content ?text]]
                             db room-query/rules (parse-uuid id))))
              (is (= #{[(:text request) (:text (last (:chat (call :workspace {})))) :completed]}
                     (set (rows '[:find ?question ?answer ?status :in $ %
                                  :where (reply ?a ?q) (run-post ?r ?a)
                                         [?q :message/content ?question]
                                         [?a :message/content ?answer]
                                         [?r :run/status ?status]]))))
              (is (empty? (rows '[:find ?m :in $ % :where (run-trace ?r ?m) (post ?m)]))))
            (is (= :completed (:run/status (native host id))))
            (is (= {:root id :limited? false :children []}
                   (:family (call :model-run {:run id :family true}))))
            (let [root (parse-uuid id)
                  child (random-uuid) nested (random-uuid) other (random-uuid)
                  row {:run/room (:id (:control host)) :run/status :completed :run/actor :ada}]
              (with-redefs [native-run/runs
                            (fn [_ opts]
                              (is (= root (:root-run-id opts)))
                              [(assoc row :run/id nested :run/parent child)
                               (assoc row :run/id other :run/parent root :run/room :other)
                               (assoc row :run/id child :run/parent root :run/error "private")
                               (assoc row :run/id root)])]
                (let [family (:family (call :model-run {:run id :family true}))]
                  (is (= [(str child)] (mapv :run (:children family))))
                  (is (= (str nested) (get-in family [:children 0 :children 0 :run])))
                  (is (not (str/includes? (pr-str family) "private"))))))
            (is (every? uuid? ((juxt :inputs-id :prompt-id) (:harness result))))
            (is (= 1 (get-in result [:harness :model-steps])))
            (reset! harness (:harness result))
            (is (= (allowance/draw-policy (:control host)) (resource/run-dispatch-policy (:control host) (parse-uuid id))))
            (is (= [:completed (parse-uuid id)]
                   ((juxt :status :run) (operation/status (:control host) (parse-uuid id)))))
            (is (= [id id] (mapv #(get-in % [:model-run :run]) (:chat (call :workspace {})))))
            (is (= ["Owner" "Ada"] (mapv :author (:chat (call :workspace {})))))
            (is (= (:trigger result) (:reply (last (:chat (call :workspace {})))))))))
       (open
        (fn [host call]
          (is (= budget (:microdollars (turn/view host (:owner host)))))
          (is (= @harness (:harness (turn/receipt host (get-in @ack [:receipt :run])))))
          (is (= @ack (call :ask-model request)))
          (is (= 2 (count (:chat (call :workspace {})))))
          (is (= budget (:microdollars (turn/view host (:owner host)))))))))))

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
              (is (= [:cancelled true 4096] ((juxt :status :settled? :charged) (turn/receipt host id))))
              (is (= :cancelled (:run/status (native host id))))
              (is (= 1 (count (:chat (call :workspace {})))))
              (is (= 4096 (get-in (turn/receipt host id) [:accounting :forfeited])))
              (is (:usage-incomplete? (turn/receipt host id)))
              (is (= (- budget 4096) (:microdollars (turn/view host (:owner host)))))))))))))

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
          (is (= budget (:microdollars (turn/view host (:owner host)))))
          (is (:receipt (call :ask-model request)))
          (is (= 2 (count (:chat (call :workspace {})))))))))))

(deftest completed-execution-without-a-journaled-answer-is-never-redispatched
  (fixture
   (fn [open request]
     (let [ack (atom nil)
           calls (atom 0)
           original journal/record!]
       (with-model (fn [_]
                     (swap! calls inc)
                     {:content "not published" :usage {:input-tokens 0 :output-tokens 300}})
         (do
           (open
            (fn [host call]
              ;; Lose the result before the application commit, after native settlement.
              (with-redefs [journal/record! (fn [desk project row]
                                              (if (= :model-result (:op row))
                                                (throw (ex-info "crash before result" {}))
                                                (original desk project row)))]
                (reset! ack (call :ask-model request))
                (when-let [worker (:worker @(:active (:models host)))]
                  (try @worker (catch java.util.concurrent.ExecutionException _ nil)))
                (is (:blocked? (turn/view host (:owner host))))
                (is (= :busy (:error (call :ask-model (assoc request :command (uuid)))))))))
           (open
            (fn [host call]
              (let [receipt (turn/receipt host (get-in @ack [:receipt :run]))]
                (is (= [:interrupted :completed true 300]
                       ((juxt :status :execution-status :settled? :charged) receipt)))
                (is (= @ack (call :ask-model request)))
                (is (= 1 @calls))
                (is (= (- budget 300) (:microdollars (turn/view host (:owner host)))))
                (is (= 1 (count (:chat (call :workspace {}))))))))))))))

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
                        (if (< step 12)
                          (tool-call "write_file" {:path (str "/step-" step ".md") :content "x"} 300)
                          {:content "thirteen calls" :usage {:input-tokens 0 :output-tokens 300}}))
           (let [ack (call :ask-model request)
                  id (get-in ack [:receipt :run])]
              (join! host 60000)
              (is (= (vec (repeat 12 "write_file")) (:recent-tools (turn/receipt host id))))
              (is (= 13 (get-in (turn/receipt host id) [:harness :model-steps])))
              (is (= 13 @calls) "no separate twelve-step limit in the desktop")
              (is (= [:completed true 3900] ((juxt :status :settled? :charged) (turn/receipt host id))))
              (is (= (- budget 3900) (:microdollars (turn/view host (:owner host)))) "the unused split returned to the room")
              (is (= ack (call :ask-model request)))
              (is (= 13 @calls))))))))))

(deftest an-empty-room-refuses-before-starting-a-run
  (fixture
   (fn [open request]
     (do
       (open
        (fn [host call]
          (c/allow! host 4096)
          (with-model (constantly {:content "spent" :usage {:input-tokens 0 :output-tokens 4096}})
            (do (is (:receipt (call :ask-model request)))
                 (join! host)))
          (is (zero? (:microdollars (turn/view host (:owner host)))))
          (is (= :no-credit (:error (call :ask-model (assoc request :command (uuid))))))))))))

(deftest insufficient-reservation-never-reaches-the-model
  (fixture
   (fn [open req]
     (do
       (let [calls (atom 0)]
         (open
          (fn [host call]
            (c/allow! host 4095)
            (with-model (fn [_] (swap! calls inc) "unexpected")
              (let [ack (call :ask-model req)
                    id (get-in ack [:receipt :run])]
                (join! host)
                (is (= 0 @calls))
                (is (= 1 (get-in (turn/receipt host id) [:accounting :refused])))
                (is (= 0 (:charged (turn/receipt host id))))
                (is (:settled? (turn/receipt host id)))
                (is (= ack (call :ask-model req)))
                (is (= 4095 (:microdollars (turn/view host (:owner host)))))))))
         (open
          (fn [host _]
            (let [payments (resource/top-ups (:control host))]
              (is (= 1 (count payments)))
              (is (zero? (allowance/balance (:control host))) "the room keeps none of it")
              (is (= 4095 (:microdollars (turn/view host (:owner host)))))))))))))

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
              (is (= budget (:microdollars (turn/view host (:owner host)))))
              (is (= :denied (:error (call :ask-model (assoc ask :message (:id (first chat)))))))
              (reset! first-run (get-in (call :ask-model ask) [:receipt :run]))
              (is (string? @first-run))
              (join! host)
              (is (= :conflict (:error (call :ask-model (assoc ask :command (uuid))))))
              (is (= 4 (count (:chat (call :workspace {})))))
              (is (str/ends-with? (first @seen) "Can you review this draft?")))))
         (open
          (fn [host call]
            (is (= :denied (:error (call :ask-model (assoc req :continue-from (uuid))))))
            (let [next (get-in (call :ask-model (assoc req :continue-from @first-run)) [:receipt :run])]
              (join! host)
              (is (re-find #"(?s)Can you review this draft\?.*Review complete.*Check draft$" (last @seen)))
              (is (= [true true 0] ((juxt :silent? :settled? :charged) (turn/receipt host next))))
              (is (= 5 (count (:chat (call :workspace {})))))
              (is (= budget (:microdollars (turn/view host (:owner host)))))
              (is (= :denied (:error (call :ask-model (assoc req :command (uuid) :continue-from next))))))))))))))

(deftest continuation-bounds-and-revocation
  (let [req {:endpoint :assistant :route "rehearsal" :agent "agent" :actor "user" :continue-from "9" :model "local-rehearsal" :text "Next"}
        published {:actor "user" :agent "agent" :status :completed :published? true
                   :text "Question" :answer "Answer" :response "reply"}
        ids (mapv str (range 1 10))
        turns (into {} (map-indexed (fn [i id] [id (assoc published :history (subvec ids 0 i))]) ids))
        proof {:revision "pin"}
        file {:proof proof :text "private file"}
        host {:state (atom {:turns (update turns "1" assoc :source proof :citation "file")})
              :read-source (constantly file)}
        row (context/prepare host req)]
    (let [changed (assoc host :discover (constantly {:mounts "changed" :memories []}))]
      (is (thrown? Exception (context/prepare changed req)))
      (is (thrown? Exception (context/prepare changed (assoc (dissoc req :continue-from) :handoff "9"))))
      (let [fresh (context/prepare changed (assoc req :direct "session"))]
        (is (empty? (:history fresh)))
        (is (= ["system" "user"] (map :role (context/messages changed fresh))))))
    (is (= (subvec ids 1) (:history row)))
    (is (:trimmed? row))
    (is (= "reply" (:parent row)))
    (is (= 1 (get-in row [:context :prior-sources])))
    (is (= (concat (mapcat identity (repeat 8 ["Question" "Answer"])) ["Next"])
           (map :content (rest (context/messages host row)))))
    (doseq [change [{:agent "other"} {:actor "peer"} {:status :cancelled} {:published? false}]]
      (is (thrown? Exception (context/prepare (update host :state #(atom (update-in @% [:turns "9"] merge change))) req))))
    (is (thrown? Exception (context/messages (assoc host :read-source (constantly nil)) row)))
    (testing "someone who just goes on asking is not stopped by a file that was hidden since"
      (let [fresh (context/prepare (assoc host :read-source (constantly nil)) (assoc req :direct "session"))]
        (is (= [[] {} 0] [(:history fresh) (:evidence fresh) (get-in fresh [:context :prior-sources])]))))
    (is (thrown? Exception (context/messages host (assoc row :text "Changed"))))
    (is (thrown? Exception (context/prepare host (assoc req :text (apply str (repeat 40001 "x"))))))
    ;; Even with a recorded manifest and no original exchange left in the window.
    (swap! (:state host) assoc-in [:turns "10"] (merge row published))
    (is (thrown? Exception (context/prepare (assoc host :read-source (constantly nil))
                                            (assoc req :continue-from "10"))))))

(deftest dvergr-context-accounts-for-the-actual-tool-set
  (turn/install!)
  (let [req {:endpoint :assistant :route "rehearsal" :agent "a" :actor "u" :model "small" :text "New task"}
        prior (assoc req :status :completed :published? true :text (apply str (repeat 3000 "Q")) :answer "A")
        host {:state (atom {:turns {"1" prior}})}
        plan (context/prepare host req)
        budget (:context plan)
        exact (+ (:estimated-input budget) (- (harness/turn-window rehearsal/model) (:capacity budget)))]
    (is (= 0 (:output-reserve budget)))
    (is (some #{"read_file"} (:tools budget)))
    (is (not (some #{"propose_sci"} (:tools budget))))
    (is (some #{"propose_sci"} (get-in (context/prepare host (assoc req :proposals true)) [:context :tools])))
    (with-redefs [harness/turn-window (constantly exact)]
      (let [narrow (context/prepare host (assoc req :continue-from "1"))]
        (is (:trimmed? narrow))
        (is (= [] (:history narrow)))
        (is (= ["system" "user"] (map :role (context/messages host narrow)))))
      (is (thrown? Exception (context/prepare host (assoc req :proposals true)))))
    (with-redefs [harness/turn-window (constantly (dec exact))]
      (is (thrown? Exception (context/prepare host req))))))

(deftest switch-after-tool-continuation
  (binding [turn/*extra-models* ["next" "unregistered"]]
    (fixture
     (fn [open {:keys [agent] :as req}]
       (let [first-session (uuid)
             config {:command first-session :agent agent :basis 1 :policy "contextual" :route "rehearsal"}
             queued (atom nil)
             seen (atom [])]
         (open
          (fn [host call]
            (is (= :unavailable (:error (call :set-agent (assoc config :route "unregistered")))))
            (is (:receipt (call :set-agent config)))
            (let [entered (promise) resume (promise)]
              (with-model (fn [{:keys [route step]}]
                            (swap! seen conj route)
                            (if (zero? step)
                              (do (deliver entered true) (deref resume 10000 nil)
                                  (tool-call "clojure_eval" {:code "(+ 3 4)"} 1))
                              "seven"))
                (let [id (get-in (call :ask-model (assoc req :direct first-session)) [:receipt :run])
                      change (assoc config :route "next" :command (uuid)
                                    :basis (:agent-version @(:state host)))]
                  (reset! queued change)
                  (try
                    (is (= true (deref entered 8000 nil)))
                    (is (= :busy (:error (call :set-agent (assoc change :instructions "mixed")))))
                    (is (= id (get-in (call :set-agent change) [:receipt :after-run])))
                    (is (= "next" (get-in (turn/view host (:owner host)) [:pending :route])))
                    (is (= "scripted/rehearsal" (get-in (turn/view host (:owner host)) [:active :model-spec :model])))
                    (finally (deliver resume true) (join! host)))
                  (is (= ["rehearsal" "rehearsal"] @seen))
                  (is (= :completed (:status (turn/receipt host id))))
                  (is (nil? (:pending (turn/view host (:owner host))))))))))
         (open
          (fn [host call]
            (is (:receipt (call :set-agent @queued)))
            (is (= "next" (get-in @(:state host) [:roster agent :route])))
            (with-model (constantly "new")
              (let [id (get-in (call :ask-model (assoc (dissoc req :route) :command (uuid))) [:receipt :run])]
                (join! host)
                (is (= "scripted/next" (get-in (turn/receipt host id) [:model-spec :model]))))))))))))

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
                  (is (= budget (:microdollars (turn/view host (:owner host)))))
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
                (let [[[_ first-task] [_ next-task] [_ switched]] @seen]
                  (is (= ["rehearsal" "rehearsal" "another-provider-model"] (map first @seen)))
                  (is (= "@ada first" first-task))
                  (is (every? #(str/includes? next-task %) ["\"@ada first\"" "\"answer\"" "\"ambient\""]))
                  (is (not (str/includes? next-task "Earlier in this conversation")) "the conversation has it already")
                  (is (str/ends-with? next-task "\n@ada next"))
                  (testing "another model starts a fresh exchange, but reads the same room"
                    (is (str/includes? switched "\"@ada next\""))
                    (is (str/ends-with? switched "\n@ada first"))))
                (is (= budget (:microdollars (turn/view host (:owner host)))))))))))))))

(deftest assignment-interpreters
  (fixture
   (fn [open {:keys [agent]}]
     (open
      (fn [host call]
        (let [other (uuid)
              evaluate (fn [id code]
                         (let [cmd {:room c/room :text code :command (uuid) :agent id}]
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
          (is (= :denied (:error (call :repl {:room c/room :agent (uuid) :command (uuid) :text "0"}))))
          (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis (:agent-version (call :workspace {})) :policy "pause"})))
          (is (= :denied (:error (call :repl {:room c/room :agent agent :command (uuid) :text "0"}))))
          (is (:receipt (call :set-agent {:command (uuid) :agent agent :basis 3 :policy "manual"})))
          (is (= :failed (:status (evaluate agent "@counter"))))))))))

(deftest funded-assignment
  (fixture
   (fn [open {:keys [agent] :as req}]
     (let [seen (atom nil)]
       (binding [turn/*live?* true]
         (open
          (fn [host call]
            (c/allow! host 5000)
            (let [session (uuid)]
              (with-model (fn [{:keys [system]}]
                            (reset! seen [(some? (resource/current-payer)) system])
                            {:content "3 miles" :usage {:input-tokens 0 :output-tokens 1500}})
                (is (:receipt (call :set-agent {:command session :basis 1 :agent agent :policy "contextual"
                                                :instructions "Always give units." :route "luna"})))
                (is (:receipt (call :ask-model (assoc req :direct session :route "luna"))))
                (join! host))
              (is (true? (first @seen)))
              (is (re-find #"Always give units" (or (second @seen) "")))
              (is (= :completed (-> host (turn/view (:owner host)) :runs first :status)))
              (is (= 1500 (-> host (turn/view (:owner host)) :runs first :charged)))
              (is (= 3500 (:microdollars (turn/view host (:owner host))))))))
         (open (fn [host _] (is (= 3500 (:microdollars (turn/view host (:owner host))))))))
       (open (fn [host _] (is (= 3500 (:microdollars (turn/view host (:owner host)))))))))))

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
                            {:room c/room :command run :text code :agent agent :decision "approved"}))]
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
                          (is (= (str "Memories attached to this room:\n- memory " c/memory " (project, default, read, propose): 2 files, 2 pages, 0 Clojure sources")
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
              (testing "the next Run continues the workspace and is told what is not adopted"
                (is (re-find #"continues from your last completed Run" (first @seen)))
                (is (re-find (re-pattern (str "Not yet adopted into the room: /memories/" c/memory " \\(1 changed: Procedures/Intake.md\\)"))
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

(deftest office-proposal-survives-restart
  (fixture
   (fn [open request]
     (let [decision (atom nil)
           base (atom nil)
           call-for (fn [host] (c/as host (:owner host)))
           path "Budget.xlsx"
           documents (office/documents)
           edit (str "(do (require '[simmis.memory :as mem] '[datahike.api :as d]
                              '[simmis.office :as office] '[babashka.fs :as fs])
                     (let [db (:db (mem/open \"" c/memory "\"))
                           previous (d/q '[:find ?v . :where [?c :code.form/name \"Budget!B1\"] [?c :code.form/text ?v]] db)
                           path \"/memories/" c/memory "/Budget.xlsx\"
                           bytes (fs/read-all-bytes path)
                           wb (office/workbook bytes)
                           study (office/analyze wb {:ranges [\"Budget!B5\"] :inputs {\"Budget!B1\" 0.21}})]
                       (assert (= 21.0 (get-in study [:cells 1 :value :v])))
                       (fs/write-bytes path (office/edit bytes [{:sheet \"Budget\" :cell \"B1\" :number 0.21}]))
                       (doseq [name [\"Brief.docx\" \"Slides.pptx\" \"Brief.odt\" \"Slides.odp\" \"Data.ods\"]]
                         (let [p (str \"/memories/" c/memory "/\" name)
                               raw (fs/read-all-bytes p)
                               edited (office/correct raw (first (office/runs raw)) \"New plan\")]
                           (assert (= \"New plan\" (get-in (office/inspect p edited) [:entries 0 :text])))
                           (fs/write-bytes p edited)))
                       (str \"Prior value \" previous)))")]
       (open
        (fn [host _]
          (let [call (call-for host)
                conn ((:file-conn host) c/memory)
                result (atom nil)]
            (doseq [[file raw] (cons [path (office/workbook)] documents)]
              (files/save! conn (:owner host) (office/upload conn file raw)))
            (reset! base (files/head conn))
            (with-model
              (fn [{:keys [step results]}]
                (if (zero? step) (tool-call "clojure_eval" {:code edit} 7)
                    (do (reset! result (last results)) "Review Budget!B1")))
              (let [run (get-in (call :ask-model request) [:receipt :run])]
                (join! host 60000)
                (is (= :completed (:status (turn/receipt host run))) (pr-str (select-keys (get-in @(:state host) [:turns run]) [:run :reason :status :review-unavailable])))
                (is (str/includes? (str @result) "Prior value 0.19") (subs (str @result) 0 (min 320 (count (str @result)))))
                (let [review (proposed host run)
                      report (some #(when (= path (:path %)) (:office %)) (:changes review))]
                  (is (= (conj (set (map first documents)) path) (set (map :path (:changes review)))) (pr-str (select-keys review [:error])))
                  (is (not-any? (fn [change] (string? (:after change))) (:changes review)) "bytes are not text")
                  (is (= ["Budget!B1" "0.19" "0.21"] ((juxt :name :before :after) (first (:changes report)))))
                  (is (= ["Budget!B5"] (mapv :name (:affected report))))
                  (is (= @base (files/head conn)))
                  (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (office/dependencies @conn)))
                  (reset! decision review)))))))
       (open
        (fn [host _]
          (let [call (call-for host)
                conn ((:file-conn host) c/memory)
                snapshot @conn
                {:keys [id memory] :as report} (c/proposal host (:owner host) (:id @decision))]
            (is (= "0.21" (some #(when (= path (:path %)) (get-in % [:office :changes 0 :after])) (:changes report))))
            (let [fetch #(call :read-proposal {:memory memory :proposal id :path %1 :side %2})]
              (doseq [[side text] [["before" "Old plan"] ["after" "New plan"]]]
                (let [doc (:document (fetch "Brief.docx" side))
                      raw (.decode (java.util.Base64/getDecoder) ^String (:base64 doc))]
                  (is (= text (-> (is.simm.desktop.office/preview "Brief.docx" raw) :rows first :text)))))
              (is (= :missing (:error (fetch "Unrelated.docx" "after")))))
            (is (:receipt (decide! host @decision "accepted")))
            (let [head (files/head conn)]
              (is (not= @base head))
              (doseq [[file] documents]
                (is (= "New plan" (get-in (files/document conn {:path file}) [:office :rows 0 :text])) file))
              (is (= #{["Budget!B1" "0.21" "Budget!B5"]} (office/dependencies @conn)))
              (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (office/dependencies snapshot)))
              (is (= id (files/publishing-review conn head)))
              (is (:receipt (decide! host @decision "accepted")))
              (is (= head (files/head conn)))))))))))

(deftest a-proposal-holds-a-whole-set-of-files
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              code "(doseq [i (range 60)] (spit (str \"Case/\" i \".md\") (str \"# Record \" i)))"]
          (with-model
            (fn [{:keys [step]}] (if (zero? step) (tool-call "clojure_eval" {:code code} 7) "Ready"))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (join! host 60000)
              (is (nil? (get-in @(:state host) [:turns run :review-unavailable])))
              (is (= 60 (count (:changes (proposed host run)))))))))))))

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

(deftest a-proposal-survives-restart
  (doseq [decision ["accepted" "rejected"]]
    (fixture
     (fn [open request]
       (let [saved (atom nil)
             text "# A proposal\nKeep this private until adoption."
             path "Notes/Proposal.md"]
         (open
          (fn [host _]
            (let [call (c/as host (:owner host))]
              (with-model
                (fn [{:keys [step]}]
                  (if (zero? step)
                    (tool-call "write_file" {:path path :content text} 17)
                    "Ready"))
                (let [run (get-in (call :ask-model request) [:receipt :run])]
                  (join! host 60000)
                  (let [row (get-in @(:state host) [:turns run])
                        review (proposed host run)]
                    (is (= :completed (:status row)))
                    (is (= 17 (:charged (turn/receipt host run))))
                    (is (= (- budget 17) (:microdollars (turn/view host (:owner host)))))
                    (is (= {path text} (texts review)) (pr-str [review (:review-unavailable row)]))
                    (is (= [:open :ready "ada" (:owner host) [run]]
                           ((juxt :status (comp :state :merge) :agent :author :runs) review)))
                    (is (= {:state :base} (:main (first (:changes review)))))
                    (is (= ["Check draft" (:trigger row)] ((juxt :title :thread) review)))
                    (let [entry (first (c/proposals host (:owner host)))]
                      (is (= [[run] [path] :open] ((juxt :runs :paths :status) entry)))
                      (is (not (contains? entry :changes))))
                    (is (= "empty" (files/head ((:file-conn host) c/memory))))
                    (reset! saved {:run run :review review})))))))
         (open
          (fn [host _]
            (let [{:keys [review]} @saved
                  conn ((:file-conn host) c/memory)]
              (is (= {path text} (texts (c/proposal host (:owner host) (:id review)))))
              (is (= :stale (:error (decide! host (assoc review :tip (apply str (repeat 40 "0"))) decision))))
              (let [reply (decide! host review decision)] (is (:receipt reply) (pr-str reply)))
              (let [head (files/head conn)]
                ;; As after a lost acknowledgement.
                (is (:receipt (decide! host review decision)))
                (is (= (- budget 17) (:microdollars (turn/view host (:owner host)))))
                (is (= head (files/head conn)))
                (is (= (when (= decision "accepted") text) (files/source conn path head))))
              (is (= :decided (:error (decide! host review ({"accepted" "rejected" "rejected" "accepted"} decision))))))))
         (open
          (fn [host _]
            (let [call (c/as host (:owner host))
                  {:keys [run review]} @saved
                  view (proposed host run)
                  receipt (:run (call :model-run {:run run}))
                  refs (:changes receipt)
                  change (first refs)
                  graph (call :file-history {:room c/room :memory c/memory :generation 1})
                  commits (:history graph)]
              (is (= [(:id review) (keyword decision) {path text}] ((juxt :id :status texts) view)))
              (is (= 17 (:charged receipt)))
              (is (= (- budget 17) (:microdollars (turn/view host (:owner host)))))
              (is (= 1 (count refs)))
              (is (= [(:id review) [run] (keyword decision) [path]] ((juxt :id :runs :status :paths) change)))
              (is (not-any? change [:changes :text :main]))
              (is (= refs (get-in (call :run-history {:room c/room}) [:rows 0 :changes])))
              (let [linked (filter #(= run (get-in % [:model-run :run])) (:rows (call :message-history {:room c/room})))]
                (is (= #{(:trigger receipt) (:message receipt)} (set (map :id linked))))
                (is (every? #(= refs (:changes %)) linked)))
              (if (= decision "accepted")
                (do (is (empty? (:forks graph)))
                    (is (= (:revision view) (:revision (first commits))))
                    (is (= refs (:changes (first commits)))))
                (do (is (= (map :id refs) (map :id (:forks graph))))
                    (is (nil? (:revision view)))
                    (is (empty? commits))))))))))))

(deftest a-proposal-meets-later-changes-of-its-memory
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              path "Example.md"
              save #(files/save! conn (:owner host) {:command (uuid) :memory c/memory :generation 1
                                                     :basis (files/head conn) :path path :text %})]
          (save "Original")
          (with-model
            (fn [{:keys [step]}]
              (if (zero? step)
                (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") path) :content "Proposed"} 0)
                "Ready"))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (join! host 60000)
              (let [review (proposed host run)]
                (is (= [["Original" "Proposed" path]] (mapv (juxt :before :after :path) (:changes review))))
                (save "Concurrent")
                (let [now (proposed host run)]
                  (is (= [:conflict [path]] ((juxt :state :paths) (:merge now))))
                  (is (= {:state :changed :text "Concurrent"} (:main (first (:changes now))))))
                (is (= :conflict (:error (decide! host review "accepted"))))
                (is (= "Concurrent" (files/source conn path (files/head conn))))
                ;; Whoever may decide about the Memory can still do so once the
                ;; agent may no longer work.
                (is (:receipt (call :set-agent {:agent (:agent request) :basis 1 :command (uuid) :policy "pause"})))
                (is (= [run] (:runs (proposed host run))))
                (is (:receipt (decide! host review "rejected")))
                (is (= "Concurrent" (files/source conn path (files/head conn)))))))))))))

(deftest tool-progress-is-scoped-to-the-offered-tools-and-run
  (let [id (random-uuid)
        turn {:run (str id) :endpoint :ada :context {:tools ["read_file"]}}
        fact {:activity/kind :tool :activity/run-id id :activity/tool-name "read_file"
              :activity/outcome "private result"}
        msg {:from :ada :metadata {:run-id id :reasoning "private thoughts"
                                   :activities [fact (assoc fact :activity/tool-name "not_offered")
                                                (assoc fact :activity/run-id (random-uuid))]}}]
    (is (= [{:tool "read_file"}] (#'turn/tool-events turn [msg (assoc msg :from :peer)
                                                 (assoc-in msg [:metadata :run-id] (random-uuid))])))))

(deftest inherited-model-draws-from-one-room-wallet
  (fixture
   (fn [open request]
     (let [other (uuid)
           enable {:command (uuid) :basis 0 :route "rehearsal"}
           ask (dissoc request :route)]
       (open
        (fn [host call]
          (let [assign #(call :set-agent {:command (uuid) :basis (:agent-version @(:state host))
                                         :agent (:agent request) :policy "contextual" :route %})
                ada #(first (filter (comp #{"@ada"} :handle) (:agents (call :workspace {}))))]
            (is (:receipt (assign "inherit")))
            (is (= :denied (:error (call :ask-model ask))))
            (is (:receipt (call :add-agent {:command other :basis (:agent-version @(:state host))
                                            :handle "bob" :name "Bob" :persona "reviewer" :policy "contextual"})))
            (is (:receipt (call :set-room-model enable)))
            (is (= :stale (:error (call :set-room-model (assoc enable :command (uuid))))))
            (let [session (:session (ada))]
              (is (= "rehearsal" (:route (ada))))
              (is (parse-uuid session))
              (is (= budget (:microdollars (turn/view host (:owner host)))))
              (with-model (constantly {:content "ok" :usage {:input-tokens 0 :output-tokens 11}})
                (doseq [cmd [ask (assoc ask :command (uuid) :agent other)]]
                  (let [ack (call :ask-model cmd)]
                    (is (:receipt ack))
                    (join! host)
                    (is (= ack (call :ask-model cmd)))
                    (let [{:keys [accounting charged budget-at-start]} (turn/receipt host (get-in ack [:receipt :run]))]
                      (is (> budget-at-start 1000000))
                      (is (zero? (:granted accounting)))
                      (is (= 11 charged (- (:drawn accounting) (:returned accounting))))))))
              (is (= (- budget 22) (:microdollars (turn/view host (:owner host)))))
              (is (:receipt (assign "off")))
              (is (nil? (:route (ada))))
              (is (= :denied (:error (call :ask-model (assoc ask :command (uuid))))))
              (is (:receipt (assign "inherit")))
              (is (not= session (:session (ada))))
              (is (= :denied (:error (call :ask-model (assoc request :command (uuid) :direct session)))))))))
       (open (fn [host call]
               (is (:receipt (call :set-room-model enable)))
               (is (= "rehearsal" (:route (turn/view host (:owner host)))))
               (is (= (- budget 22) (:microdollars (turn/view host (:owner host)))))))))))

(deftest room-funds-can-cover-a-call-over-one-dollar
  (binding [turn/*extra-models* ["expensive"]]
    (fixture
     (fn [open request]
       (open
        (fn [host call]
          (with-model (constantly {:content "done" :usage {:input-tokens 0 :output-tokens 4000}})
            (let [ack (call :ask-model (assoc request :route "expensive"))]
              (is (:receipt ack))
              (join! host)
              (let [result (turn/receipt host (get-in ack [:receipt :run]))]
                (is (= :completed (:status result)))
                (is (= 1200000 (:charged result)))
                (is (= (- budget 1200000) (:microdollars (turn/view host (:owner host))))))))))))))

(deftest a-long-run-holds-more-as-it-goes
  (binding [turn/*extra-models* ["expensive"]]
    (fixture
     (fn [open request]
       (open
        (fn [host call]
          (let [calls (atom 0)
                price 300 tokens 4000 steps 6 cost (* price tokens steps)
                step (fn [_] (if (< (swap! calls inc) steps)
                               (tool-call "read_file" {:path (str "/missing-" @calls ".md")} tokens)
                               {:content "done" :usage {:input-tokens 0 :output-tokens tokens}}))]
            (with-model step
              (let [id (get-in (call :ask-model (assoc request :route "expensive")) [:receipt :run])]
                (join! host 60000)
                (is (> cost allowance/reserve) "more than one hold")
                (is (= [:completed cost] ((juxt :status :charged) (turn/receipt host id))))
                (is (= (- budget cost) (:microdollars (turn/view host (:owner host)))))
                (is (zero? (allowance/balance (:control host)))))
              (testing "and stops before a call it cannot pay for"
                (reset! calls 0)
                (let [id (get-in (call :ask-model (assoc request :route "expensive" :command (uuid))) [:receipt :run])]
                  (join! host 60000)
                  (let [{:keys [accounting charged]} (turn/receipt host id)]
                    (is (pos? (:refused accounting)))
                    (is (< charged (- budget cost)))
                    (is (= (- budget cost charged) (:microdollars (turn/view host (:owner host))))))))))))))))

(deftest refresh-after-review-does-not-drop-newer-work
  (doseq [decision ["accepted" "rejected"]]
    (fixture
     (fn [open request]
       (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                conn ((:file-conn host) c/memory)
                agent (:agent request)
                ask (fn []
                      (let [id (get-in (call :ask-model (assoc request :command (uuid))) [:receipt :run])]
                        (join! host 60000) id))
                run (with-model (fn [{:keys [step]}]
                                  (if (zero? step)
                                    (tool-call "write_file" {:path (str "/memories/" c/memory "/Story.md") :content "draft"} 0)
                                    "Ready"))
                      (ask))
                review (proposed host run)
                reset-cmd (fn [] (let [{:keys [position workspaces]} (turn/view host (:owner host))]
                                   {:command (uuid) :agent agent :workspace (workspaces agent) :basis position}))
                old (reset-cmd)]
            (is (:id review))
            (files/save! conn (:owner host) {:command (uuid) :memory c/memory :generation 1
                                           :basis (files/head conn) :path "Other.md" :text "human"})
            (is (:receipt (decide! host review decision)))
            (is (:receipt (decide! host review decision)))
            (is (= "human" (files/source conn "Other.md" (files/head conn))))
            (is (= (when (= decision "accepted") "draft") (files/source conn "Story.md" (files/head conn))))
            (with-model (constantly "ok")
              (let [next-run (ask)]
                (is (nil? (:reviews (turn/receipt host next-run))))
                (is (= :stale (:error (call :refresh-workspace old)))))
              (let [cmd (reset-cmd)]
                (is (:receipt (call :refresh-workspace cmd)))
                (is (empty? (:workspaces (turn/view host (:owner host)))))
                (ask)
                (is (:receipt (call :refresh-workspace cmd)))
                (is (not= (:workspace cmd) (:workspace (reset-cmd))))
                (is (= (keyword decision) (:status (proposed host run)))))))))))))

(deftest supervise-at-the-next-model-step
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [ready (promise) release (promise) seen (atom nil)]
          (with-model
            (fn [{:keys [on-text users step]}]
              (if (zero? step)
                (do (on-text "early ") (on-text "draft") (deliver ready true)
                    (deref release 15000 nil)
                    (tool-call "glob" {:pattern "*.md"} 3))
                (do (reset! seen users) "done")))
            (let [run (get-in (call :ask-model request) [:receipt :run])
                  cmd {:command (uuid) :run run :text "Use metric units"}]
              (try
                (is (= true (deref ready 10000 nil)))
                (is (= "early draft" (:preview (turn/receipt host run))))
                (#'turn/waiting! host (uuid) true)
                (is (nil? (:waiting-for-helpers? (turn/receipt host run))))
                (#'turn/waiting! host run true)
                (is (true? (get-in (call :model-run {:run run}) [:run :waiting-for-helpers?])))
                (#'turn/waiting! host run false)
                (let [signal (:guidance-ready? @(:active (:models host)))]
                  (is (:receipt (call :steer-model cmd)))
                  (is (true? (first (reset-vals! signal false))))
                  (is (:receipt (call :steer-model cmd)))
                  (is (false? @signal) "a duplicate command does not wake the coordinator twice"))
                (is (:receipt (call :steer-model {:command (uuid) :run run :text "And one sentence"}))
                    "more can be added before the agent reads the first")
                (finally (deliver release true) (join! host 60000)))
              (is (= [:completed :merged true] ((juxt :status :settlement-status :published?) (turn/receipt host run))))
              (is (= "Use metric units\n\nAnd one sentence" (last @seen)))
              (is (= [1 1] (mapv :step (:guidance (turn/receipt host run)))))
              (is (nil? (:preview (turn/receipt host run))))
              (is (= :stale (:error (call :steer-model (assoc cmd :command (uuid))))))))))))))

(deftest what-is-added-during-the-answer-is-part-of-the-answer
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [ready (promise) release (promise) seen (atom nil)
              ;; Together more than one message may hold.
              texts [(str "and 3+3? " (apply str (repeat 3900 "x"))) (str "and 4+4? " (apply str (repeat 3900 "y")))]]
          (with-model
            (fn [{:keys [users step]}]
              (if (zero? step)
                (do (deliver ready true) (deref release 15000 nil) "4")
                (do (reset! seen users) "4, 6 and 8")))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (try
                (is (= true (deref ready 10000 nil)))
                (doseq [text texts]
                  (is (:receipt (call :steer-model {:command (uuid) :run run :text text}))))
                (finally (deliver release true) (join! host 60000)))
              (let [{:keys [status published? guidance message]} (turn/receipt host run)
                    posts (:chat (call :workspace {}))]
                (is (= [:completed true [1 1]] [status published? (mapv :step guidance)]))
                (is (str/starts-with? (last @seen) (str/join "\n\n" texts)))
                (is (= ["4, 6 and 8"] (keep #(when (= message (:id %)) (:text %)) posts))
                    "one answer is posted")
                (is (not-any? #(= "4" (:text %)) posts)))))))))))

(deftest handoff-quotes-only-a-published-answer
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [second-agent (uuid)
              task (atom nil)]
          (is (:receipt (call :add-agent {:command second-agent :basis 1 :handle "bob" :name "Bob"
                                          :policy "manual" :persona "reviewer"})))
          (with-model (fn [step] (reset! task (:task step)) "published evidence")
            (let [run (get-in (call :ask-model request) [:receipt :run])
                  handoff (assoc request :command (uuid) :handoff run)]
              (join! host 60000)
              (is (= :denied (:error (call :ask-model handoff))))
              (is (:receipt (call :ask-model (assoc handoff :agent second-agent))))
              (join! host 60000)
              (is (str/includes? @task "published evidence"))))))))))

(deftest a-worker-record-and-removal-are-reviewed-together
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              save (fn [path text]
                     (files/save! conn "owner" {:command (uuid) :basis (files/head conn) :path path :text text}))
              _ (save "Outdated.md" "old")
              _ (collections/write! conn "owner" {:command (uuid) :basis (files/head conn) :memory c/memory :op :install-crm :path managed/path})
              pin (files/head conn)
              {:keys [ids] :as definition} (managed/read-definition conn pin)
              id (random-uuid)
              path (managed/record-path id)
              text (managed/record-text definition id {:roles #{(ids :person)} :values {(ids :party/name) "Maya"} :body "Follow up"})
              code "(defn main [_] false)"
              run (with-model (fn [{:keys [step]}]
                                (case step
                                  0 (tool-call "write_file" {:path (str "/memories/" c/memory "/worker.clj") :content code} 0)
                                  1 (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") path) :content text} 0)
                                  2 (tool-call "shell" {:command (str "rm /memories/" c/memory "/Outdated.md")} 0)
                                  "Ready"))
                    (let [id (get-in (call :ask-model (assoc request :room c/room)) [:receipt :run])]
                      (join! host 60000)
                      id))]
          (let [review (proposed host run)]
            (is (= pin (files/head conn)))
            (let [table (some (comp :properties :comparison) (:changes review))]
              (is (= [nil nil "Maya"] (:values (some #(when (= "party/name" (:label %)) %) (:rows table))))))
            (is (= #{"worker.clj" "Outdated.md" path} (set (keys (texts review)))) (pr-str [review (turn/receipt host run)]))
            (let [ack (decide! host review "accepted")]
              (is (:receipt ack) (pr-str ack)))
            (is (nil? (files/source conn "Outdated.md" (files/head conn))))
            (is (= code (files/source conn "worker.clj" (files/head conn))))
            (is (= text (files/source conn path (files/head conn))))
            (is (nil? (:installed @(:state host)))))))))))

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

(defn with-composite [exercise]
  (c/with-rooms {:rooms [c/room c/other-room]}
    (fn [{actor :owner reopen :open}]
      (do
        (exercise (fn [f] (reopen (fn [host] (f host (c/as host actor))))) (uuid))))))

(defn- write-both! [host call agent finish]
  (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                   :persona "reviewer" :policy "manual"})))
  (is (:receipt (call :link-memory {:command (uuid) :destination c/room :memory c/other-memory
                                     :mode "attach" :permission "propose"})))
  (with-model
    (fn [{:keys [step]}]
      (case step
        0 (tool-call "write_file" {:path (str "/memories/" c/memory "/Plan.md") :content "First"} 0)
        1 (tool-call "write_file" {:path (str "/memories/" c/other-memory "/Study.md") :content "Second"} 0)
        (finish)))
    (let [run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Plan"})
                      [:receipt :run])]
      (is (string? run))
      (join! host 60000)
      run)))

(deftest a-hired-run-gets-the-memories-it-is-handed
  (let [asked (atom []) scope @#'ops/agent-scope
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
            (let [conn ((:file-conn host) c/memory) results (atom [])]
              (is (:receipt (files/save! conn "owner" {:command (uuid) :path "Rules.md" :text "Count twice." :basis (files/head conn)})))
              (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
              (with-redefs [ops/agent-scope (fn [host initiator & more] (swap! asked conj initiator) (apply scope host initiator more))]
                (with-model (fn [{:keys [step] seen :results}]
                              (reset! results seen)
                              (if-let [[_ code] (get steps step)]
                                (tool-call "clojure_eval" {:code code} 0)
                                "Done"))
                  (is (:receipt (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Try it"})))
                  (join! host 120000)))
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

(deftest interrupted-composite-checkpoint
  (with-composite
    (fn [open agent]
      (let [run (open (fn [host call]
                        (write-both! host call agent #(throw (ex-info "Provider stopped" {})))))]
        (open
          (fn [{:keys [control file-conn] :as host} call]
            (is (empty? (get-in (call :model-run {:run run}) [:run :changes])))
            (let [st (:store control)
                  cid (store/conversation-id control)
                  {:keys [record messages]} (store/-load-run-checkpoint st cid (parse-uuid run))
                  bases (:checkpoint/bases record)]
              (is (seq messages))
              (is (= #{(str "simmis-memory-" c/memory) (str "simmis-memory-" c/other-memory) (str "simmis-scratch-private-" c/room)}
                     (set (keys bases))))
              (is (= :dvergr.agent.checkpoint/checkpoint-systems-changed
                     (try (checkpoint/preflight! control control record) nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
              (#'ops/agent-workspace host c/room (get-in @(:state host) [:turns run :endpoint]) nil)
              (is (nil? (checkpoint/preflight! control control record)))
              (is (empty? (:deleted (checkpoint/sweep-embedded! control))))
              (doseq [[id path content] [[c/memory "Plan.md" "First"] [c/other-memory "Study.md" "Second"]]]
                (let [conn (file-conn id)
                      origin (get-in bases [(str "simmis-memory-" id) :checkpoint])]
                  (is (= "empty" (files/head conn)))
                  (is (= content (String. ^bytes (repo/read (atom (gw/resolve-checkpoint conn origin)) path) "UTF-8")))))
              (store/-release-run-checkpoint! st cid (parse-uuid run) (:checkpoint/id record))
              (is (= 3 (count (:deleted (checkpoint/sweep-embedded! control)))))
              (is (empty? (:deleted (checkpoint/sweep-embedded! control)))))))))))

(deftest composite-publication-has-independent-history
  (with-composite
    (fn [open agent]
      (let [run (open (fn [host call] (write-both! host call agent (constantly "Ready"))))
            summary (fn [call] (get-in (call :model-run {:run run}) [:run :changes]))
            decide (fn [host {:keys [memory] :as row}]
                     (decide! host row (if (= c/memory memory) "accepted" "rejected")))
            stated (fn [row] (dissoc row :main :decide? :memory-title))
            saved
            (open
              (fn [{:keys [file-conn] :as host} call]
                (let [rows (summary call)]
                  (is (= #{c/memory c/other-memory} (set (map :memory rows))))
                  (is (= [[run]] (distinct (map :runs rows))))
                  (is (= 2 (count (set (map :id rows)))))
                  (doseq [row rows]
                    (is (= "empty" (files/head (file-conn (:memory row)))))
                    (is (:receipt (decide host row))))
                  (map stated (summary call)))))]
        (open
          (fn [{:keys [file-conn] :as host} call]
            (doseq [row saved] (is (:receipt (decide host row))))
            (is (= saved (map stated (summary call)) (map stated (get-in (call :run-history {:room c/room}) [:rows 0 :changes]))))
            (doseq [{:keys [memory status revision] :as row} saved]
              (let [history (call :file-history {:room c/room :memory memory :generation (if (= c/memory memory) 1 2)})]
                (if (= c/memory memory)
                  (do (is (= :accepted status))
                      (is (= revision (files/head (file-conn memory))))
                      (is (= [row] (map stated (:changes (first (:history history)))))))
                  (do (is (= :rejected status))
                      (is (nil? revision))
                      (is (= [row] (map stated (:forks history))))
                      (is (= "empty" (files/head (file-conn memory))))))))))))))

(deftest a-conflict-or-revocation-is-local-to-one-memory
  (with-composite
    (fn [open agent]
      (open
        (fn [{:keys [file-conn owner] :as host} call]
          (let [run (write-both! host call agent (constantly "Ready"))
                receipt #(get-in (call :model-run {:run run}) [:run])
                changes (into {} (map (juxt :memory identity)) (:changes (receipt)))
                approve #(decide! host (changes %) "accepted")
                studio (file-conn c/other-memory)]
            (is (:receipt (files/save! studio owner {:command (uuid) :basis "empty" :generation 1
                                                     :memory c/other-memory :path "Study.md" :text "Concurrent"})))
            (is (= :conflict (:error (approve c/other-memory))))
            (is (:receipt (approve c/memory)))
            (is (= "First" (files/source (file-conn c/memory) "Plan.md" (files/head (file-conn c/memory)))))
            (is (= "Concurrent" (files/source studio "Study.md" (files/head studio))))
            (let [change {:command (uuid) :destination c/room :memory c/other-memory
                          :mode "attach" :permission "read"}]
              (is (:receipt (call :link-memory change))))
            ;; Its owner still decides about it, whatever this room may do.
            (is (= #{c/memory c/other-memory} (set (map :memory (:changes (receipt))))))
            (is (= :conflict (:error (approve c/other-memory))))
            (is (:receipt (decide! host (changes c/other-memory) "rejected")))))))))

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

(deftest agent-prepares-a-named-contact-in-its-fork
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              ref {:room c/room :memory c/memory :generation 1}
              path (str "Entities/" (uuid) ".md")
              _ (is (:receipt (call :install-crm (assoc ref :command (uuid) :basis (files/head conn)
                                                       :path "Schema/managed.edn"))))
              rev (files/head conn)
              edit "{\"roles\":[\"customer\"],\"set\":{\"party/name\":\"Elena\",\"customer/status\":\"Active\"},\"card\":[\"customer/status\"]}"
              seen (atom [])]
          (with-model
            (fn [{:keys [step results]}]
              (reset! seen results)
              (case step
                0 (tool-call "simmis_wiki" {:memory c/memory :path path :kind "create" :revision rev :text edit} 0)
                1 (let [{:keys [destination text]} (clojure.edn/read-string (first results))]
                    (tool-call "write_file" {:path destination :content text} 0))
                "Review the new contact."))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (join! host 60000)
              (let [review (proposed host run)]
                (is (= [path] (mapv :path (:changes review))) (pr-str [@seen review]))
                (is (some #(and (= "customer/status" (:label %)) (= [nil nil "Active"] (:values %)))
                          (get-in review [:changes 0 :comparison :properties :rows])))
                (is (= rev (files/head conn)))
                (is (empty? (:rows (call :wiki ref))))
                (is (:receipt (decide! host review "accepted")))
                (is (= ["Elena"] (mapv :title (:rows (call :wiki ref)))))
                (let [record (call :wiki (assoc ref :path path))]
                  (is (= ["customer/status"] (:card record)))
                  (is (= (str (str "simmis:memory/" c/memory "/1/") (:revision record) "/Entities%2F" (subs path 9))
                         (:citation record))))
                (let [change (assoc ref :command (uuid) :basis (files/head conn) :path path
                                    :kind "patch" :text "{\"append\":\"Do not keep this\"}")
                      ack (call :propose-file change)
                      id (get-in ack [:receipt :proposal])]
                  (is id (pr-str ack))
                  (is (= ack (call :propose-file change)))
                  (is (:receipt (decide! host (c/proposal host (:owner host) id) "rejected")))
                  (is (= "" (:body (call :wiki (assoc ref :path path)))))))))))))))

(defn- publish-evidence! [host id]
  (let [call (c/as host (:owner host))
        conn ((:file-conn host) c/memory)
        cmd #(hash-map :room c/room :memory c/memory :generation 1
                       :command (uuid) :path % :basis (files/head conn))]
    (doseq [op [:install-crm :install-evidence]]
      (is (:receipt (call op (cmd "Schema/managed.edn")))))
    (let [input (assoc (cmd (str "Entities/" (uuid) ".md")) :kind "create"
                       :text (json/write-value-as-string
                              {:roles ["evidence"]
                               :set {"evidence/locator" (str (str "simmis:message/" c/room "/") id)
                                     "evidence/revision" "fixture-v1"}}))
          id (get-in (call :propose-file input) [:receipt :proposal])]
      (is id)
      (is (:receipt (decide! host (c/proposal host (:owner host) id) "accepted"))))))

(deftest automatic-excerpts-and-explicit-room-queries
  (fixture
    (fn [open {:keys [agent] :as request}]
      (let [session (uuid)
            seen (atom [])
            control (atom nil)
            ask (assoc request :direct session :text "@ada deadline?")]
        (with-model
          (fn [{:keys [system task step results]}]
            (swap! seen conj [task results])
            (case step
              0 (tool-call "clojure_eval"
                           {:code (str "(do (require '[is.simm.room-query :as chat] '[datahike.api :as d]
                                               '[simmis.memory :as mem] '[is.simm.memory-query :as wiki])
                                       (def conversation (chat/db))
                                       (let [{:keys [db fields]} (mem/open \"" c/memory "\")]
                                         (d/q '[:find ?text ?rev :in $ $room % ?fields
                                                :where ($room post ?m)
                                                       [$room ?m :message/id ?id] [$room ?m :message/content ?text]
                                                       [(str \"simmis:message/" c/room "/\" ?id) ?link]
                                                       (property ?e ?fields :evidence/locator ?link)
                                                       (property ?e ?fields :evidence/revision ?rev)]
                                              db conversation (into wiki/rules chat/rules) fields)))")} 0)
              1 (do
                  (d/post! @control (d/message :owner :team "Later post"))
                  (tool-call "clojure_eval"
                             {:code "(d/q '[:find [?text ...] :in $ % :where (post ?m) [?m :message/content ?text]]
                                          conversation chat/rules)"} 0))
              2 (let [example (second (re-find #"In code use (\(d/q .*?\}\))\." system))]
                  (is (string? example))
                  (tool-call "clojure_eval" {:code example} 0))
              "done"))
          (open
            (fn [host call]
              (is (:receipt (call :set-agent {:agent agent :basis 1 :command session
                                              :route "rehearsal" :policy "contextual"
                                              :listen true :compact true})))
              (let [post {:command (uuid) :text "Friday deadline"}]
                (let [id (get-in (call :post post) [:receipt :message])]
                  (is id)
                  (publish-evidence! host id))
                (is (:receipt (call :post post))))
              (doseq [n (range 7)]
                (is (:receipt (call :post {:command (uuid) :text (str "Shared " n)}))))
              (is (:receipt (call :post {:command (uuid) :text "Unprompted Friday"})))
              (is (empty? @seen))))
          (open
            (fn [host call]
              (reset! control (:control host))
              (let [preview (call :model-context (dissoc ask :command))]
                (is (= 11 (count (get-in preview [:context :shared-ids]))) "every message, with the two of the proposal")
                (is (true? (get-in preview [:context :compact?])))
                (is (not-any? #{"room_history"} (get-in preview [:context :tools]))))
              (is (:receipt (call :ask-model ask)))
              (join! host 45000)
              (let [[task results] (last @seen)]
                (is (str/includes? (str task) "Shared 6"))
                (is (str/includes? (str task) "Friday deadline"))
                (is (str/includes? (str (first results)) "\"Friday deadline\" \"fixture-v1\"") results)
                (is (str/includes? (str (second results)) "Unprompted Friday") results)
                (is (not (str/includes? (str (second results)) "Later post")) results)
                (is (str/includes? (str (nth results 2 nil)) "Later post") results))
              (is (:receipt (call :set-agent {:agent agent :basis (:agent-version (call :workspace {}))
                                              :command (uuid) :policy "contextual" :listen false})))
              (is (= :denied (:error (call :ask-model (assoc ask :command (uuid)))))))))))))

(deftest long-direct-run-compacts-on-its-own-route-and-wallet
  ;; Force pressure only. Real tool grouping, summary dispatch, admission,
  ;; provider accounting and settlement still run through Dvergr.
  (fixture
    (fn [open {:keys [agent] :as request}]
      (let [session (uuid)
            calls (atom [])
            steps (atom 0)]
        (with-redefs [dvergr.chat.compaction/should-compact? (fn [& _] (= 3 @steps))
                      dvergr.chat.compaction/compaction-needed-tokens (fn [& _] 1)]
          (with-model
            (fn [{:keys [model task]}]
              (swap! calls conj model)
              (if (= task "compute")
                (let [n (swap! steps inc)]
                  (if (<= n 3)
                    (tool-call "clojure_eval" {:code (str "(+ 40 " n ")")} 1)
                    {:content "done" :usage {:input-tokens 0 :output-tokens 2}}))
                {:content "First tool returned 41." :usage {:input-tokens 0 :output-tokens 7}}))
            (open
              (fn [host call]
                (is (:receipt (call :set-agent {:agent agent :basis 1 :command session
                                                :route "rehearsal" :policy "contextual" :compact true})))
                (let [id (get-in (call :ask-model (assoc request :text "compute" :direct session)) [:receipt :run])]
                  (join! host 30000)
                  (let [row (turn/receipt host id)]
                    (is (= :completed (:status row)))
                    (is (= (repeat 5 "scripted/rehearsal") @calls))
                    (is (= 12 (:charged row)))
                    (is (:settled? row))
                    (is (= (- budget 12) (:microdollars (turn/view host (:owner host)))))))))))))))

(deftest manual-wiki-maintenance
  (fixture
   (fn [open _]
     (let [wiki (uuid) timer (uuid) saved (atom nil)]
       (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                configure (fn [id action & [activation]]
                            (call :set-monitor (cond-> {:command id :basis (:basis (automation/view host)) :action action}
                                                 activation (assoc :activation activation))))
                conn ((:file-conn host) c/memory)
                before (files/head conn)]
            (is (:receipt (configure timer "start")))
            (is (:receipt (configure wiki "wiki")))
            (is (= :busy (:error (configure (uuid) "wiki"))))
            (is (= :stale (:error (configure (uuid) "pause"))))
            (is (:receipt (configure (uuid) "pause" wiki)))
            (is (:clock @(:monitor-service host)))
            (let [msg (get-in (call :post {:command (uuid) :text "@ada Follow [[Next]]\n```clj"}) [:receipt :message])
                  request {:activation wiki :message msg :command (uuid)}]
              (is (= :stale (:error (call :wiki-note request))))
              (is (:receipt (configure (uuid) "resume" wiki)))
              (is (= :denied (:error (call :wiki-note (assoc request :message (uuid))))))
              (let [ack (call :wiki-note request)
                    id (get-in ack [:receipt :proposal])
                    review (c/proposal host (:owner host) id)]
                (is id (pr-str ack))
                (is (= ack (call :wiki-note request)))
                (is (= :conflict (:error (call :wiki-note (assoc request :command (uuid))))))
                (is (= before (files/head conn)))
                (is (= (str "Notes/" msg ".md") (get-in review [:changes 0 :path])) (pr-str review))
                (is (str/includes? (str (texts review)) (str (str "simmis:message/" c/room "/") msg)))
                (is (= id (:wiki-review (last (:chat (call :workspace {}))))))
                (reset! saved [request ack]))))))
       (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                [request ack] @saved]
            (is (= #{timer wiki} (set (map #(get-in % [:plan :id]) (:activities (automation/view host))))))
            (is (= ack (call :wiki-note request)))
            (is (:receipt (decide! host (c/proposal host (:owner host) (get-in ack [:receipt :proposal])) "accepted"))))))))))

(deftest agent-prepares-a-claim-and-its-source-together
  (fixture
    (fn [open request]
      (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                conn ((:file-conn host) c/memory)
                route {:room c/room :memory c/memory :generation 1}
                install #(call % (assoc route :command (uuid) :basis (files/head conn)
                                        :path "Schema/managed.edn"))
                _ (is (:receipt (install :install-crm)))
                _ (is (:receipt (install :install-evidence)))
                before (files/head conn)
                source (uuid)
                source-path (str "Entities/" source ".md")
                claim-path (str "Entities/" (uuid) ".md")
                batch [{:kind "create" :path claim-path
                        :edit {:roles ["claim"] :set {"claim/statement" "Letter still missing"
                                                      "claim/status" "reported" "claim/sources" [source]}}}
                       {:kind "create" :path source-path
                        :edit {:roles ["evidence"] :set {"evidence/locator" "fixture:interview"
                                                         "evidence/revision" "1"}}}]
                outputs (atom nil)]
            (with-model
              (fn [{:keys [step results]}]
                (case step
                  0 (tool-call "simmis_wiki" {:memory c/memory :kind "batch" :revision before
                                              :text (json/write-value-as-string batch)} 0)
                  (1 2) (do
                          (when (= 1 step)
                            (reset! outputs (:files (clojure.edn/read-string (first results)))))
                          (let [{:keys [destination text]} (nth @outputs (dec step))]
                            (tool-call "write_file" {:path destination :content text} 0)))
                  "Please review the two proposed records."))
              (let [run (get-in (call :ask-model request) [:receipt :run])]
                (join! host 60000)
                (let [review (proposed host run)]
                  (is (= #{claim-path source-path} (set (keys (texts review)))) (pr-str review))
                  (is (= before (files/head conn)))
                  (is (:receipt (decide! host review "accepted")))
                  (is (= [claim-path] (mapv :path (:incoming (call :wiki (assoc route :path source-path)))))))))))))))

(deftest selected-wiki-synthesis
  (fixture
    (fn [open {:keys [agent route]}]
      (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                conn ((:file-conn host) c/memory)
                before (files/head conn)
                activation (uuid)
                _ (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                                  :route route :policy "contextual"})))
                _ (is (:receipt (call :set-monitor {:command activation :basis 0 :action "wiki"})))
                post #(get-in (call :post {:command (uuid) :text %}) [:receipt :message])
                ids (mapv post ["Register reports March" "Interview reports May"])
                _ (post "Out of scope")
                request {:activation activation :agent agent :route route :messages (str/join " " ids)}
                ask #(call :ask-model (assoc request :command (uuid) :messages %))
                write #(tool-call "write_file" {:path (str "/memories/" c/memory "/Notes/Dispute.md") :content %} 0)
                linked (str "# Disputed\n[[Missing page|Matter overview]]\n" (str/join "\n" (map #(str (str "[Source](simmis:message/" c/room "/") % ")") ids)))]
            (is (= :invalid (:error (ask (str (first ids) " " (first ids))))))
            (is (= :denied (:error (ask (uuid)))))
            (is (= :invalid (:error (call :model-context (assoc request :text "extra")))))
            (with-model
              (fn [{:keys [step]}] (if (zero? step) (write (str "# Unsourced\n\n~~~\n" linked "\n~~~\n")) "done"))
              (let [run (get-in (ask (first ids)) [:receipt :run])]
                (join! host 60000)
                (is (= :missing-source (get-in @(:state host) [:turns run :review-unavailable])))))
            (with-model
              (fn [{:keys [task step]}]
                (when (zero? step)
                  (is (str/includes? task "Interview reports May"))
                  (is (not (str/includes? task "Out of scope"))))
                (if (zero? step) (write linked) "done"))
              (let [cmd (assoc request :command (uuid))
                    ack (call :ask-model cmd)
                    run (get-in ack [:receipt :run])]
                (is run (pr-str ack))
                (join! host 60000)
                (let [review (proposed host run)]
                  (is (= linked (get (texts review) "Notes/Dispute.md")) (pr-str review))
                  (is (= (sort ids) (get-in review [:wiki-impact 0 :sources])))
                  (is (= :unresolved (get-in review [:wiki-impact 0 :links 0 :status])))
                  (is (= before (files/head conn)))
                  (is (= ids (:wiki-sources (turn/receipt host run))))
                  (is (:receipt (decide! host review "accepted")))
                  (is (= linked (:text (files/document conn {:path "Notes/Dispute.md"}))))
                  (is (= :conflict (:error (ask (first ids)))))
                  (is (= run (get-in (call :ask-model cmd) [:receipt :run]))))))
            ;; A later reminder adds no evidence. Inspect the published graph,
            ;; deliberately try a different revision, then leave the page alone.
            (let [head (files/head conn)
                  message (post "Reminder: the interview still says May")
                  read-page {:memory c/memory :path "Notes/Dispute.md"}
                  seen (atom nil)]
              (with-model
                (fn [{:keys [step results]}]
                  (case step
                    0 (tool-call "simmis_memory_knowledge" read-page 0)
                    1 (tool-call "simmis_memory_knowledge" (assoc read-page :revision before) 0)
                    (do (reset! seen results) "No new evidence.")))
                (let [run (get-in (ask message) [:receipt :run])]
                  (join! host 60000)
                  (is (= head (files/head conn)))
                  (is (= head (:revision (clojure.edn/read-string (first @seen)))) (pr-str @seen))
                  (is (str/includes? (str (second @seen)) "stale"))
                  (is (empty? (:reviews (turn/receipt host run)))))))))))))

(deftest wiki-citation-and-identity-contract
  (let [batch {:memory "project" :basis "old" :posts [{:link (str "simmis:message/" c/room "/1")}]}
        source (str "[Report](simmis:message/" c/room "/1)")
        old (str "---\nsimmis-id: " (uuid) (str "\n---\n# Original\n\n[Earlier](simmis:message/" c/room "/2)\n"))
        assess (fn [text]
                 (try
                   (maintenance/assess batch [{:memory "project" :basis "old"
                                               :notes [{:path "Case.md" :before old :after text}]}])
                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
    (is (= :preservation (assess source)))
    (is (= :preservation (assess (str (first (str/split old #"\[Earlier")) source))))
    (is (= :missing-source (assess (str old "!" source))))
    (is (= :missing-source (assess (str old source (str "\n[Other](simmis:message/" c/room "/3)")))))
    (is (contains? (assess (str old source)) :answer))))

(deftest authored-room-requests-remain-selectable
  (let [post {:id (random-uuid) :from :owner :to nil
              :metadata {:dvergr/recipients #{:team :ada}
                         :object {:kind :is.simm.desktop.model-turn/request}}}
        snapshot {:trigger-run {(str (:id post)) "run"}}]
    (is (conversation/own-public-post? snapshot "owner" post))
    (is (not (conversation/own-public-post? snapshot "other" post)))
    (is (not (conversation/own-public-post? snapshot "owner" (assoc-in post [:metadata :dvergr/recipients] #{:ada}))))
    (is (not (conversation/own-public-post? (assoc-in snapshot [:turns "run" :maintenance] {}) "owner" post)))))

(defn- journal-step [pages step summary subject citations]
  (if (<= 0 step 2)
    (let [child (if (zero? step) subject (nth pages (dec step)))
          content (str "# " summary "\n\n" summary " · [[" (str/replace child #"\.md$" "") "]]\n"
                       (when (zero? step) citations))]
      (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") (nth pages step)) :content content} 0))
    "ready"))

(deftest hourly-wiki-room-default
  (fixture
   (fn [open {:keys [agent route]}]
     (open
      (fn [desk _]
        (let [root desk
              call (c/as desk (:owner desk))
              id (uuid)
              cmd {:command id :basis 0 :agent agent :route route :coverage "room" :monitor-basis 0}
              plan #(get-in @(:state desk) [:activities id :plan])
              monitor #(call :set-monitor {:command (uuid) :basis (:basis (automation/view desk))
                                           :action % :activation id})
              calls (atom 0)
              tick (fn [ts]
                     (#'automation/tick! (assoc desk :drive-wiki! (fn [& _] (swap! calls inc) :waiting))
                                         #'ops/fold (:clock @(:monitor-service desk)) (java.util.Date. ts)))]
          (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                          :route "inherit" :policy "contextual"})))
          (is (= :stale (:error (call :set-room-model (assoc cmd :monitor-basis 42)))))
          (is (nil? (:room-route @(:state desk))))
          (is (:receipt (call :set-room-model cmd)))
          (is (:receipt (call :set-room-model cmd)))
          (is (= agent (get-in (plan) [:follow :agent])))
          (is (= route (get-in (plan) [:follow :route])))
          (let [due (:next-fire (plan))]
            (tick (dec due))
            (is (zero? @calls))
            (tick due)
            (tick (+ due 60000))
            (is (= 1 @calls))
            (is (= (+ due 3600000) (get-in (automation/view desk) [:activities 0 :plan :next-fire])))
            (is (:receipt (monitor "now")))
            (tick due)
            (is (= 2 @calls))
            (is (:receipt (monitor "pause")))
            (tick (+ due 7200000))
            (is (= 2 @calls))
            (is (:receipt (monitor "resume")))
            (is (:receipt (monitor "stop")))
            (is (= :stopped (:state (plan)))))))))))

(defn- meeting []
  {:command (uuid) :room c/room :title "Juniper House"
   :text (slurp (io/resource "meetings/juniper.vtt"))})

(deftest jigasi-delivery
  (fixture
   (fn [open _]
     (let [conference (uuid)
           event {:event "SPEECH" :timestamp 1704067202000 :participant {:name "Jo"}
                  :transcript [{:text "@guide is quoted here."}]}
           final {:room_name (str conference "@muc.meet.jitsi")
                  :start_time "2024-01-01T00:00:00Z" :end_time "2024-01-01T00:02:12Z"
                  :events [(assoc event :is_interim true) event]}
           parsed (transcript/jigasi final)
           route #(when (= % c/room) conference)
           deliver #(ops/receive-meeting! % route parsed)]
       (is (= 1 (count (:parts parsed))))
       (is (= 1 (count (re-seq #"@guide" (first (:parts parsed))))))
       (is (thrown? Exception (transcript/jigasi (dissoc final :end_time))))
       (let [long (:parts (transcript/jigasi (assoc final :events (repeat 700 event))))]
         (is (< 1 (count long)))
         (is (every? #(<= (count %) 12000) long))
         (is (= 700 (count (re-seq #"@guide" (apply str long))))))
       (open
        (fn [host call]
          (is (thrown? Exception (ops/receive-meeting! host route (assoc parsed :conference (uuid)))))
          (is (= (deliver host) (deliver host)))
          (is (thrown? Exception (ops/receive-meeting! host route (assoc parsed :parts ["Changed"]))))))
       (open
        (fn [host call]
          (deliver host)
          (let [rows (filter :transcript? (:chat (call :workspace {})))]
            (is (= 1 (count rows)))
            (is (= "Room meeting" (:author (first rows))))
            (is (str/includes? (:text (first rows)) "Jo: @guide")))
          (let [batch (assoc parsed :start "2024-02-01T00:00:00Z" :parts ["Part one" "Part two"])
                submit #(ops/receive-meeting! host route batch)
                posts (submit)
                root (get-in posts [0 :receipt :message])]
            (is (= posts (submit)))
            (let [view (call :workspace {:thread root})]
              (is (= "Part one" (get-in view [:root :text])))
              (is (= ["Part two"] (mapv :text (filter :reply (:chat view)))))))))))))

(deftest meeting-transcript
  (fixture
   (fn [open _]
     (let [cmd (meeting)
           post (atom nil)]
       (open
        (fn [desk call]
          (let [submit #(call :import-transcript %)]
            (doseq [bad ["" "WEBVTT" "WEBVTT\n\nNOTE hello" "WEBVTT\n\n00:70.000 --> 00:80.000\nx"
                         "WEBVTT\n\n00:02.000 --> 00:01.000\nx" "WEBVTT\n\n00:00.000 --> 00:01.000\nx\n00:02.000 --> 00:03.000\ny"]]
              (is (= :invalid (:error (submit (assoc cmd :text bad))))))
            (is (= :denied (:error (ops/invoke! desk (uuid) :import-transcript cmd))))
            (is (= :denied (:error (ops/invoke! desk (:owner desk) :import-transcript (dissoc cmd :room)))))
            (is (= :limit (:error (submit (assoc cmd :text (str "WEBVTT\n\n00:01.000 --> 00:02.000\n"
                                                                (apply str (repeat 11960 "x"))))))))
            (is (empty? (filter :transcript? (:chat (call :workspace {})))))
            (reset! post (submit cmd))
            (is (get-in @post [:receipt :message]))
            (is (= :conflict (:error (submit (assoc cmd :title "Other")))))
            (is (= @post (submit cmd)))
            (is (:recorded (call :receipt {:command (:command cmd)}))))))
       (open
        (fn [_ call]
          (is (= @post (call :import-transcript cmd)))
          (let [chat (:chat (call :workspace {}))
                row (first (filter :transcript? chat))]
            (is (= 1 (count (filter :transcript? chat))))
            (is (= (get-in @post [:receipt :message]) (:id row)))
            (is (str/includes? (str (:text row)) "00:00:08.000 – 00:00:12.000  Sam: I will place"))
            (is (not-any? #(= (:id row) (:reply %)) chat)))))))))

(deftest wiki-follows-room-after-activation
  (fixture
   (fn [open {:keys [agent route]}]
     (let [id (uuid) original (atom nil)]
       (open
        (fn [desk _]
          (let [root desk
                call (c/as desk (:owner desk))
                monitor #(call :set-monitor (merge {:command (uuid) :basis (:basis (automation/view desk))
                                                    :activation id :action %1} %2))
                share #(get-in (call :post {:command (uuid) :text %})
                                [:receipt :message])
                drive #(ops/drive-wiki! root desk id (:clock @(:monitor-service desk)))]
            (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                            :route route :policy "contextual" :listen false})))
            (is (:receipt (call :set-monitor {:command id :basis 0 :action "wiki"})))
            (is (share "Old report"))
            (is (= :denied (:error (monitor "follow" {:agent agent :route route}))))
            (is (:receipt (monitor "follow" {:coverage "room" :agent agent :route route})))
            (d/post! (:control desk) (d/message :private :other "Internal traffic"))
            (is (= :waiting (drive)))
            (let [msg (get-in (call :import-transcript (meeting)) [:receipt :message])
                  colleague (d/message :colleague :team "Other participant")
                  other (str (:id colleague))
                  pages (digest/paths c/room (:ts colleague))
                  citations (str (str "[Source](simmis:message/" c/room "/") msg (str ")\n[Source](simmis:message/" c/room "/") other ")")]
              (d/post! (:control desk) colleague)
              (with-model
                (fn [{:keys [task step]}]
                  (if (zero? step)
                    (do (is (str/includes? task "Juniper House approved ordering"))
                        (is (str/includes? task "Speaker labels are unverified"))
                        (is (str/includes? task "only a suggestion"))
                        (is (not (re-find #"Old report|Internal traffic" task)))
                        (is (str/includes? task "Other participant"))
                        (is (str/includes? task (pr-str pages)))
                        (tool-call "write_file" {:path (str "/memories/" c/memory "/Report.md")
                                                 :content (str "# Report\n" citations)} 0))
                    (if (<= step 3)
                      (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") (nth pages (dec step)))
                                               :content (if (= step 1) "# Evidence\n[[Report]]" "# Overview")} 0)
                      "ready")))
                (let [host (assoc desk :drive-wiki! (partial ops/drive-wiki! root))]
                  (#'automation/tick! host #'ops/fold (:clock @(:monitor-service desk))
                                      (java.util.Date. (get-in @(:state desk) [:activities id :plan :next-fire])))
                  (is (= :running (get-in (automation/view desk) [:activities 0 :progress]))))
                (join! desk 60000))
              (let [plan (get-in @(:state desk) [:activities id :plan])
                    run (:last-run plan)
                    review (proposed desk run)]
                (reset! original plan)
                (let [texts (texts review)]
                  (is (str/includes? (str (texts (first pages))) (str (str "simmis:message/" c/room "/") other)))
                  (doseq [[child parent] (partition 2 1 pages)]
                    (is (str/includes? (str (texts parent)) (str "[[" (str/replace child #"\.md$" "") "]]")))))
                (is (some #(= {:activation id :run run} (:schedule-ref %)) (:chat (call :workspace {}))))
                (is (= run (:wiki-run (first (filter :transcript? (:chat (call :workspace {})))))))
                (is (= [msg other] (:wiki-sources (turn/receipt desk run))))
                (is (= [true 0] ((juxt :settled? :charged) (turn/receipt desk run))))
                (let [swapped (assoc-in desk [:models :aliases route] "different-model")]
                  (is (= :configuration (ops/drive-wiki! (assoc root :lookup {c/room swapped}) swapped id
                                                         (:clock @(:monitor-service desk))))))
                (is (= :review (drive)))
                (is (:receipt (decide! desk review "rejected")))
                (is (= :caught-up (drive)))
                (is (= :waiting (drive)))
                (let [again (share "Same information, still no new facts")]
                  (with-model (constantly "No changes needed")
                    (is (= :running (drive)))
                    (join! desk 60000))
                  (let [current (get-in @(:state desk) [:activities id :plan])
                        receipt (turn/receipt desk (:last-run current))]
                    (is (= [again] (:wiki-sources receipt)))
                    (is (= [:completed true true 0]
                           ((juxt :status :silent? :settled? :charged) receipt)))
                    (is (empty? (:reviews receipt)))
                    (is (= :waiting (drive)))
                    (reset! original current)))
                (is (:receipt (monitor "pause" {})))
                (is (share "Paused evidence"))
                (is (:receipt (monitor "resume" {})))
                (is (= :waiting (drive)))
                (is (:receipt (call :set-agent {:agent agent :basis (:agent-version @(:state desk))
                                                :policy "contextual" :command (uuid) :route "off"})))
                (is (= :configuration (drive))))))))
       (open
        (fn [desk _]
          (let [plan (get-in @(:state desk) [:activities id :plan])]
            (is (some? (:last-run @original)))
            (is (= (:last-run @original) (:last-run plan)))
            (is (< (:cursor @original) (:cursor plan))))))))))

(deftest wiki-batch-bounds
  (let [rows [{:cursor 1 :id "a" :size 7000} {:cursor 2 :id "b" :size 6000}]]
    (is (= {:cursor 1 :ids ["a"]} (maintenance/next-batch {} rows)))
    (is (= {:cursor 2 :ids ["b"]} (maintenance/next-batch {:wiki-runs {"a" "done"}} rows)))
    (is (= {:cursor 2 :ids []} (maintenance/next-batch {:wiki-notes {"a" 1 "b" 2}} rows)))
    (is (nil? (maintenance/next-batch {} [])))))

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
                                        (= #{:db :revision :fields :types} (set (keys s)))]))")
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
              (is (str/includes? (str attrs) ":kg/page") attrs)
              (is (str/includes? (str attrs) "true true") attrs)
              (is (str/includes? (str attrs) ":geschichte.commit/id") attrs)
              (is (str/includes? (str attrs) "studio-reader") attrs)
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

(defn- exercise-wiki-recovery [open {:keys [agent route]}]
   (let [saved (atom nil)]
     (open
      (fn [desk _]
        (let [root desk
              call (c/as desk (:owner desk))
              conn ((:file-conn desk) c/memory)
              save! #(files/save! conn "owner" {:command (uuid) :path %1 :text %2 :basis (files/head conn)})
              activation (uuid)
              start {:command activation :basis 0 :action "wiki" :coverage "room" :agent agent :route route}
              drive #(ops/drive-wiki! root desk activation (:clock @(:monitor-service desk)))
              share #(get-in (call :post {:command (uuid) :text %})
                             [:receipt :message])]
          (is (= :denied (:error (call :set-monitor (assoc start :command (uuid))))))
          (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                          :route route :policy "contextual" :listen true})))
          (is (:receipt (save! "Cases/Atlas.md" "---\naliases: [R-017]\n---\n# Atlas\n")))
          (is (:receipt (save! "Research.md" "See [[Cases/Atlas]].")))
          (is (:receipt (save! "Methods.md" "Cohort recruitment guidelines")))
          (is (:receipt (save! "Unrelated.md" "Confidential draft")))
          (let [basis (files/head conn)]
            (is (share "Prior discussion"))
            (is (:receipt (call :set-monitor start)))
            (is (= :waiting (drive)))
            (let [ids [(share "R-017 has 120 samples") (share "R-017 actually has 210 samples")]
                  timestamp (:ts (first (d/messages (:control desk) {:message-ids [(parse-uuid (first ids))] :limit 1})))
                  pages (digest/paths c/room timestamp)
                  calendar #(call :calendar {:date (digest/day timestamp) :level % :memory c/memory :generation 1})
                  link #(str (str "[Source](simmis:message/" c/room "/") % ")")
                  result (str "---\naliases: [R-017]\n---\n# Atlas\nDisputed.\n120 " (link (first ids))
                              "\n210 " (link (second ids)) "\n")]
              (with-model
                (fn [{:keys [task step results]}]
                  (case step
                    0 (do
                        (doseq [fragment ["Cases/Atlas.md" "Research.md" "120 samples" "210 samples"]]
                          (is (str/includes? task fragment)))
                        (is (not (re-find #"Prior discussion|Unrelated|Confidential draft" task)))
                        (tool-call "simmis_memory_knowledge" {:memory c/memory :query "cohort recr"} 17))
                    1 (do (is (str/includes? (str results) "Methods.md"))
                          (is (not (str/includes? (str results) "Unrelated.md")))
                          (tool-call "write_file" {:path (str "/memories/" c/memory "/Cases/Atlas.md") :content result} 0))
                    2 (tool-call "write_file" {:path (str "/memories/" c/memory "/Research.md")
                                               :content "See [[Cases/Atlas]]. Cohort size disputed."} 0)
                    6 "1 | R-017 disputed cohort: 120 or 210 samples."
                    (journal-step pages (- step 3) "Disputed cohort" "Cases/Atlas.md" (str/join "\n" (map link ids)))))
                (is (= :running (drive)))
                (join! desk 60000))
              (let [activity (first (:activities (automation/view desk)))
                    run (get-in activity [:plan :last-run])
                    receipt (turn/receipt desk run)
                    review (proposed desk run)]
                (is (= ids (:wiki-sources receipt)))
                (let [batches (call :wiki-history {})]
                  (is (= run (get-in batches [:rows 0 :node])))
                  (is (nil? (get-in batches [:rows 0 :summary])))
                  (is (= ids (mapv :id (:rows (call :wiki-history {:node run})))))
                  (is (= :invalid (:error (call :wiki-history {:node (uuid)})))))
                (is (= basis (get-in receipt [:wiki-basis :basis])))
                (is (= maintenance/contract (get-in receipt [:wiki-basis :policy])))
                (is (= {:posts 2 :hints 2 :status :completed :reviews 1} (:last-batch activity)))
                (is (= :review (drive)))
                (is (= basis (files/head conn)))
                (is (nil? (get-in (calendar "day") [:journal :page])))
                (is (= :stale (:error (call :calendar {:memory c/memory :generation 2}))))
                (is (:receipt (decide! desk review "accepted")))
                (is (= "R-017 disputed cohort: 120 or 210 samples." (get-in (call :wiki-history {}) [:rows 0 :summary])))
                (doseq [[level page child] (map vector ["year" "month" "day"] (reverse pages) [(second pages) (first pages) nil])]
                  (let [view (:journal (calendar level))]
                    (is (= (files/head conn) (:revision view)))
                    (is (= page (get-in view [:page :path])))
                    (is (= child (get-in view [:children 0 :path])))))
                (is (= result (:text (files/document conn {:path "Cases/Atlas.md"}))))
                (is (= :caught-up (drive)))
                (is (= pages (get-in receipt [:wiki-basis :journal])))
                (is (= #{"Research.md" (first pages)} (set (files/backlinks conn (files/head conn) "Cases/Atlas.md"))))
                (doseq [[child parent] (partition 2 1 pages)]
                  (is (= [parent] (files/backlinks conn (files/head conn) child))))
                ;; A later detail can reuse both adopted rollups. A
                ;; maintenance response never triggers another Run.
                (let [path (first pages)
                      original (:text (files/document conn {:path path}))
                      msg (d/message :other-agent :team "Another observation" nil {:role :assistant})
                      text (str original "\nLater observation " (link (str (:id msg))))]
                  (d/post! (:control desk) msg)
                  (with-model
                    (fn [{:keys [step task]}]
                      (if (zero? step)
                        (do (is (str/includes? task "Another observation"))
                            (is (str/includes? task "R-017 disputed cohort: 120 or 210 samples."))
                            (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") path) :content text} 0))
                        "1 | Another observation.\n2 | R-017 remains disputed."))
                    (is (= :running (drive)))
                    (join! desk 60000))
                  (let [run (get-in @(:state desk) [:activities activation :plan :last-run])
                        review (proposed desk run)]
                    (is (= [path] (mapv :path (:changes review))))
                    (is (:receipt (decide! desk review "accepted")))
                    (is (str/starts-with? (:text (files/document conn {:path path})) text))
                    (let [group (first (:rows (call :wiki-history {})))]
                      (is (= "R-017 remains disputed." (:summary group)))
                      (is (= ["Another observation." "R-017 disputed cohort: 120 or 210 samples."]
                             (mapv :summary (:rows (call :wiki-history {:node (:node group)}))))))
                    (is (= :caught-up (drive)))))
                (is (= :waiting (drive)))
                (reset! saved {:activation activation :run run :review review
                               :revision (files/head conn) :ids ids :result result
                               :journal (first pages) :history (call :wiki-history {})})))))))
     ;; A lost acknowledgment for the first review arrives after a second
     ;; batch has been adopted and the host has reopened all stores.
     (open
      (fn [desk _]
        (let [{:keys [activation run review revision ids result journal history]} @saved
              root desk
              call (c/as desk (:owner desk))
              conn ((:file-conn desk) c/memory)]
          (is (= revision (files/head conn)))
          (is (:receipt (decide! desk review "accepted")))
          (is (= :decided (:error (decide! desk review "rejected"))))
          (is (= :waiting (ops/drive-wiki! root desk activation (:clock @(:monitor-service desk)))))
          (is (= history (call :wiki-history {})))
          (is (= ids (:wiki-sources (turn/receipt desk run))))
          (is (= 17 (:charged (turn/receipt desk run))))
          (is (= (- budget 17) (:microdollars (turn/view desk (:owner desk)))))
          (is (= revision (files/head conn)))
          (is (= result (files/source conn "Cases/Atlas.md" revision)))
          (is (= #{"Research.md" journal} (set (files/backlinks conn revision "Cases/Atlas.md")))))))))

(deftest scheduled-wiki-uses-published-neighborhood
  (fixture exercise-wiki-recovery))

(deftest calendar-journal-contract
  (let [midnight (inst-ms #inst "2027-01-01T00:00:00Z")
        [day month year :as paths] (digest/paths c/room (dec midnight))
        source (str (str "simmis:message/" c/room "/") (uuid))
        citation (str "[Source](" source ")")
        batch {:memory c/memory :basis "cut" :posts [{:id "m" :link source}] :journal paths}
        docs {day (str "# Review\n[[Cases/Atlas]] " citation)
              month (str "# December\n[[Journal/" c/room "/2026/12/31]] [[Journal/" c/room "/2026/12/22]]")
              year (str "# Year\n[[Journal/" c/room "/2026/12]]")
              "Cases/Atlas.md" (str "# Atlas\n" citation)}
        assess (fn [docs]
                 (try
                   (maintenance/assess batch [{:memory c/memory :basis "cut"
                                               :notes (for [[path text] docs]
                                                        {:path path :after text
                                                         :before (when (= path month)
                                                                   (str "[[Journal/" c/room "/2026/12/22]]"))})}])
                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
    (is (= [(str "Journal/" c/room "/2026/12/31.md") (str "Journal/" c/room "/2026/12.md") (str "Journal/" c/room "/2026.md")] paths))
    (is (= (str "Journal/" c/room "/2027/01/01.md") (first (digest/paths c/room midnight))))
    (is (= {:cursor 1 :ids ["a"]}
           (maintenance/next-batch {} [{:cursor 1 :id "a" :size 1 :day (digest/day (dec midnight))}
                                       {:cursor 2 :id "b" :size 1 :day (digest/day midnight)}])))
    (is (contains? (assess docs) :answer))
    (doseq [bad [(dissoc docs year)
                 (assoc docs day "[[Cases/Atlas]]")
                 (assoc docs day (str "No subject " citation))
                 (assoc docs year (str "`[[Journal/" c/room "/2026/12]]`"))
                 (assoc docs month (str "[[Journal/" c/room "/2026/12/31]]"))
                 (assoc docs "Journal/other/2026.md" "extra")]]
      (is (= :journal (assess bad)) (keys bad)))))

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

(deftest proposal-thread-revision-and-stack
  (fixture
   (fn [open req]
     (let [actor-call #(c/as % (:owner %))
           path "Notes/Plan.md"
           saved (atom nil)
           write! (fn [host call request prior content]
                    (with-model
                      (fn [{:keys [step results]}]
                        (case step
                          0 (tool-call "read_file" {:path path} 0)
                          1 (do (when prior (is (str/includes? (pr-str results) prior) (pr-str results)))
                                (tool-call "write_file" {:path path :content content} 0))
                          "Ready"))
                      (let [ack (call :ask-model request)
                            run (get-in ack [:receipt :run])]
                        (is run (pr-str ack))
                        (join! host 60000)
                        (is (= ack (call :ask-model request)))
                        (let [r (proposed host run)]
                          (is (= content (get (texts r) path))
                              (pr-str [r (select-keys (get-in @(:state host) [:turns run])
                                                       [:status :reason :review-unavailable])]))
                          r))))
           read! (fn [host row] (c/proposal host (:owner host) (:id row)))]
       (open (fn [host _]
               (let [call (actor-call host)
                     first-cut (write! host call req nil "# Original")
                     comment {:command (uuid) :review (:id first-cut) :text "Please cite sources"}
                     answer (call :post comment)]
                 (is (= answer (call :post comment)))
                 (is (= :conflict (:error (call :post (assoc comment :text "Changed")))))
                 (is (= 1 (count (:turns @(:state host)))))
                 (reset! saved [first-cut (get-in answer [:receipt :thread])]))))
       (open (fn [host _]
               (let [call (actor-call host)
                     [a thread] @saved
                     request #(assoc req :command (uuid) :text "Revise" :review (:id %))
                     b (write! host call (request a) "Original" "# Revised")
                     c (write! host call (assoc (request b) :stack true) "Revised" "# Dependent")
                     conn ((:file-conn host) c/memory)
                     path-main #(files/source conn path (files/head conn))]
                 (testing "a revision is the next version, a change on top is another proposal"
                   (is (= [(:id a) (:branch a) 2] ((juxt :id :branch :version) b)))
                   (is (not= (:id b) (:id c)))
                   (is (= (:id b) (:parent c)))
                   (is (= "# Revised" (get-in c [:changes 0 :before]))))
                 (is (= thread (:thread b)))
                 (is (= ["Ready" "Please cite sources" "Revise" "Ready" "Revise" "Ready"]
                        (mapv :text (:chat (call :workspace {:thread thread})))))
                 (is (= #{(:id b) (:id c)} (set (map :id (c/proposals host (:owner host))))))
                 (with-model (constantly "No further changes")
                   (is (get-in (call :ask-model (request b)) [:receipt :run]))
                   (join! host 60000)
                   (is (= (:tip b) (:tip (read! host b)))))
                 (testing "what somebody has read is decided, nothing newer"
                   (is (= :stale (:error (decide! host a "accepted")))))
                 (testing "the change on top waits for the one below"
                   (is (= :parent (:error (decide! host c "accepted")))))
                 (let [child (write! host call (assoc (request c) :stack true) "Dependent" "# Grandchild")]
                   (is (:receipt (decide! host child "rejected")))
                   (is (= :stale (:error (call :ask-model (request child))))))
                 (is (= "empty" (files/head conn)))
                 (is (:receipt (decide! host b "accepted")))
                 (is (= "# Revised" (path-main)))
                 (is (= :stale (:error (call :ask-model (request a)))))
                 (is (:receipt (decide! host c "accepted")))
                 (is (= "# Dependent" (path-main))))))))))

(deftest a-failed-revision-keeps-the-last-proposal
  (fixture
   (fn [open request]
     (let [path "Broadway/Notes.md"
           saved (atom nil)
           ask! (fn [host call req]
                  (let [ack (call :ask-model req) run (get-in ack [:receipt :run])]
                    (is run (pr-str ack))
                    (join! host)
                    (is (= ack (call :ask-model req)))
                    (turn/receipt host run)))]
       (open
        (fn [host call]
          (with-model (fn [{:keys [step]}]
                        (if (zero? step)
                          (tool-call "write_file" {:path path :content "Three choices."} 0)
                          "Ready for review"))
            (let [run (ask! host call request)
                  proposal (proposed host (:run run))]
              (is (= {path "Three choices."} (texts proposal)))
              (is (= (:trigger run) (:thread proposal)))
              (reset! saved proposal)))
          (let [revision (assoc request :command (uuid) :review (:id @saved) :text "Check the counts")
                calls (atom 0)]
            (c/allow! host 4096)
            (with-model (fn [_]
                          (swap! calls inc)
                          (tool-call "write_file" {:path path :content "Unverified draft."} 1))
              (let [run (ask! host call revision)]
                (is (= 1 @calls))
                (is (= [:failed :credit :discarded 1 true]
                       ((juxt :status :failure :settlement-status :charged :settled?) run)))
                (is (empty? (:reviews run)))
                (is (= 4095 (:microdollars (turn/view host (:owner host)))))))
            (c/allow! host budget))))
       (open
        (fn [host call]
          (let [prior @saved
                conn ((:file-conn host) c/memory)
                current (c/proposal host (:owner host) (:id prior))]
            (is (= (:tip prior) (:tip current)))
            (is (= {path "Three choices."} (texts current)))
            (is (= "empty" (files/head conn)))
            (with-model (fn [{:keys [step results]}]
                          (case step
                            0 (tool-call "read_file" {:path path} 0)
                            1 (do (is (str/includes? (str results) "Three choices."))
                                  (tool-call "write_file" {:path path :content "Two switched. One was new."} 0))
                            "Revised"))
              (let [run (ask! host call (assoc request :command (uuid) :review (:id prior) :text "Try again"))
                    revision (proposed host (:run run))]
                (is (= [(:id prior) (:thread prior) 2] ((juxt :id :thread :version) revision)))
                (is (= :stale (:error (decide! host prior "accepted"))))
                (is (= "empty" (files/head conn)))
                (is (:receipt (decide! host revision "accepted")))
                (is (= "Two switched. One was new." (files/source conn path (files/head conn)))))))))))))

(deftest focused-thread-dispatch
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [post (fn [p] (get-in (call :post (assoc p :command (uuid))) [:receipt :message]))
              root (post {:text "Check EUR prices"})
              reply (post {:reply root :text "Use October"})
              other (post {:text "Unrelated note"})
              request (assoc req :thread root)
              preview #(call :model-context (dissoc % :command))
              context (:context (preview request))]
          (is (= :denied (:error (preview (assoc request :thread reply)))))
          (is (= :denied (:error (preview (assoc request :thread (uuid))))))
          (is (= [root reply other] (:excerpt-ids context)) "the thread, and the room around it")
          (is (= 1 (get-in (call :workspace {}) [:chat 0 :discussion :replies])))
          (with-model
            (fn [{:keys [task]}]
              (is (str/includes? task "Check EUR prices"))
              (is (str/includes? task "Use October"))
              (is (str/includes? task (str "in the thread that starts with message " root)))
              "Checked")
            (is (:receipt (call :ask-model (assoc request :context-digest (:digest context)))))
            (join! host 60000)
            (let [chat (:chat (call :workspace {:thread root}))]
              (is (= ["Use October" "Check draft" "Checked"] (mapv :text chat)))
              (is (every? #(= root (:thread %)) chat))
              (is (= 3 (get-in (call :workspace {}) [:chat 0 :discussion :replies])))))))))))

(deftest room-call-history
  (fixture
   (fn [open _]
     (let [root (atom nil)]
       (open
        (fn [host call]
          (let [join #(ops/call-presence! host c/room % :joined)
                settings {:command (uuid) :room c/room :enabled true :basis 0}]
            (is (nil? (join (uuid))))
            (is (:receipt (call :set-call-default settings)))
            (is (= :stale (:error (call :set-call-default (assoc settings :command (uuid))))))
            (is (= (join (:owner host)) (join (:owner host))))
            (let [card (last (:chat (call :workspace {})))
                  start (get-in card [:call :start])
                  event {:conference "sample" :start (str (java.time.Instant/ofEpochMilli start))
                         :parts ["One" "Two"]}]
              (reset! root (:id card))
              (is (= #{"Owner"} (get-in card [:call :participants])))
              (is (nil? (get-in card [:call :end])))
              (ops/call-presence! host c/room (:owner host) :captions)
              (ops/call-presence! host c/room (:owner host) :finished)
              (dotimes [_ 2] (ops/receive-meeting! host (constantly "sample") event))
              (is (= ["One" "Two"] (mapv :text (filter :reply (:chat (call :workspace {:thread @root}))))))))))
       (open
        (fn [_ call]
          (let [cards (keep :call (:chat (call :workspace {})))]
            (is (= 1 (count cards)))
            (is (every? (first cards) [:end :captioned? :transcript])))))))))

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

(deftest a-draft-hides-the-call-it-is-writing
  (is (= "Let me look." (steps/prose "Let me look.\n<function_calls>\n<invoke name=\"shell\">")))
  (is (= "Let me look." (steps/prose "Let me look.\n<tool_use>{\"name\"")))
  (is (= "Let me look." (steps/prose "Let me look.\n<func")) "before the tag is complete")
  (is (= "2 < 3 and <b>bold</b> stay" (steps/prose "2 < 3 and <b>bold</b> stay")))
  (is (= "" (steps/prose nil) (steps/prose "<invoke name=\"x\">"))))

(deftest an-answer-keeps-the-steps-behind-it
  (c/with-rooms {:peers ["Kim"]}
    (fn [{owner :owner [kim] :peers open :open}]
      (let [agent (uuid) run (atom nil)
            row (fn [call] (some #(when (get-in % [:model-run :steps]) %) (:chat (call :workspace {}))))]
        (open
         (fn [host]
           (let [call (c/as host owner) peer (c/as host kim)
                 notes (get-in (call :create-memory {:command (uuid) :title "Owner's notes"}) [:receipt :id])
                 link #(call :link-memory (merge {:command (uuid) :destination (:room-id host) :memory notes} %))]
             (is (string? notes))
             (is (:receipt (link {:mode "attach" :permission "read"})))
             (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
             (with-model (fn [{:keys [step]}]
                           (case (long step)
                             0 (assoc (tool-call "clojure_eval" {:code "\n(+ 1 2)"} 1) :reasoning "First I add.\nThen I tell.")
                             1 (tool-call "clojure_eval" {:code "(throw (ex-info \"broken\" {}))"} 1)
                             "three"))
               (reset! run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Add"}) [:receipt :run]))
               (join! host))
             (let [{:keys [text model-run]} (row call) [thought sum broken] (:steps model-run)]
               (is (= "three" text) "the steps moved from the question to its answer")
               (is (= [[:thought nil "First I add."] [:call :ok "(+ 1 2)"] [:call :failed "(throw (ex-info \"broken\" {}))"]]
                      (mapv (juxt :kind :status :line) (:steps model-run))))
               (is (every? nat-int? (keep :ms (rest (:steps model-run)))))
               (is (nil? (:failure model-run)))
               (is (= (:steps model-run) (get-in (row peer) [:model-run :steps])) "members see the same")
               (doseq [call [call peer] :let [read-step #(:step (call :run-step {:run @run :step (:id %)}))]]
                 (is (= "First I add.\nThen I tell." (get-in (read-step thought) [:thought :text])))
                 (is (= {:status :ok :clojure? true :input {:text "\n(+ 1 2)" :cut? false} :result {:text "=> 3" :cut? false}}
                        (read-step sum)))
                 (is (re-find #"broken" (get-in (read-step broken) [:result :text]))))
               (is (= :missing (:error (call :run-step {:run @run :step (uuid)}))))
               (is (= :missing (:error (call :run-step {:run (uuid) :step (:id sum)}))))
               (testing "somebody who can no longer read a Memory the work could use sees only that it happened"
                 (is (:receipt (link {:mode "detach"})))
                 (let [seen (:model-run (row peer))]
                   (is (:steps-private? seen))
                   (is (= [[:thought nil] [:call "clojure_eval"] [:call "clojure_eval"]] (mapv (juxt :kind :tool) (:steps seen))))
                   (is (not-any? :line (:steps seen)))
                   (is (= :missing (:error (peer :run-step {:run @run :step (:id sum)})))))
                 (is (= "(+ 1 2)" (:line (second (get-in (row call) [:model-run :steps])))) "the owner still reads it"))))))
        (open
         (fn [host]
           (is (= 3 (count (get-in (row (c/as host owner)) [:model-run :steps]))) "after a restart")))))))

(deftest a-failed-run-says-why
  (c/with-rooms {:peers ["Kim"]}
    (fn [{owner :owner [kim] :peers open :open}]
      (open
       (fn [host]
         (let [call (c/as host owner) agent (uuid)
               ask (fn [respond]
                     (with-model respond
                       (let [run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Go"}) [:receipt :run])]
                         (join! host) run)))
               failure (fn [call run] (some #(when (= run (get-in % [:model-run :run])) (get-in % [:model-run :failure])) (:chat (call :workspace {}))))]
           (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
           (let [run (ask (fn [_] (throw (ex-info "provider said no" {}))))]
             (is (= [:error :error] [(failure call run) (failure (c/as host kim) run)]))
             (is (re-find #"provider said no" (str (:failure-detail (turn/receipt host run)))))
             (is (nil? (:models ((c/as host kim) :workspace {}))) "only the owner sees what was reported"))
           (is (= :too-long (failure call (ask (constantly (apply str (repeat 16001 "a")))))))))))))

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

(deftest concurrent-helpers-can-have-a-larger-opening-hold
  (c/with-rooms {:peers ["Member"]}
    (fn [{:keys [open owner] [member] :peers}]
      (open
       (fn [{:keys [control] :as host}]
         (let [call (c/as host owner)
               agent (uuid)
               request {:agent agent :text "Check the plan" :command (uuid) :helper-reserve 2000000}]
           (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                          :persona "reviewer" :policy "manual"})))
           (is (:receipt (call :set-agent {:command (uuid) :basis 1 :agent agent
                                          :policy "contextual" :route "rehearsal" :ask "room"})))
           (is (= :denied (:error ((c/as host member) :ask-model request))))
           (is (= :invalid (:error (call :ask-model (assoc request :helper-reserve -1)))))
           (is (zero? (allowance/balance control)))
           (doseq [[extra expected] [[0 allowance/reserve] [2000000 7000000] [20000000 budget]]]
             (allowance/open! host nil extra)
             (is (== expected (allowance/balance control)))
             (allowance/settle! host)
             (is (zero? (allowance/balance control)))
             (is (= budget (:available (allowance/funds host)))))))))))

(deftest required-check-feedback-on-request
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [conn ((:file-conn host) c/memory)
              save #(files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                     :path %1 :text %2})
              seen (atom nil)
              propose (fn [request n]
                        (with-model
                          (fn [{:keys [step task system]}]
                            (if (zero? step)
                              (do (reset! seen [task system])
                                  (tool-call "write_file" {:path "src/shop.clj"
                                                          :content (str "(ns shop) (def total " n ")")} 0))
                              "Ready"))
                          (let [run (get-in (call :ask-model request) [:receipt :run])]
                            (join! host)
                            (proposed host run))))]
          (save "test/shop_test.clj" "(ns shop-test (:require [clojure.test :refer [deftest is]] [shop]))
                                      (deftest invoice (is (= 42 shop/total)))")
          ;; The project's policy alone cannot spend the owner's credit.
          (save "simmis-checks.edn" "{:checks {:total {:runner :sci :namespaces [shop-test] :required true}}
                                      :repair {:automatic true :max-attempts 2}}")
          (let [p (propose req 41)]
            (is (= :failed (get-in p [:merge :results 0 :status])))
            (is (= 1 (count (:turns @(:state host)))))
            (is (str/includes? (second @seen) "SPEC.md"))
            (let [next-version (propose (assoc req :command (uuid) :review (:id p) :text "Fix the total") 42)]
              (is (str/includes? (first @seen) "expected: (= 42 shop/total)"))
              (is (= (:id p) (:id next-version)))
              (is (= :passed (get-in next-version [:merge :results 0 :status])))))))))))

(deftest bounded-automatic-repair
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [conn ((:file-conn host) c/memory)
              save #(files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                     :path %1 :text %2})
              seen (atom [])]
          (save "test/shop_test.clj" "(ns shop-test (:require [clojure.test :refer [deftest is]] [shop]))
                                      (deftest invoice (is (= 42 shop/total)))")
          (save "simmis-checks.edn" "{:checks {:total {:runner :sci :namespaces [shop-test] :required true}}
                                      :repair {:automatic true :max-attempts 1}}")
          (with-model
            (fn [{:keys [step task]}]
              (if (zero? step)
                (let [n (count (swap! seen conj task))]
                  (tool-call "write_file" {:path "src/shop.clj" :content (str "(ns shop) (def total " n ")")} 0))
                "Ready"))
            (let [run (get-in (call :ask-model (assoc req :repair 2)) [:receipt :run])]
              (dotimes [_ 3] (join! host))
              (is (= 2 (count @seen)))
              (is (str/includes? (str (second @seen)) "expected: (= 42 shop/total)"))
              (let [p (proposed host run)]
                (is (= 2 (:version p)))
                (is (= :open (:status p)))
                (is (= :failed (get-in p [:merge :failure :status]))))))))))))
