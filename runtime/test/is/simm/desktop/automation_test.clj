(ns is.simm.desktop.automation-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.runtime.clock :as clock]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.ledger :as ledger]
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

(deftest recurring-local-observations
  (let [dir (.toFile (Files/createTempDirectory "simmis-monitor-" (make-array FileAttribute 0)))
        user (str (random-uuid))
        other (str (random-uuid))
        open (fn [f] (ledger/with-studio dir
                       (fn [room] (ops/with-workspace room nil user {user "Owner" other "Reader"}
                                                       nil (constantly nil) f))))
        command #(hash-map :command (str (random-uuid)) :action % :basis %2)
        start (command "start" 0)]
    (try
      (open
       (fn [host]
         (let [send! #(ops/invoke! host user :set-monitor %)
               view #(automation/view host)
               row #(first (:activities (view)))]
           (is (nil? @(:monitor-service host)))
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
           (is (nil? @(:monitor-service host)))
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
           (is (nil? @(:monitor-service host))))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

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
    (is (= :enabled (:state (configure (assoc action :action "approve" :actor "owner" :command "two")))))))
