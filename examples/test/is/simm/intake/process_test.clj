(ns is.simm.intake.process-test
  (:require [clojure.test :as t :refer [deftest is]]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.effects :as effects]
            [hasch.core :as hasch]
            [dvergr.resource :as r]
            [dvergr.room.ownership :as own]
            [dvergr.room.commit :as commit]
            [dvergr.room.program :as program]
            [dvergr.resource.lifecycle :as lifecycle]
            [is.simm.intake.host :as host]
            [is.simm.intake.process :as p]
            [is.simm.intake.inference :as smc]
            [is.simm.rooms.journal :as journal]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.search-test :as fixture]
            [org.replikativ.spindel.core :as sp]))

(def workflow #uuid "89a49a7c-2853-4a9c-b916-ce224782c221")
(def a #uuid "1d622dd5-855e-4838-b28e-6f96a72ea0e1")
(def b #uuid "1d622dd5-855e-4838-b28e-6f96a72ea0e2")
(def c #uuid "1d622dd5-855e-4838-b28e-6f96a72ea0e3")
(defn enquiry [n]
  {:id (java.util.UUID. 10 n) :name "Example" :contact "test@example.invalid"
   :summary "A synthetic consultation request."})

(defn- options [room run handler]
  {:control room :run run :workflow workflow :route :local :revision :stub-v1
   :handler handler :authorized? (fn [actor _ _] (= actor :reviewer))})

(defn- with-grant [room n body]
  (let [id (random-uuid)
        msg (d/message :manager :_runs "Intake worker" nil {:role :user})]
    (d/post! room msg)
    (run/start! room :manager msg nil {:id id})
    (try
      (r/allocate-run! room id nil {host/unit (bigdec n)})
      (body id)
      (finally
        (run/finish! id :completed)
        (lifecycle/close-wallet! room (r/run-wallet-id id))
        (is (= :sealed (:state (lifecycle/await-closed! room (r/run-wallet-id id) 10000))))))))

(defn- fund! [room n]
  (r/install-unit! room {:symbol host/unit :precision 0})
  (r/mint! room {:id (random-uuid) :resources {host/unit (bigdec n)}}))

(defn- assess-only! [desk request]
  ;; Interrupt delivery after the real host effect and before the cursor commit.
  (let [world (sp/world)]
    (try
      (host/bind-world! world {:local (:endpoint desk)})
      (binding [host/*preference* :local] (host/once world request))
      (finally (host/close! world)))))

(defn- seed! [archive room]
  (fund! room 4)
  (with-grant room 4
    (fn [run]
      (let [calls (atom [])
            handler (fn [req plan]
                      (swap! calls conj (:id req))
                      (host/stub req plan))
            desk (p/open! (options room run handler))]
        (try
          (p/submit! desk a (dissoc (enquiry 1) :contact))
          (p/step! desk)
          (is (= :clarify (get-in @(:view desk) [:cases a :status])))
          (is (thrown? Exception (p/decide! desk :reviewer a (:id (enquiry 1)) :approved)))
          (p/submit! desk a (enquiry 2))
          (p/submit! desk b (enquiry 3))
          (p/submit! desk c (enquiry 4))
          (assess-only! desk (enquiry 2))
          (is (thrown-with-msg? Exception #"unadmitted" (assess-only! desk (enquiry 3))))
          (is (= :saved (:outcome (p/pending desk))))
          (is (= 1 (:cursor @(:view desk))))
          (is (= 2 (count @calls)))
          (is (= {host/unit 2M} (r/run-balance room run)))
          ;; Simulate death after the archive commit and before control completion.
          (with-redefs-fn {#'commit/finish (fn [& _] (throw (ex-info "control offline" {})))}
            #(is (thrown-with-msg? Exception #"control offline" (p/capture! desk archive {}))))
          (is (= 1 (count (:nodes (history/graph archive)))))
          (finally
            ;; Join local work but leave the crashed generation in the file.
            (with-redefs [journal/release! (constantly nil)] (p/close! desk))))))))

(defn- interrupt! [archive room]
  (is (= {host/unit 2M} (r/balance room)))
  (with-grant room 2
    (fn [run]
      (let [calls (atom [])
            opts (options room run (fn [req plan]
                                     (swap! calls conj (:id req))
                                     (when (= req (enquiry 3)) (throw (ex-info "lost" {})))
                                     (host/stub req plan)))
            conn (get-in room [:store :conn])
            entry (commit/pending @conn workflow)
            replace-opts (assoc opts :replace (get-in entry [:ticket :generation]))
            _ (is (thrown-with-msg? Exception #"busy" (p/open! replace-opts)))
            receipt (commit/reconcile! conn archive entry)
            desk (p/open! replace-opts)]
        (try
          (is (= :committed (:status receipt)))
          (is (= (:result receipt) (p/capture! desk archive {} (get-in entry [:intent :command]))))
          (is (= 1 (count (:nodes (history/graph archive)))))
          (is (= :saved (:outcome (p/pending desk))))
          (p/step! desk)
          (is (empty? @calls))
          (is (= {host/unit 2M} (r/run-balance room run)))
          (is (thrown? Exception (p/decide! desk :reviewer a (:id (enquiry 1)) :approved)))
          (is (thrown? Exception (p/decide! desk :stranger a (:id (enquiry 2)) :approved)))
          (p/decide! desk :reviewer a (:id (enquiry 2)) :approved)
          (is (thrown? Exception (p/decide! desk :reviewer a (:id (enquiry 2)) :rejected)))
          (is (thrown-with-msg? Exception #"lost" (p/step! desk)))
          (is (= [(:id (enquiry 3))] @calls))
          (finally (p/close! desk)))))))

(defn- recover! [archive room]
  (is (= {host/unit 1M} (r/balance room)))
  (with-grant room 1
    (fn [run]
      (let [calls (atom [])
            opts (options room run (fn [req plan] (swap! calls conj (:id req)) (host/stub req plan)))
            desk (p/open! opts)]
        (try
          (is (= :uncertain (:outcome (p/pending desk))))
          (is (thrown-with-msg? Exception #"uncertain" (p/step! desk)))
          (is (thrown? Exception (p/abandon! desk :stranger b (:id (enquiry 3)))))
          (p/abandon! desk :reviewer b (:id (enquiry 3)))
          (is (= :pending (:outcome (p/pending desk))))
          (p/step! desk)
          (is (= [(:id (enquiry 4))] @calls))
          (is (empty? (r/run-balance room run)))
          (p/decide! desk :reviewer c (:id (enquiry 4)) :rejected)
          (is (nil? (p/step! desk)))
          (let [before (first (:nodes (history/graph archive)))
                after (p/capture! desk archive {:revision (:id before)})]
            (is (= 4 (get-in (history/read-cut archive (:id after)) [:intake :projection :cursor]))))
          (finally (p/close! desk)))
        (is (thrown? Exception (p/open! (assoc opts :revision :stub-v2))))
        (let [reopened (p/open! opts)]
          (try
            (is (nil? (p/pending reopened)))
            (is (= [:approved :abandoned :rejected]
                   (mapv #(get-in @(:view reopened) [:cases % :status]) [a b c])))
            (is (= :duplicate (p/submit! reopened a (enquiry 2))))
            (is (thrown? Exception (p/submit! reopened a (assoc (enquiry 2) :name "Changed"))))
            (is (thrown? Exception (p/submit! reopened a (assoc (enquiry 5) :run run))))
            (finally (p/close! reopened))))))))

(defn exercise [phase path]
  (fixture/with-stores path (if (#{"interrupt" "restore"} phase) :restore :install)
    (fn [archive room _]
      (when (#{"seed" "all"} phase) (seed! archive room))
      (when (#{"interrupt" "all"} phase) (interrupt! archive room))
      (when (#{"restore" "all"} phase) (recover! archive room)))))

(deftest durable-intake (exercise "all" nil))

(defn -main [phase path]
  (binding [t/*report-counters* (ref t/*initial-report-counters*)]
    (exercise phase path)
    (println phase @t/*report-counters*)
    (System/exit (if (t/successful? @t/*report-counters*) 0 1))))

(deftest live-correction
  (fixture/with-stores nil :install
    (fn [_ room _]
      (fund! room 2)
      (with-grant room 2
        (fn [run]
          (let [entered (promise)
                resume (promise)
                completed (promise)
                handler (fn [req plan]
                          (when (= req (enquiry 1))
                            (deliver entered true)
                            (deref resume 10000 nil))
                          (host/stub req plan))
                opts (options room run handler)
                desk (p/open! opts)
                unsubscribe (sp/observe! (:view desk)
                              (fn [v error?]
                                (when (and (not error?) (= 2 (:cursor v)))
                                  (deliver completed v))))
                service (p/start! desk)]
            (try
              (is (thrown-with-msg? Exception #"already-open" (p/open! opts)))
              (is (= :accepted (p/submit! desk a (enquiry 1))))
              (is (= true (deref entered 10000 nil)))
              (is (= :accepted (p/submit! desk a (dissoc (enquiry 2) :contact))))
              (is (= :pending (get-in @(:view desk) [:cases a :status])))
              (let [stream @(get-in desk [:delivery :worker])
                    _ (deliver resume true)
                    v (deref completed 10000 nil)]
                (is (identical? stream @(get-in desk [:delivery :worker])))
                (is (= :clarify (get-in v [:cases a :status])))
                (is (= (:id (enquiry 2)) (get-in v [:cases a :revision])))
                (is (= [:open :submit :submit :result :result] (mapv :op (p/journal desk)))))
              (is (empty? (r/run-balance room run)))
              (is (not (realized? service)))
              (finally (deliver resume true) (unsubscribe) (p/close! desk)))
            (is (nil? (deref service 10000 :timeout)))))))))

(deftest closing-a-busy-service-retains-ownership-until-native-exit
  (fixture/with-stores nil :install
    (fn [_ room _]
      (fund! room 2)
      (with-grant room 2
        (fn [run]
          (let [entered (promise) interrupted (promise) release (promise)
                handler (fn [request plan]
                          (deliver entered true)
                          (loop []
                            (when-not (try (deref release 15000 true)
                                           (catch InterruptedException _ (deliver interrupted true) false))
                              (recur)))
                          (host/stub request plan))
                opts (options room run handler)
                desk (p/open! opts)
                done (p/start! desk)]
            (try
              (is (thrown-with-msg? Exception #"already-serving" (p/start! desk)))
              (p/submit! desk a (enquiry 1))
              (is (true? (deref entered 10000 false)))
              (p/await-revision! desk a (:id (enquiry 1)) 1)
              (is (= :pending (get-in @(:view desk) [:cases a :status])))
              (let [closing (future
                              (.interrupt (Thread/currentThread))
                              (p/close! desk)
                              (Thread/interrupted))]
                (is (true? (deref interrupted 5000 false)))
                (is (not (realized? closing)))
                (is (not (realized? done)))
                (is (thrown-with-msg? Exception #"already-open" (p/open! opts)))
                (is (thrown-with-msg? Exception #"closed" (p/submit! desk b (enquiry 2))))
                (deliver release true)
                (is (true? (deref closing 10000 false)))
                (is (nil? (deref done 1000 :timeout))))
              (finally (deliver release true) (p/close! desk)))
            (let [restored (p/open! opts)]
              (try
                (is (= 0 (:cursor @(:view restored))))
                (is (= :saved (:outcome (p/pending restored))))
                (p/start! restored)
                (p/await-revision! restored a (:id (enquiry 1)) 10000)
                (is (= 1 (:cursor @(:view restored))))
                (is (= {host/unit 1M} (r/run-balance room run)))
                (finally (p/close! restored))))))))))

(deftest replacement-preserves-a-late-answer-without-stale-publication
  (fixture/with-stores nil :install
    (fn [archive room _]
      (fund! room 4)
      (with-grant room 2
        (fn [old-run]
          (with-grant room 2
            (fn [new-run]
              (let [entered (promise) release (promise) calls (atom [])
                    handler (fn [req plan]
                              (swap! calls conj (:id req))
                              (let [result (smc/infer [req] smc/settings)
                                    evidence (assoc (select-keys result [:grader :proposal :options :history :source :score-kind])
                                                    :actions (frequencies (map smc/actions (:drafts result))))]
                                (deliver entered evidence)
                                (deref release 30000 nil)
                                (assoc (host/stub req plan) :inference evidence)))
                    desk (p/open! (options room old-run handler))
                    opts (options room new-run handler)
                    replacement (assoc opts :replace (get-in desk [:ticket :generation]))]
                (try
                  (p/submit! desk a (enquiry 1))
                  (let [done (p/start! desk)
                        evidence (deref entered 40000 nil)]
                    (is (= (hasch/uuid (:source desk)) (:source evidence)))
                    (is (= {[:review] 32} (:actions evidence)))
                    (is (true? (get-in evidence [:history 0 :resampled?])))
                    (is (thrown-with-msg? Exception #"changed-interpreter"
                                          (p/open! (assoc replacement :revision :incompatible))))
                    (let [next-desk (p/open! replacement)]
                      (try
                        (is (= :uncertain (:outcome (p/pending next-desk))))
                        (is (thrown-with-msg? Exception #"uncertain" (p/step! next-desk)))
                        (is (thrown-with-msg? Exception #"stale" (p/open! replacement)))
                        (deliver release true)
                        (is (= ::own/stale (:type (ex-data (deref done 15000 nil)))))
                        (is (= [:open :submit] (mapv :op (p/journal next-desk))))
                        (is (= :saved (:outcome (p/pending next-desk))))
                        (is (thrown-with-msg? Exception #"closed" (p/capture! desk archive {})))
                        (p/close! desk)
                        (is (thrown-with-msg? Exception #"already-open" (p/open! opts)))
                        (is (= evidence (get-in (p/step! next-desk) [:draft :suggestion :inference])))
                        (is (= :review (get-in @(:view next-desk) [:cases a :status])))
                        (is (thrown? Exception (p/decide! next-desk :stranger a (:id (enquiry 1)) :approved)))
                        (is (nil? (p/step! next-desk)))
                        (is (= [:open :submit :result] (mapv :op (p/journal next-desk))))
                        (is (= [(:id (enquiry 1))] @calls))
                        (is (= {host/unit 1M} (r/run-balance room old-run)))
                        (is (= {host/unit 2M} (r/run-balance room new-run)))
                        (finally (p/close! next-desk)))))
                  (finally (deliver release true) (p/close! desk)))))))))))

(deftest replacement-after-claim-before-debit
  (fixture/with-stores nil :install
    (fn [archive room _]
      (fund! room 1)
      (with-grant room 1
        (fn [run]
          (let [claimed (promise) release (promise) reserve! own/reserve! calls (atom 0)
                opts (options room run (fn [req plan] (swap! calls inc) (host/stub req plan)))
                desk (p/open! opts)]
            (try
              (p/submit! desk a (enquiry 1))
              (with-redefs [own/reserve! (fn [& args]
                                           (apply reserve! args)
                                           (deliver claimed true)
                                           (deref release 30000 nil))]
                (let [done (p/start! desk)]
                  (is (true? (deref claimed 15000 false)))
                  (let [successor (p/open! (assoc opts :replace (get-in desk [:ticket :generation])))]
                    (try
                      (is (thrown-with-msg? Exception #"uncertain" (p/step! successor)))
                      (deliver release true)
                      (is (instance? Throwable (deref done 10000 nil)))
                      ;; No journal write has fenced the old handle locally.
                      (is (thrown-with-msg? Exception #"stale" (p/capture! desk archive {})))
                      (is (zero? @calls))
                      (is (= {host/unit 1M} (r/run-balance room run)))
                      (is (= :uncertain (:outcome (p/pending successor))))
                      (finally (p/close! successor))))))
              (finally (deliver release true) (p/close! desk)))))))))

(deftest replay-cannot-publish-unconfirmed-evidence
  (fixture/with-stores nil :install
    (fn [_ room _]
      (fund! room 1)
      (with-grant room 1
        (fn [run]
          (let [req (enquiry 1)
                plan {:id (:id req) :route :review :missing []}
                calls (atom 0)
                opts (options room run (fn [request draft]
                                         (swap! calls inc)
                                         (host/stub request draft)))
                subject {:agent-id :manager :room-runtime-id (:id room)}
                key (effects/effect-key
                     {:effect :tool/call :resource {:tool ":local"}
                      :key (hasch/uuid [subject :local [::p/desk workflow] :stub-v1 [req plan]])})
                entry {:key key :value {:route :local :content "Unconfirmed"}}
                replay (effects/replay! [entry entry])]
            (try
              (doseq [saved? [false true]]
                (let [desk (p/open! opts)]
                  (try
                    (p/submit! desk a req)
                    (if saved?
                      (assess-only! desk req)
                      (is (thrown-with-msg? Exception #"unadmitted"
                                            (assess-only! desk (assoc req :name "Changed")))))
                    (let [prepare program/prepare]
                      (with-redefs [program/prepare
                                    (fn [world options]
                                      (effects/install-world! world [[:replay {:id replay}]])
                                      (prepare world options))]
                        (is (thrown-with-msg? Exception #"unconfirmed" (p/step! desk)))))
                    (is (= (if saved? 1 0) @calls))
                    (is (= [:open :submit] (mapv :op (p/journal desk))))
                    (finally (p/close! desk)))))
              (finally (effects/release! replay)))))))))

(deftest late-answer-wins-before-abandonment-commits
  (fixture/with-stores nil :install
    (fn [_ room _]
      (fund! room 1)
      (with-grant room 1
        (fn [run]
          (let [entered (promise) release (promise)
                opts (options room run (fn [req plan]
                                         (deliver entered true)
                                         (deref release 30000 nil)
                                         (host/stub req plan)))
                desk (p/open! opts)]
            (try
              (p/submit! desk a (enquiry 1))
              (let [done (p/start! desk)]
                (is (true? (deref entered 15000 false)))
                (let [other (p/open! (assoc opts :replace (get-in desk [:ticket :generation])))
                      append! journal/append!]
                  (try
                    (with-redefs [journal/append!
                                  (fn [owner row]
                                    (when (= :abandon (:op row))
                                      (deliver release true)
                                      (is (= ::own/stale (:type (ex-data (deref done 15000 nil))))))
                                    (append! owner row))]
                      (is (thrown-with-msg? Exception #"not-uncertain"
                                            (p/abandon! other :reviewer a (:id (enquiry 1))))))
                    (is (= [:open :submit] (mapv :op (p/journal other))))
                    (is (= :saved (:outcome (p/pending other))))
                    (finally (p/close! other)))))
              (finally (deliver release true) (p/close! desk)))))))))

(deftest decision-receipts-survive-lost-acknowledgement
  (fixture/with-stores nil :install
    (fn [_ room _]
      (fund! room 1)
      (with-grant room 1
        (fn [run]
          (let [allowed (atom #{:one :two})
                opts (assoc (options room run host/stub)
                            :authorized? (fn [actor _ _] (@allowed actor)))
                cmd (random-uuid)
                req (enquiry 1)
                decide #(p/decide! %1 %2 a (:id req) :approved cmd)
                append! journal/append!
                desk (p/open! opts)]
            (try
              (p/submit! desk a req)
              (p/step! desk)
              (with-redefs [journal/append! (fn [d row]
                                              (swap! allowed disj :one)
                                              (append! d row))]
                (is (thrown-with-msg? Exception #"denied" (decide desk :one))))
              (is (= :review (get-in @(:view desk) [:cases a :status])))
              (finally (p/close! desk)))
            (swap! allowed conj :one)
            (let [owner (p/open! opts)]
              (try
                (with-redefs [journal/append! (fn [d row]
                                                (append! d row)
                                                (throw (ex-info "lost" {})))]
                  (is (thrown-with-msg? Exception #"lost" (decide owner :one))))
                (finally (p/close! owner))))
            (let [recovered (p/open! opts)]
              (try
                (p/submit! recovered a (enquiry 2))
                (let [rows (p/journal recovered)
                      receipt (first (filter #(= cmd (:command %)) rows))]
                  (is (= :approved (:decision receipt)))
                  (is (= receipt (decide recovered :one)))
                  (is (thrown-with-msg? Exception #"conflict" (decide recovered :two)))
                  (swap! allowed disj :one)
                  (is (thrown-with-msg? Exception #"denied" (decide recovered :one)))
                  (is (= rows (p/journal recovered)))
                  (is (empty? (r/run-balance room run))))
                (finally (p/close! recovered))))))))))
