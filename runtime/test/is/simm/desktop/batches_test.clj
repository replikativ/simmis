(ns is.simm.desktop.batches-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.chat.tool-schema :as schema]
            [is.simm.desktop.batches :as batches]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.world-tools :as tools]
            [is.simm.desktop.worlds :as worlds]))

(def rules
  "(ns park)
   (def simmis-study
     {:assumptions {:window {:value 1 :range [1 1] :unit \"second\"
                             :source {:kind :synthetic :id \"park\" :revision \"1\"}}}})
   (defn init [{:keys [random]}] {:visits (random :entry)})
   (defn step [s inputs _] (update s :visits + (count inputs)))
   (defn view [s] {:metrics {:visits (:visits s)}})")

(defn- submit! [{:keys [file-conn] :as h} owner prior]
  (let [conn (file-conn c/memory)
        proposal (git/propose! h owner c/memory
                   (merge {:branch "park" :room c/room :message "Test the park"
                           :author (files/author conn owner)}
                          (if prior
                            {:proposal (:proposal prior) :from {:oid (:tip prior)}
                             :files {"Park.scene.js" (.getBytes "second")}}
                            {:from {:revision (files/head conn)}
                             :files {"Park.model.clj" (.getBytes rules)
                                     "Park.scene.js" (.getBytes "first")}})))]
    {:room c/room :memory c/memory :generation 1 :path "Park.model.clj"
     :proposal (:id proposal) :version (:version proposal) :tip (:tip proposal)}))

(defn- await-result [f]
  (loop [left 300]
    (let [value (f)]
      (if (or (zero? left) (:settled? value) (:error value)) value
          (do (Thread/sleep 50) (recur (dec left)))))))

(defn- ask [host actor pin request]
  (let [r (ops/invoke! host actor :simulation-job (merge pin request))]
    (or (:job r) r)))

(defn- visit! [open root f]
  (open (fn [host]
          (let [b (batches/service root)]
            (try (f (assoc host :batches b))
                 (finally (batches/close! b)))))))

(deftest a-batch-belongs-to-one-version-across-restarts
  (c/with-rooms {:peers ["Ben"]}
    (fn [{:keys [open root owner] [ben] :peers}]
      (let [visit (partial visit! open root)
            start {:batch "start" :verify true :repetitions 25 :seed 913000 :seconds 1 :workers 2
                   :inputs "[{\"at\":0,\"value\":{}}]"}
            saved (atom nil) newest (atom nil)]
        (visit
         (fn [h]
           (let [pin (submit! h owner nil)
                 request (partial ask h owner pin)
                 first-part (promise) gate (promise)
                 sample worlds/verified-sample]
             (is (= :denied (:error (ask h ben pin start))))
             (is (= :invalid (:error (request (assoc start :seconds 0)))))
             (is (= :invalid (:error (request (assoc start :inputs "[{\"at\":1,\"value\":{}}]")))))
             (with-redefs [worlds/verified-sample
                           (fn [text seed seconds inputs]
                             (when (and (= text rules) (>= seed 913008))
                               (deliver first-part true)
                               (deref gate 10000 nil))
                             (sample text seed seconds inputs))]
               (let [job (request start)
                     lookup {:batch "status" :batch_id (:batch_id job)}
                     stop (assoc lookup :batch "cancel" :attempt (:attempt job))]
                 (try
                   (is (deref first-part 10000 false))
                   (is (= 8 (:done (request lookup))))
                   (is (empty? (select-keys (request lookup) [:means :result-id :explanation])))
                   (is (not (:repeatable? (request lookup))))
                   (is (= (:attempt job) (:attempt (request start))))
                   (is (= :busy (:error (request (update start :seed inc)))))
                   (is (= :stale (:error (request (assoc stop :attempt (c/id))))))
                   (let [two (submit! h owner pin)]
                     (reset! newest two)
                     (is (= 2 (:version two)))
                     (is (= :denied (:error (ask h owner two lookup)))))
                   (let [stopped (request stop)]
                     (is (= :cancelled (:status stopped)))
                     (is (= 8 (:done stopped)))
                     (is (empty? (select-keys stopped [:means :sample-sd :mean-se :result-id :explanation])))
                     (reset! saved [pin lookup stop]))
                   (finally (deliver gate true))))))))
        (visit
         (fn [h]
           (let [[pin lookup stop] @saved
                 request (partial ask h owner pin)
                 old (request lookup)
                 resumed (request (assoc stop :batch "resume" :workers 1))
                 result (await-result #(request lookup))
                 expected (reduce (fn [mean n]
                                    (let [v (get (worlds/sample rules (+ 913000 n) 1 [{:at 0 :value {}}]) "visits")]
                                      (+ mean (/ (- v mean) (inc n))))) 0.0 (range 25))]
             (is (= :cancelled (:status old)))
             (is (= 8 (:done old)))
             (is (not= (:attempt old) (:attempt resumed)))
             (is (= :stale (:error (request stop))))
             (is (= [:completed true 25] ((juxt :status :settled? :done) result)))
             (is (= {"visits" expected} (:means result)))
             (is (true? (:repeatable? result)))
             (is (string? (:result-id result)))
             (is (re-find #"25 seeds" (:explanation result)))
             (is (re-find #"replayed and counted once" (:explanation result)))
             (is (string? (:study-id result)))
             (is (= (:study-id (worlds/trial rules {:seconds 1})) (:study-id result)))
             (is (not (contains? result :study)))
             (is (= (:tip pin) (get-in result [:playtest :tip])))
             (is (every? #(string? (get-in result [:parameters :engine %])) [:sci :foerster :boring]))
             (is (= :invalid (:error (request (assoc lookup :verify true)))))
             (let [xs (for [i (range 25)]
                        (get (worlds/sample rules (+ 913000 i) 1 [{:at 0 :value {}}]) "visits"))
                   sd (Math/sqrt (/ (reduce + (map #(let [d (- % expected)] (* d d)) xs)) 24))]
               (is (< (abs (- sd (get-in result [:sample-sd "visits"]))) 1e-12))
               (is (< (abs (- (/ sd 5) (get-in result [:mean-se "visits"]))) 1e-12)))
             (let [single (request (assoc start :repetitions 1 :verify false))
                   one (await-result #(request {:batch "status" :batch_id (:batch_id single)}))]
               (is (= :completed (:status one)))
               (is (:means one))
               (is (re-find #"no estimate of spread" (:explanation one)))
               (is (not (re-find #"replayed" (:explanation one))))
               (is (not (:repeatable? one)))
               (is (not (contains? one :study-id)))
               (is (= one (request (assoc (dissoc start :verify) :repetitions 1))))
               (is (empty? (select-keys one [:sample-sd :mean-se])))
               (let [checked (request (assoc start :repetitions 1))
                     replay (await-result #(request {:batch "status" :batch_id (:batch_id checked)}))]
                 (is (not= (:batch_id one) (:batch_id replay)))
                 (is (true? (:repeatable? replay)))
                 (is (not= (:result-id one) (:result-id replay)))
                 (is (= (:means one) (:means replay)))))
             (is (= result (request start)))
             (let [session (mcp/session h owner)
                   rpc (fn [method params]
                         (mcp/handle! session {:jsonrpc "2.0" :id 1 :method method :params params}))]
               (rpc "initialize" {:protocolVersion "2025-06-18" :capabilities {}
                                  :clientInfo {:name "test" :version "1"}})
               (mcp/handle! session {:jsonrpc "2.0" :method "notifications/initialized"})
               (let [reply (rpc "tools/call" {:name "simmis_simulation-job" :arguments (merge pin lookup)})]
                 (is (false? (get-in reply [:result :isError])))
                 (is (.contains ^String (get-in reply [:result :content 0 :text]) (:result-id result)))
                 (is (re-find #"25 seeds" (get-in reply [:result :content 0 :text])))
                 (is (re-find #"visits" (get-in reply [:result :content 0 :text])))
                 (is (re-find #"\"repeatable\?\":true" (get-in reply [:result :content 0 :text])))))
             (is (= :busy (:error (request (assoc stop :batch "resume" :attempt (:attempt result))))))
             (is (:receipt (ops/invoke! h owner :decide-proposal
                                        (merge (select-keys @newest [:memory :proposal :tip])
                                               {:command (c/id) :decision "rejected"}))))
             (is (= :stale (:error (request lookup)))))))))))

(deftest a-batch-tool-call-can-be-checkpointed
  (doseq [input [{:batch "start" :verify true :repetitions 5 :seed 7 :workers 2 :seconds 1}
                 {:batch "status" :batch_id (c/id)}
                 {:batch "resume" :batch_id (c/id) :attempt (c/id)}]]
    (let [entity (schema/tool-input->entity tools/room-tool input)]
      (is (= entity (schema/tool-input->entity tools/room-tool
                       (schema/entity->input entity "simmis_simulation" [])))))))

(deftest only-numeric-final-metrics-leave-a-batch
  (is (thrown? clojure.lang.ExceptionInfo
               (worlds/sample (str rules "\n(defn view [_] {:metrics {:message \"untrusted\"}})") 7 1 [])))
  (is (= {"visits" 1.0}
         (worlds/sample (str rules "\n(defn init [_] {:visits 0})") 7 1 [{:at 0.9 :value {}}]))))

(deftest replay-includes-init-intermediate-states-and-final-metrics
  ;; Simulate a change on the second compilation. Both runs end at the
  ;; same state, even when an earlier tick has differed.
  (let [check (fn [changes]
                (let [second? (atom false)
                      base {:init (constantly 0) :step (fn [_ _ _] 0)
                            :view (constantly {:metrics {:n 1}})}]
                  (with-redefs [worlds/interpreter (fn [_] (if (compare-and-set! second? false true)
                                                            base (merge base changes)))]
                    (worlds/verified-sample rules 42 1 []))))]
    (is (= {:metrics {"n" 1.0}} (check {})))
    (is (= {:seed 42 :phase :study :tick 0}
           (:mismatch (check {:study {:assumptions {}}}))))
    (is (= {:seed 42 :phase :state :tick 0}
           (:mismatch (check {:init (constantly 1)}))))
    (is (= {:seed 42 :phase :state :tick 3}
           (:mismatch (check {:step (fn [_ _ {:keys [tick]}] (if (= tick 3) 1 0))}))))
    (is (= {:seed 42 :phase :metrics :tick worlds/hz}
           (:mismatch (check {:view (constantly {:metrics {:n 2}})}))))))

(deftest a-mismatch-refuses-the-batch-across-restarts
  (c/with-rooms {}
    (fn [{:keys [open root owner]}]
      (let [visit (partial visit! open root)
            start {:batch "start" :verify true :seed 100 :seconds 1 :repetitions 10 :workers 2}
            mismatch {:seed 109 :tick 5 :phase :state}
            saved (atom nil)]
        (visit
         (fn [h]
           (let [pin (submit! h owner nil)
                 request (partial ask h owner pin)]
             ;; Each seed repeats in isolation. Only the prior checkpoint
             ;; reveals that the entire second group changed its declaration.
             (with-redefs [worlds/verified-sample
                           (fn [_ seed _ _] {:study {:revision (if (< seed 208) 1 2)}
                                             :metrics {"n" 1.0}})]
               (let [job (request (assoc start :seed 200))
                     result (await-result #(request {:batch "status" :batch_id (:batch_id job)}))]
                 (is (= [:failed 8 {:seed 208 :tick 0 :phase :study}]
                        ((juxt :status :done :mismatch) result)))
                 (is (empty? (select-keys result [:means :study-id :result-id :explanation])))))
             (with-redefs [worlds/verified-sample
                           (fn [_ seed _ _] (if (= 109 seed) {:mismatch mismatch} {:metrics {"n" 1.0}}))]
               (let [job (request start)
                     lookup {:batch "status" :batch_id (:batch_id job)}
                     result (await-result #(request lookup))]
                 (is (= [:failed true 8 mismatch] ((juxt :status :settled? :done :mismatch) result)))
                 (is (false? (:repeatable? result)))
                 (is (empty? (select-keys result [:means :sample-sd :mean-se])))
                 (reset! saved [pin lookup result]))))))
        (visit
         (fn [h]
           (let [[pin lookup result] @saved
                 request (partial ask h owner pin)]
             (is (= result (request lookup) (request start)))
             (is (= :stale (:error (request (assoc lookup :batch "resume" :attempt (:attempt result)))))))))))))
