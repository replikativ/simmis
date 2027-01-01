(ns is.simm.desktop.runs-test
  "What becomes of a Run: how it starts, ends, is steered and recovers."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.program :as program]
            [dvergr.agent.run :as native-run]
            [dvergr.agent.workspace :as ws]
            [dvergr.chat.agent :as harness]
            [dvergr.discourse :as d]
            [dvergr.resource :as resource]
            [dvergr.rooms.completion :as completion]
            [dvergr.room.operation :as operation]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.incident :as incident]
            [is.simm.desktop.model-context :as context]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.rehearsal :as rehearsal]
            [is.simm.desktop.run-family :as family]
            [is.simm.desktop.scripted :refer [uuid with-model tool-call budget fixture join! native texts decide!]]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.steps :as steps]
            [is.simm.room-query :as room-query]
            [is.simm.rooms.journal :as journal]
            [jsonista.core :as json]
            [org.replikativ.spindel.core :as sp]
            [taoensso.trove :as trove]))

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
          (is (true? (get-in preview [:context :compact?])) "one-off model request")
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

(deftest recover-the-run-id-from-its-command
  (c/with-rooms {:peers ["Kim"]}
    (fn [{:keys [owner open] [kim] :peers}]
      (let [agent (uuid) command (uuid) lookup {:command command}
            saved (atom nil)]
        (open
         (fn [host]
           (let [call (c/as host owner)]
             (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada"
                                             :handle "ada" :persona "reviewer" :policy "manual"})))
             (is (= {:recorded true} (call :receipt {:command agent})))
             (is (= {:recorded false} (call :receipt lookup)))
             (reset! saved (get-in (call :ask-model {:command command :agent agent
                                                     :route "rehearsal" :text "Check draft"}) [:receipt :run]))
             (is (string? @saved))
             (join! host))))
        (open
         (fn [host]
           (let [before @(:state host)]
             (is (= {:recorded false} ((c/as host kim) :receipt lookup)))
             (is (= {:recorded true :run @saved} ((c/as host owner) :receipt lookup)))
             (is (= before @(:state host))))))))))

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

(deftest transfer-before-native-registration
  (c/with-rooms {:peers ["Kim"]}
    (fn [{:keys [owner open] [kim] :peers}]
      (open
       (fn [host]
         (let [agent (uuid) command (uuid) call (c/as host owner)
               before (promise) proceed (promise) events (atom [])
               hire program/hire-prepared-in! spawn d/spawn-run-in!
               request {:command command :agent agent :route "rehearsal" :text "Check draft"}]
           (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada"
                                           :handle "ada" :persona "reviewer" :policy "manual"})))
           (with-model (fn [_] (swap! events conj :provider) "late")
             (with-redefs [program/hire-prepared-in!
                           (fn [& args]
                             (deliver before true)
                             (when (deref proceed 30000 false) (apply hire args)))
                           d/spawn-run-in! (fn [& args] (swap! events conj :spawn) (apply spawn args))]
               (let [id (get-in (call :ask-model request) [:receipt :run])
                     worker (get @(:workers (:models host)) id)]
                 (try
                   (is (true? (deref before 30000 false)))
                   (c/do! host owner :transfer {:room c/room :person kim})
                   (c/do! host kim :transfer {:room c/room :person owner})
                   (finally
                     (deliver proceed true)
                     (is (not= :timeout (deref worker 60000 :timeout)))))
                 (is (= [:cancelled true 0] ((juxt :status :settled? :charged) (turn/receipt host id))))
                 (is (= :cancelled (:run/status (native host id))))
                 (is (empty? (ws/workspaces (:control host))))
                 (is (= id (get-in (call :ask-model request) [:receipt :run])))
                 (is (empty? @events)))))))))))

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

(deftest close-joins-the-follow-up-after-the-admission-slot-clears
  (fixture
   (fn [open request]
     (open
      (fn [{:keys [models] :as host} call]
        (let [entered (promise) proceed (promise) waiting (promise)
              follow! (fn [& _] (deliver entered true) (deref proceed 30000 false))]
          (with-redefs [ops/do-allowed! follow!]
            (let [id (get-in (call :ask-model request) [:receipt :run])]
              (is (true? (deref entered 30000 false)))
              (is (nil? @(:active models)))
              (let [worker (get @(:workers models) id)
                    wait! completion/wait!]
                (is (some? worker))
                (with-redefs [completion/wait! (fn [job]
                                                 (when (identical? worker job) (deliver waiting true))
                                                 (wait! job))]
                  (let [closing (future (turn/close! host) :closed)]
                    (try
                      (is (true? (deref waiting 5000 false)))
                      (is (not (realized? closing)))
                      (finally (deliver proceed true)))
                    (is (= :closed (deref closing 30000 :timeout)))
                    (is (empty? @(:workers models))))))))))))))

