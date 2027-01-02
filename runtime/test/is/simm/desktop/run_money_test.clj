(ns is.simm.desktop.run-money-test
  "Which model a Run uses, and what it may spend."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.resource :as resource]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.credit :as credit]
            [is.simm.rooms.journal :as journal]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.scripted :refer [uuid with-model tool-call budget fixture join!]]))

(deftest paid-admission-recovery
  (doseq [cut [:held :before-room :after-room]]
    (testing (name cut)
      (fixture
       (fn [open request]
         (let [pay-in resource/pay-in!
               hold credit/hold!
               calls (atom 0)
               admitted (atom nil)
               lost #(throw (java.io.IOException. "lost acknowledgment"))]
           (with-model (fn [_] (swap! calls inc) "done")
             (do
               (open
                (fn [{:keys [state control delivery conn] :as host} call]
                  (let [before @state
                        tx (:max-tx @conn)]
                    (with-redefs [credit/hold! (fn [& args]
                                                 (let [amount (apply hold args)]
                                                   (if (= cut :held) (lost) amount)))
                                  resource/pay-in! (fn [room spec entry]
                                                     (when (= cut :after-room) (pay-in room spec entry))
                                                     (lost))]
                      (is (= :unavailable (:error (call :ask-model request)))))
                    (is @(:closed? delivery))
                    (is (= :denied (:error (call :ask-model (assoc request :command (uuid))))))
                    (is (= before @state))
                    (is (nil? @(:active (:models host))))
                    (is (= (- budget allowance/reserve) (:available (allowance/funds host))))
                    (let [row (some #(when (= (:command request) (:command %)) %) (journal/events host))]
                      (reset! admitted (:run row))
                      (if (= cut :after-room)
                        (do
                          (is (= (inc tx) (:max-tx @conn)))
                          (is (uuid? (:opening-hold row)))
                          (is (nil? (journal/check-payment! host row)))
                          (is (thrown? Exception (journal/check-payment! host (assoc row :opening-hold (random-uuid)))))
                          (is (== allowance/reserve (allowance/balance control))))
                        (do (is (nil? row)) (is (zero? (allowance/balance control)))))))))
               (open
                (fn [{:keys [control] :as host} call]
                  (is (= budget (:available (allowance/funds host))))
                  (is (zero? (allowance/balance control)))
                  (if (= cut :after-room)
                    (do
                      (is (string? @admitted))
                      (is (= :interrupted (:status (turn/receipt host @admitted))))
                      (is (= @admitted (get-in (call :ask-model request) [:receipt :run])))
                      (is (= :conflict (:error (call :ask-model (assoc request :text "other"))))))
                    (is (= {:recorded false} (call :receipt (select-keys request [:command])))))
                  (is (zero? @calls))))))))))))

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
              (if (str/ends-with? (or task "") "compute")
                (let [n (swap! steps inc)]
                  (if (<= n 3)
                    (tool-call "clojure_eval" {:code (str "(+ 40 " n ")")} 1)
                    {:content "done" :usage {:input-tokens 0 :output-tokens 2}}))
                {:content "First tool returned 41." :usage {:input-tokens 0 :output-tokens 7}}))
            (open
              (fn [host call]
                (is (:receipt (call :set-agent {:agent agent :basis 1 :command session
                                                :route "rehearsal" :policy "contextual"})))
                (doseq [[summaries? n cost] [[true 5 12] [false 4 5]]]
                  (when-not summaries?
                    (is (:receipt (call :set-agent {:agent agent :basis (:agent-version (call :workspace {}))
                                                    :policy "contextual" :command (uuid) :compact false}))))
                  (reset! calls [])
                  (reset! steps 0)
                  (let [before (:microdollars (turn/view host (:owner host)))
                        ask (assoc request :command (uuid) :text "compute" :direct session)
                        id (get-in (call :ask-model ask) [:receipt :run])]
                    (join! host 30000)
                    (let [row (turn/receipt host id)]
                      (is (= :completed (:status row)))
                      (is (= summaries? (get-in row [:context :compact?])))
                      (is (= (repeat n "scripted/rehearsal") @calls))
                      (is (= cost (:charged row)))
                      (is (:settled? row))
                      (is (= (- before cost) (:microdollars (turn/view host (:owner host))))))))))))))))

