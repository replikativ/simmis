(ns is.simm.desktop.automation-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.runtime.clock :as clock]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.research :as research]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.sandbox.ns.io :as sandbox-io])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- await! [f]
  (loop [left 500]
    (cond (f) true
          (pos? left) (do (Thread/sleep 20) (recur (dec left)))
          :else (throw (ex-info "No monitor progress" {})))))

(defn- watching?
  "Whether the room's clock runs. A boolean, so that a failing assertion does
   not print the clock: printing its running task would wait for it to end."
  [host]
  (some? @(:monitor-service host)))

(deftest recurring-local-observations
 ;; Only this test moves the time. A real minute that turned while it runs
 ;; would otherwise fire the activity first.
 (with-redefs [clock/minute-now (constantly (clock/minute-now))]
  (c/with-rooms {:peers ["Reader"]}
   (fn [{user :owner [other] :peers open :open}]
  (let [command #(hash-map :room c/room :command (str (random-uuid)) :action % :basis %2)
        start (command "start" 0)]
    (do
      (open
       (fn [host]
         (let [send! #(ops/invoke! host user :set-monitor %)
               view #(automation/view host)
               row #(first (:activities (view)))]
           (is (not (watching? host)))
           (is (= :denied (:error (ops/invoke! host other :set-monitor start))))
           (let [ack (send! start)]
             (is (:receipt ack))
             (is (= ack (send! start))))
           (is (= :stale (:error (send! (command "pause" 0)))))
           (let [c (:clock @(:monitor-service host))
                 at (+ 120000 (:next-fire (:plan (row))))]
             (dotimes [_ 2] (clock/set-now! c (java.util.Date. at)))
             (await! #(or (:fault? (row)) (seq (:checks (row)))))
             (is (not (:fault? (row))))
             (is (= 2 (get-in (row) [:checks 0 :coalesced])))
             (is (= 0 (get-in (row) [:checks 0 :output :checked])))
             (is (= 11 (:remaining (:plan (row))))))
           (is (:receipt (send! (assoc (command "pause" (:basis (view))) :activation (:command start)))))
           (is (not (watching? host)))
           (is (:receipt (send! (assoc (command "resume" (:basis (view))) :activation (:command start))))))))
      (open
       (fn [host]
         (let [{:keys [basis activities]} (automation/view host)
               {:keys [checks plan]} (first activities)]
           (is (= 1 (count checks)))
           (is (= 11 (:remaining plan)))
           (let [clock (:clock @(:monitor-service host))
                 second-start (command "start" basis)
                 stop! #(ops/invoke! host user :set-monitor
                                     (assoc (command "stop" (:basis (automation/view host))) :activation %))]
             (is (:receipt (ops/invoke! host user :set-monitor second-start)))
             (is (identical? clock (:clock @(:monitor-service host))))
             (clock/set-now! clock (java.util.Date. (+ 60000 (:next-fire plan))))
             (await! #(= 3 (count (mapcat :checks (:activities (automation/view host))))))
             (is (= [1 2] (mapv #(count (:checks %)) (:activities (automation/view host)))))
             (is (:receipt (stop! (:id plan))))
             (is (identical? clock (:clock @(:monitor-service host))))
             (is (= [:enabled :stopped] (mapv #(get-in % [:plan :state]) (:activities (automation/view host)))))
             (is (:receipt (stop! (:command second-start)))))
           (is (not (watching? host))))))))))))

(deftest reviewed-source-is-closed-and-versioned
  (let [world (ctx/world)
        calls (atom [])
        spec (research/suggestion "tech-headlines" "preview")]
    (sandbox-io/install-http-fixture!
     world {:id (random-uuid) :env {}
            :transport (fn [opts]
                         (swap! calls conj opts)
                         {:status 200 :body (.getBytes "{\"hits\":[{\"title\":\"Paper\"}]}" "UTF-8")})})
    (is (nil? (research/suggestion "custom" "hourly")))
    (is (nil? (research/suggestion "tech-headlines" "forever")))
    (doseq [change [{:url "https://other.invalid"} {:limit 999} {:headers {"test" "private"}}]]
      (is (thrown? clojure.lang.ExceptionInfo (research/observe! world (merge spec change)))))
    (is (= "Paper" (:summary (research/observe! world spec))))
    (is (= [{:method :get :url (:url spec) :as :bytes :max-bytes 262144 :timeout 8000}] @calls))))

(deftest dismissal-does-not-replace-a-schedule
  (let [spec (research/suggestion "vancouver-weather" "hourly")
        prior {:id "running" :state :enabled}
        s {:activities {"running" {:plan prior :started 0}} :suggestions {"r" spec}}
        action {:op :set-monitor :action "reject" :basis 0 :run "r" :position 1}
        configure #(automation/configure {:control {:id :example} :state (atom s)} %)
        result (automation/project s (assoc action :program (configure action)))]
    (is (= prior (get-in result [:activities "running" :plan])))
    (is (empty? (:suggestions result)))
    (with-redefs [access/management-version (constantly {:epoch 0 :revision 1})]
      (let [approved (configure (assoc action :action "approve" :actor "owner" :command "two"))]
        (is (= :enabled (:state approved)))
        (is (= {:epoch 0 :revision 1} (:grant approved)))))))

(deftest returning-ownership-does-not-renew-an-activity
  ;; Drive a due slot ourselves, even if both transfers happened between ticks.
  (with-redefs [automation/supervise! (fn [& _])]
    (c/with-rooms {:peers ["Successor"]}
      (fn [{:keys [owner peers open]}]
        (let [next-owner (first peers)
              id (c/id)
              plan #(get-in @(:state %) [:activities id :plan])]
          (open
           (fn [host]
             (c/do! host owner :set-monitor {:command id :room c/room :basis 0 :action "start"})
             (is (= :enabled (:state (plan host))))
             (c/do! host owner :transfer {:room c/room :person next-owner})
             (c/do! host next-owner :transfer {:room c/room :person owner})))
          (open
           (fn [host]
             (let [due (:next-fire (plan host))]
               (is (= :held (get-in (automation/view host) [:activities 0 :plan :state])))
               (is (= :stale (c/refused host owner :set-monitor
                                        {:room c/room :activation id :action "pause"
                                         :basis (:basis (automation/view host))})))
               (#'automation/advance! host #'ops/fold due id)
               (is (= :held (:state (plan host))))
               (is (= 12 (:remaining (plan host))))
               (is (= :blocked (get-in @(:state host) [:activities id :checks 0 :status])))
               (c/do! host owner :set-monitor {:room c/room :activation id :action "stop"
                                               :basis (:basis (automation/view host))})
               (is (= :stopped (:state (plan host))))))))))))

(deftest suspension-during-an-observation-discards-the-reply
  (with-redefs [automation/supervise! (fn [& _])]
    (c/with-rooms {:peers ["Manager"]}
      (fn [{admin :owner [manager] :peers open :open}]
        (open
         (fn [{:keys [state] :as host}]
           (c/do! host admin :transfer {:room c/room :person manager})
           (let [run (c/id) id (c/id) calls (atom 0)
                 approve {:room c/room :action "approve" :run run :command id :basis 0}]
             (swap! state assoc-in [:suggestions run] (research/suggestion "tech-headlines" "hourly"))
             (c/do! host manager :set-monitor approve)
             (with-redefs [research/observe!
                           (fn [_ _]
                             (swap! calls inc)
                             (doseq [status ["suspended" "active"]]
                               (c/do! host admin :set-status {:person manager :status status}))
                             {:summary "Late reply"})]
               (#'automation/tick-one! host #'ops/fold nil (java.util.Date.) id))
             (is (= 1 @calls))
             (let [{:keys [plan checks fault?]} (first (:activities (automation/view host)))]
               (is (not fault?))
               (is (= :held (:state plan)))
               (is (= :claimed (:status (first checks))))
               (is (nil? (:output (first checks))))))))))))

(deftest scheduled-waits
  (let [plan {:id "a" :interval 60 :state :enabled :next-fire 30 :follow {:agent "assistant"}}
        work (fn [p service] (vec (automation/outstanding {:activities {"a" {:plan p}}} service 50)))]
    (is (= [[:due 30]] (work plan {})))
    (is (empty? (work plan {:wake {"a" [plan 60]}})))
    (is (= [[:due 30]] (work (assoc plan :nudge "now") {:wake {"a" [plan 60]}})))
    (doseq [status [:paused :stopped :exhausted :held]]
      (is (empty? (work (assoc plan :state status) {}))))
    (is (= [[:review 30]] (work plan {:wiki {"a" :review}})))
    (is (= [[:capacity 30]] (work plan {:wiki {"a" :busy}})))
    (is (= [[:source 42]] (work (assoc plan :state :exhausted) {:reading-since 42})))
    ;; The clock can stop after starting a Run. Its last report cannot hide later debt.
    (is (= [[:due 30]] (work plan {:wiki {"a" :running}})))
    (is (empty? (automation/outstanding {:activities {"a" {:plan (assoc plan :last-run "r")}}
                                         :turns {"r" {:status :running}}} {} 50)))))