(deftest crash-cuts
  (fixture
   (fn [open request]
     (let [lost (uuid) post! d/post!]
       (open
        (fn [host call]
          (with-redefs [d/post! (fn [room m]
                                  (if (= :team (:to m)) (throw (ex-info "before reply" {})) (post! room m)))]
            (is (:receipt (call :ask-model request)))
            (try (join! host) (catch java.util.concurrent.ExecutionException _ nil)))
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
                (try (join! host) (catch java.util.concurrent.ExecutionException _ nil))
                (is (:blocked? (turn/view host (:owner host))))
                (is (= :busy (:error (call :ask-model (assoc request :command (uuid)))))))))
           (open
            (fn [host call]
              (let [receipt (turn/receipt host (get-in @ack [:receipt :run]))]
                (is (= {:recorded true :run (get-in @ack [:receipt :run])}
                       (call :receipt (select-keys request [:command]))))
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
    (is (= {:title "Prices"} (:suggestion (outcome {:run/value "done"} {:title "Prices"}))))
    (is (:silent? (outcome {:run/value ""} nil)) "a silent Run's value is empty")
    (is (= :failed (:status (outcome {:run/value (apply str (repeat 16001 "x"))} nil))))
    (is (= :cancelled (:status (outcome {:run/status :cancelled} nil))))
    (is (= :dropped (:edits (outcome {:run/value "a" :run/settlement-status :review} nil))))))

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
    (with-redefs [harness/turn-window (constantly exact)]
      (let [narrow (context/prepare host (assoc req :continue-from "1"))]
        (is (:trimmed? narrow))
        (is (= [] (:history narrow)))
        (is (= ["system" "user"] (map :role (context/messages host narrow))))))
    (with-redefs [harness/turn-window (constantly (dec exact))]
      (is (thrown? Exception (context/prepare host req))))))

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

(deftest summaries-can-be-disabled-without-starting-a-new-conversation
  (fixture
   (fn [open {:keys [agent] :as request}]
     (let [session (uuid)
           direct (assoc (dissoc request :command) :direct session)
           preview (fn [call req] (:context (call :model-context req)))]
       (open
        (fn [_ call]
          (is (:receipt (call :set-agent {:agent agent :basis 1 :command session
                                          :policy "contextual" :route "rehearsal"})))
          (let [before (preview call direct)]
            (is (true? (:compact? before)))
            (is (:receipt (call :set-agent {:agent agent :basis (:agent-version (call :workspace {}))
                                            :command (uuid) :policy "contextual" :compact false})))
            (is (false? (:compact? (preview call direct))))
            (is (= :stale (:error (call :ask-model (assoc direct :command (uuid) :context-digest (:digest before)))))))))
       (open
        (fn [_ call]
          (is (false? (:compact? (preview call direct))) "the opt-out survives reopening")
          (is (false? (:compact? (preview call (dissoc request :command)))) "also for an explicit route")
          (is (:receipt (call :set-agent {:agent agent :basis (:agent-version (call :workspace {}))
                                          :command (uuid) :policy "contextual" :compact true})))
          (is (true? (:compact? (preview call direct))))))))))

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
          (is (true? (:compact? context)))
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

(deftest helper-failures-use-only-known-reasons
  (let [root (random-uuid) child (random-uuid) nested (random-uuid)
        row {:run/room :here :run/status :failed :run/error "private detail" :run/actor :worker}
        inspect (fn [reason status]
                  (with-redefs [native-run/runs
                                (fn [_ _]
                                  [{:run/id root :run/room :here}
                                   (assoc row :run/id child :run/parent root :run/reason :resource-allocation-failed)
                                   (assoc row :run/id nested :run/parent child :run/reason reason :run/status status)])]
                    (let [tree (family/inspect {:id :here} (str root))]
                      (is (not (str/includes? (pr-str tree) "private")))
                      (first (:children tree)))))
        first-child (inspect :runtime-initialization-failed :failed)]
    (is (= :resource-allocation-failed (:failure first-child)))
    (is (str/includes? (:failure-detail first-child) "grant"))
    (is (= :runtime-initialization-failed (get-in first-child [:children 0 :failure])))
    (is (str/includes? (get-in first-child [:children 0 :failure-detail]) "model session"))
    (doseq [[reason status] [[:private :failed] [{:private true} :failed] [:program-error :completed]]]
      (is (empty? (select-keys (first (:children (inspect reason status))) [:failure :failure-detail]))))))

(deftest helper-events-invalidate-only-the-active-family
  (let [root (random-uuid) child (random-uuid) grandchild (random-uuid)
        world (sp/world) listener (atom nil) seen (atom 0) failures (atom [])
        entered (promise) proceed (promise) second-wake (promise) finish (promise)
        notify! (fn []
                  (case (swap! seen inc)
                    1 (do (deliver entered true)
                          (deref proceed 5000 false)
                          (throw (ex-info "one failed refresh" {})))
                    2 (do (deliver second-wake true) (deref finish 5000 false))
                    nil))
        event (fn [type room id parent]
                ((second @listener) {:type type :run {:run/id id :run/room room :run/parent parent}}))]
    (try
      (with-redefs [native-run/watch-runs! (fn [key f] (reset! listener [key f]))
                    native-run/unwatch-runs! (fn [key] (is (= key (first @listener))) (reset! listener nil))
                    incident/report! (fn [phase id _] (swap! failures conj [phase id]))]
        (is (thrown-with-msg? Exception #"interrupted"
              (family/during! {:id :here :ctx world} (str root) notify!
                (fn []
                  (is (nil? (event :run/started :elsewhere child root)))
                  (is (nil? (event :run/started :here child (random-uuid))))
                  (event :run/started :here child root)
                  (is (true? (deref entered 5000 false)))
                  (event :run/started :here (random-uuid) root)
                  (event :run/started :here grandchild child)
                  (dotimes [_ 1000] (event :run/finished :here (random-uuid) grandchild))
                  (is (= 1 @seen))
                  (deliver proceed true)
                  (is (true? (deref second-wake 5000 false)))
                  ;; This edge was learned while a wake was already pending.
                  (event :run/finished :here (random-uuid) grandchild)
                  (deliver finish true)
                  (throw (ex-info "interrupted" {}))))))
        (is (nil? @listener))
        (is (= [[:notify (str root)]] @failures))
        (is (= 3 @seen)))
      (finally (deliver proceed true) (deliver finish true) (sp/release-world! world)))))

(deftest helper-wake-after-refusal-and-world-release
  (let [world (sp/world) listener (atom nil) root (random-uuid)
        enqueue! sp/send-world! attempts (atom 0) notified (promise)
        send! (fn [] (@listener {:type :run/started
                                 :run {:run/id (random-uuid) :run/room :here :run/parent root}}))]
    (try
      (with-redefs [native-run/watch-runs! (fn [_ f] (reset! listener f))
                    native-run/unwatch-runs! (fn [_] (reset! listener nil))
                    sp/send-world! (fn [w f]
                                     (if (= 1 (swap! attempts inc))
                                       (throw (ex-info "refused" {}))
                                       (enqueue! w f)))]
        (is (= :result
               (family/during! {:id :here :ctx world} (str root) #(deliver notified true)
                 (fn []
                   (is (thrown-with-msg? Exception #"refused" (send!)))
                   (let [other (sp/world)]
                     (try
                       (sp/value (sp/with-world other (sp/task (send!))) 5000 :timeout)
                       (is (true? (deref notified 5000 false)))
                       (finally (sp/release-world! other))))
                   (sp/release-world! world)
                   (is (true? (sp/await-complete world 5000 false)))
                   :result))))
        (is (nil? @listener)))
      (finally (when-not (sp/released? world) (sp/release-world! world))))))

(deftest failed-boundaries-preserve-the-error-without-logging-its-contents
  (let [id (uuid)
        failure (ex-info "private provider message" {:reason :private :token "private value"})
        fail (fn [& _] (throw failure))
        turn {:run id :status :completed :response (uuid)}
        host {:state (atom {:turns {id turn}})}
        events (atom [])
        result! #(#'turn/result! host id {})
        publish! #(#'turn/publish! host turn)]
    (binding [trove/*log-fn* (fn [_ _ level kind event]
                               (swap! events conj [level kind @event]))]
      (with-redefs-fn {#'turn/entitled? (constantly true) #'turn/request! (constantly {})
                       #'d/messages (constantly []) #'turn/reconcile (constantly {})
                       #'d/reply (constantly {}) #'speaker/ensure-post! (constantly {})}
        (fn []
          (doseq [[f op stage] [[result! #'d/messages :evidence]
                                [result! #'turn/reconcile :receipt]
                                [result! #'journal/record! :record-result]
                                [publish! #'turn/entitled? :publish]
                                [publish! #'turn/request! :request]
                                [publish! #'d/reply :reply]
                                [publish! #'speaker/ensure-post! :post]
                                [publish! #'journal/record! :acknowledge]]]
            (testing (name stage)
              (reset! events [])
              (with-redefs-fn {op fail}
                #(is (identical? failure (try (f) (catch Throwable t t)))))
              (is (= [[:warn ::incident/failure {:run (parse-uuid id) :stage stage :reason :unknown
                                                 :exception "clojure.lang.ExceptionInfo"}]]
                     (mapv (fn [[level event data]] [level event (:data data)]) @events)))
              (is (not (str/includes? (pr-str @events) "private"))))))))))

(deftest lost-publication-acknowledgement-replays-neither-hire-nor-post
  (fixture
   (fn [open request]
     (let [calls (atom 0) failures (atom []) record! journal/record!
           lost (java.io.IOException. "after insertion")]
       (with-model (fn [_] (swap! calls inc) {:content "answer" :usage {:input-tokens 0 :output-tokens 300}})
         (do
           (open
            (fn [host call]
              (with-redefs [incident/report! (fn [stage run _] (swap! failures conj [stage run]))
                            journal/record! (fn [desk project row]
                                              (if (= :model-published (:op row))
                                                (throw lost)
                                                (record! desk project row)))]
                (let [id (get-in (call :ask-model request) [:receipt :run])]
                  (when-let [worker (get @(:workers (:models host)) id)]
                    (is (identical? lost (try (deref worker 60000 :timeout)
                                              (catch java.util.concurrent.ExecutionException e (.getCause e))))))
                  (is (= [[:acknowledge id]] @failures))
                  (is (:blocked? (turn/view host (:owner host))))
                  (is (= 2 (count (:chat (call :workspace {})))))))))
           (open
            (fn [host call]
              (is (:receipt (call :ask-model request)))
              (is (= 1 @calls))
              (is (= 2 (count (:chat (call :workspace {})))))
              (is (= (- budget 300) (:microdollars (turn/view host (:owner host)))))))))))))

(deftest program-transfer-failures-respect-the-hire-boundary
  (doseq [[op stage status calls blocked?] [[#'programs/go-on! :restore :failed 0 false]
                                           [#'programs/hand-over! :handover :interrupted 1 true]]]
    (testing (name stage)
      (fixture
       (fn [open request]
         (let [started (atom 0) errors (atom [])]
           (with-model (fn [_] (swap! started inc) "done")
             (open
              (fn [host call]
                (with-redefs-fn {op (fn [& _] (throw (java.io.IOException. "transfer")))
                                 #'incident/report! (fn [step run _] (swap! errors conj [step run]))}
                  (fn []
                    (let [id (get-in (call :ask-model request) [:receipt :run])]
                      (join! host)
                      (is (= [[stage id]] @errors))
                      (is (= calls @started))
                      (is (= status (:status (turn/receipt host id))))
                      (is (= blocked? (boolean (:blocked? (turn/view host (:owner host))))))))))))))))))

(deftest repeated-evaluation-failure-reports-on-transition
  (let [id (uuid) incidents (atom []) results (atom [])
        host {:state (atom {}) :notify! (fn [])
              :measure! (fn [_] (throw (java.io.IOException. "evaluation")))}]
    (with-redefs [incident/report! (fn [stage run _] (swap! incidents conj [stage run]))
                  journal/record! (fn [_ _ row] (swap! results conj (:result row)))]
      (let [result (turn/record-measurement! host {:run id})]
        (is (= {:phase :check-failed} result))
        (is (= result (turn/record-measurement! host {:run id :measurement result})))
        (is (= [result] @results))
        (is (= [[:evaluate id]] @incidents))))))