(deftest the-room-pays-for-the-coordinator-and-its-helpers
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [code "(do (require '[dvergr.agent :as a])
                        (let [team (a/make-agent (a/roster)
                                     {:id :reader :tools #{} :sandbox #{}
                                      :model-policy {:provider :is.simm.desktop.scripted/scripted
                                                     :model \"scripted/rehearsal\"}
                                      :program {:kind :llm :max-model-steps 1}})]
                          (:run/status @(a/result (a/hire! team :reader
                                         {:task \"read\" :resources {\"microUSD\" 1000000M}
                                          :settlement :discard})))))"]
          (with-model
            (fn [{:keys [task step]}]
              (cond
                (= task "read") {:content "read" :usage {:input-tokens 0 :output-tokens 7}}
                (zero? step) (tool-call "clojure_eval" {:code code} 2)
                :else {:content "done" :usage {:input-tokens 0 :output-tokens 3}}))
            (let [id (get-in (call :ask-model request) [:receipt :run])]
              (join! host)
              (let [row (turn/receipt host id)
                    view (turn/view host (:owner host))]
                (is (= :completed (:status row)))
                (is (:settled? row))
                (is (= 5 (:charged row)))
                (is (= 12 (get-in row [:accounting :family-charged])))
                (is (= 12 (get-in view [:runs 0 :accounting :family-charged])))
                (is (= (- budget 12) (:microdollars view))))))))))))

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
             (let [args (cond-> (assoc (dissoc request :helper-reserve) :command (uuid))
                          (pos? extra) (assoc :helper-reserve extra))
                   run (get-in (call :ask-model args) [:receipt :run])
                   hold (get-in @(:state host) [:turns run :opening-hold])]
               (join! host)
               (is (uuid? hold))
               (is (= (bigdec expected)
                      (some #(when (= hold (:id %)) (get-in % [:resources resource/microdollars]))
                            (resource/top-ups control)))))
             (is (zero? (allowance/balance control)))
             (is (= budget (:available (allowance/funds host)))))))))))

(deftest a-refused-hold-keeps-the-room-open
  (fixture
   (fn [open request]
     (open
      (fn [{:keys [state control organization room-id delivery] :as host} call]
        (let [reserve! credit/hold!
              before @state
              room (parse-uuid room-id)
              person (access/id (access/owner host))
              race! (fn [f]
                      (let [competing (random-uuid)]
                        ;; Between the quote and the write another room takes the rest.
                        (with-redefs [credit/hold!
                                      (fn [conn req]
                                        (reserve! conn {:id competing :room (random-uuid) :person person :most budget})
                                        (reserve! conn req))]
                          (f))
                        (is (zero? (:available (allowance/funds host))))
                        (credit/settle! organization competing 0)))]
          (race! #(is (= :no-credit (:error (call :ask-model request)))))
          (is (not @(:closed? delivery)))
          (is (= before @state))
          (is (empty? (credit/open-holds @organization room)))
          (is (zero? (allowance/balance control)))
          (testing "a refused refill leaves the original payment alone"
            (let [id (random-uuid)]
              (reserve! organization {:id id :room room :person person :most 100})
              (resource/pay-in! control {:id id :who "Owner" :why "Test refill" :microdollars 100})
              (race! #(allowance/refill! host nil))
              (is (== 100 (allowance/balance control)))
              (is (= [id] (mapv :id (credit/open-holds @organization room))))
              (allowance/settle! host)))
          (is (= budget (:available (allowance/funds host))))
          (with-model (constantly "done")
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (is (string? run))
              (join! host)
              (is (= :completed (:status (turn/receipt host run))))))))))))
