(ns is.simm.rooms.review-host-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.room.resident :as resident]
            [is.simm.desktop.batches :as batches]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.scripted :refer [fixture join! tool-call uuid with-model]]
            [is.simm.rooms.review-host :as review]))

(defn- journal [f]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :value-caps :default
             :keep-history? false :schema-flexibility :write}]
    (d/create-database cfg)
    (let [conn (d/connect cfg)]
      (try (f {:conn conn :workflow (random-uuid)})
           (finally (d/release conn) (d/delete-database cfg))))))

(defn- exercise [f]
  (journal
    (fn [store]
      (fixture
        (fn [open req]
          (open
            (fn [host call]
              (let [path "Plan.md" conn ((:file-conn host) c/memory)
                    _ (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                       :path path :text "Initial"})
                    draft (get-in (call :save-draft {:command (uuid) :memory c/memory
                                                    :basis (files/head conn) :path path :text "Draft"})
                                  [:receipt :proposal])
                    correct! (fn []
                               (let [target {:memory c/memory :proposal draft}
                                     p (:proposal (call :read-proposal target))]
                                 (:receipt (call :edit-proposal
                                                 (merge target (select-keys p [:tip :version])
                                                        {:command (uuid) :mode "version"
                                                         :path path :text "Later"})))))
                    request (assoc (dissoc req :command) :review draft)
                    assignment (merge (dissoc request :review)
                                      {:proposal draft :memory c/memory :path path
                                       :context (:context (call :model-context request))})
                    checks (atom [])
                    opts {:host host :invoke! (partial ops/invoke! host)
                          :actor (:owner host) :room (:room-id host) :storage store
                          :evaluation :fixture-v1 :cases 1
                          :check (fn [bytes]
                                   (let [s (String. ^bytes bytes "UTF-8")]
                                     (swap! checks conj s)
                                     (if (= "Revised" s) 1 0)))}]
                (with-model
                  (fn [{:keys [step]}]
                    (case step
                      0 (tool-call "read_file" {:path path} 0)
                      1 (tool-call "write_file" {:path path :content "Revised"} 0)
                      "Done"))
                  (f opts assignment checks correct!))))))))))

(deftest the-room-scores-one-revision-after-reopening
  (exercise
   (fn [{:keys [host] :as opts} assignment checks _]
     (let [s (review/open! opts)]
       (try
         (is (:receipt (review/start! s assignment)))
         (is (thrown? Exception (review/start! s assignment)))
         (join! host)
         (finally (review/close! s))))
     (is (thrown? Exception (review/open! (assoc opts :evaluation :other))))
     (is (thrown? Exception (review/open! (assoc opts :actor (uuid)))))
     (let [s (review/open! opts)]
       (try
         (is (= :checking (:phase (review/advance! s))))
         (is (empty? @checks))
         (let [result (review/advance! s)]
           (is (= :matched (:phase result)))
           (is (= 2 (get-in result [:output :version])))
           (is (= {:passed 1} (:score result)))
           (is (= result (review/advance! s))))
         (is (= ["Revised"] @checks))
         (is (= 1 (count (:turns @(:state host)))))
         (finally (review/close! s)))))))

(deftest a-measured-mismatch-is-distinct-from-a-failed-check
  (doseq [[result expected] [[0 :mismatch] [2 :invalid-score]]]
    (exercise
     (fn [{:keys [host] :as opts} assignment _ _]
       (let [s (review/open! (assoc opts :check (constantly result)))]
         (try
           (is (:receipt (review/start! s assignment)))
           (join! host)
           (is (= expected (:phase (review/follow! s (constantly false)))))
           (finally (review/close! s))))))))

(deftest a-correction-during-the-check-discards-the-measurement
  (exercise
   (fn [{:keys [host] :as opts} assignment _ correct!]
     (let [changed (atom nil)
           s (review/open! (assoc opts :check (fn [_] (reset! changed (correct!)) 1)))]
       (try
         (is (:receipt (review/start! s assignment)))
         (join! host)
         (let [state (review/follow! s (constantly false))]
           (is (= 3 (:version @changed)))
           (is (= :stale (:phase state)))
           (is (= {:error :stale} (:score state))))
         (finally (review/close! s)))))))

(deftest a-correction-invalidates-the-result-before-scoring
  (exercise
   (fn [{:keys [host] :as opts} assignment checks correct!]
     (let [s (review/open! opts)]
       (try
         (is (:receipt (review/start! s assignment)))
         (join! host)
         (is (= :checking (:phase (review/advance! s))))
         (is (= 3 (:version (correct!))))
         (is (= :stale (:phase (review/advance! s))))
         (is (empty? @checks))
         (finally (review/close! s)))))))

(deftest a-missing-receipt-cannot-trigger-a-second-ask
  (exercise
   (fn [opts assignment checks _]
     (let [s (review/open! opts)]
       (try
         (testing "the host disappeared after the claim, before any receipt"
           (is (= :claimed (resident/step! (:session s) {:id (random-uuid) :op :claim :basis {}}))))
         (finally (review/close! s))))
     (let [s (review/open! opts)]
       (try
         (is (= :unknown (:phase (review/advance! s))))
         (is (thrown? Exception (review/start! s assignment)))
         (is (empty? @checks))
         (is (empty? (:turns @(:state (:host opts)))))
         (finally (review/close! s)))))))

(def experiment {:max-microdollars 60000 :generation 1 :seed 27 :workers 1 :seconds 1 :repetitions 3})

(deftest a-generated-experiment-resumes-with-an-independent-check
  (journal
   (fn [store]
     (fixture
      (fn [open req]
        (open
         (fn [host call]
           (let [service (batches/service nil)
                 conn ((:file-conn host) c/memory)
                 path "Shop.model.clj"
                 source "(defn init [{:keys [random]}] {:n (int (* 8 (random :orders)))})
                         (defn step [s _ _] s)
                         (defn view [{:keys [n]}] {:metrics {:orders n :a (min n 2) :b n :pass 1}})"
                 save! #(files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                         :path % :text "Initial"})
                 _ (save! "Shop.scene.js")
                 _ (save! path)
                 draft (get-in (call :save-draft {:command (uuid) :memory c/memory
                                                  :basis (files/head conn) :path path :text "Draft"})
                               [:receipt :proposal])
                 asks (atom []) checks (atom [])
                 busy? (atom true)
                 interrupted? (atom true)
                 opts {:invoke! (fn [actor op args]
                                  (when (or (= :ask-model op) (= "start" (:batch args)))
                                    (swap! asks conj op))
                                  (let [reply (if (and (= "start" (:batch args)) (compare-and-set! busy? true false))
                                                {:error :busy}
                                                (ops/invoke! (assoc host :batches service) actor op args))]
                                    ;; Show an interruption until the owner releases the observer.
                                    (if (and (:job reply) @interrupted?)
                                      (update reply :job assoc :status :interrupted :settled? false)
                                      reply)))
                       :actor (:owner host) :room (:room-id host) :storage store
                       :experiment experiment :evaluation :outside :cases 1
                       :check (fn [bytes] (swap! checks conj (String. ^bytes bytes "UTF-8")) 0)}
                 request (assoc (dissoc req :command) :review draft :max-microdollars 60000)
                 assignment (merge (select-keys req [:agent :route :text])
                                   {:proposal draft :memory c/memory :path path
                                    :context (:context (call :model-context request))})
                 visit (fn [f] (let [s (review/open! opts)] (try (f s) (finally (review/close! s)))))]
             (try
               (is (thrown? Exception (review/open! (assoc-in opts [:experiment :repetitions] 0))))
               (with-model (fn [{:keys [step]}]
                             (case step
                               0 (tool-call "read_file" {:path path} 0)
                               1 (tool-call "write_file" {:path path :content source} 0)
                               "Done"))
                 (is (:receipt (visit #(review/start! % assignment))))
                 (join! host))
               (is (thrown? Exception (review/open! (assoc-in opts [:experiment :seed] 28))))
               (is (= :batch-ready (:phase (visit review/advance!))))
               (is (= :batch-busy (:phase (visit #(review/follow! % (constantly false))))))
               (is (empty? @checks))
               (let [stopped (visit review/advance!)
                     first-job (:job stopped)
                     _ (is (= :batch-stopped (:phase stopped)))
                     _ (is (= :batch-stopped (:phase (visit #(review/follow! % (constantly false))))))
                     _ (is (empty? @checks))
                     _ (reset! interrupted? false)
                     left (atom 100)
                     state (visit #(review/follow! % (fn [] (Thread/sleep 50) (pos? (swap! left dec)))))]
                 (is (some? (:batch_id first-job)))
                 (is (= (:batch_id first-job) (get-in state [:job :batch_id])))
                 (is (= [true 3 1.0] ((juxt :repeatable? :done #(get-in % [:means "pass"])) (:job state))))
                 (is (= :mismatch (:phase state)) "the draft's perfect self-score has no authority")
                 (is (= state (visit review/advance!)))
                 (is (= [source] @checks))
                 (is (= [:ask-model :simulation-job :simulation-job] @asks)))
               (finally (batches/close! service)))))))))))

(def ^:private competition
  "(ns workflow)
   (require '[dvergr.agent :as a])
   (defn worker [id n]
     {:id id :tools #{} :sandbox #{}
      :program {:kind :sci :entrypoint 'shop/run :timeout-ms 15000
                :source (str \"(ns shop)(defn run [orders] (min orders \" n \"))\")}})
   (defn run [{:keys [folder text]}]
     (let [team (-> (a/roster) (a/make-agent (worker :small 1)) (a/make-agent (worker :large 3)))
           workers (mapv #(a/hire! team % {:task 2 :access {} :settlement :discard}) [:small :large])
           shipped (apply max (map #(:run/value @(a/result %)) workers))]
       (spit (str folder \"/Shop.model.clj\")
             (str \"(defn init [_] \" shipped \")(defn step [s _ _] s)(defn view [s] {:metrics {:units s}})\"))
       text))")

(deftest a-reviewed-program-can-run-its-own-team
  (journal
   (fn [store]
     (fixture
      (fn [open req]
        (open
         (fn [host call]
           (let [service (batches/service nil)
                 conn ((:file-conn host) c/memory)
                 owner (:owner host)
                 _ (doseq [p ["Shop.scene.js" "Shop.model.clj" "Team.clj"]]
                     (files/save! conn owner {:command (uuid) :basis (files/head conn) :path p :text "Initial"}))
                 draft (get-in (call :save-draft {:command (uuid) :memory c/memory :basis (files/head conn)
                                                  :path "Team.clj" :text competition}) [:receipt :proposal])
                 opts {:invoke! (partial ops/invoke! (assoc host :batches service))
                       :actor owner :room (:room-id host) :storage store
                       :experiment experiment :evaluation :capacity :cases 1
                       :check #(if (.startsWith (String. ^bytes % "UTF-8") "(defn init [_] 2)") 1 0)}
                 assignment (merge (dissoc req :command) {:memory c/memory :proposal draft :path "Shop.model.clj"})
                 visit (fn [f] (let [s (review/open! opts)] (try (f s) (finally (review/close! s)))))]
             (try
               (let [preview (visit #(review/preview-workflow % assignment "Team.clj" 60000))
                     workflow (get-in preview [:context :workflow])
                     ask (assoc req :workflow workflow :review draft :max-microdollars 60000)]
                 (is (= competition (:source preview)))
                 (is (= :invalid (:error (call :ask-model ask))) "a preview is mandatory")
                 (is (= :invalid (:error (call :model-context (dissoc ask :command :max-microdollars)))))
                 (doseq [edit [(assoc preview :source "Replaced")
                               (assoc preview :path "Other.model.clj")
                               (assoc-in preview [:context :workflow :timeout-ms] 90000)
                               (assoc-in preview [:measurement :experiment :seed] 29)]]
                   (is (thrown? Exception (visit #(review/start! % edit)))))
                 (is (= :ready (:phase (visit review/status))))
                 (is (empty? (:turns @(:state host))))
                 (let [run (get-in (visit #(review/start! % preview)) [:receipt :run])]
                   (is run)
                   (join! host 90000)
                   (let [{:keys [family]} (call :model-run {:run run :family true})
                         left (atom 200)
                         result (visit #(review/follow! % (fn [] (Thread/sleep 50) (pos? (swap! left dec)))))]
                     (is (= [:discarded :discarded] (mapv :settlement (:children family))))
                     (is (= workflow (get-in result [:basis :workflow])))
                     (is (= 2.0 (get-in result [:job :means "units"])))
                     (is (= :matched (:phase result)))
                     (is (= result (visit review/advance!)))
                     (is (thrown? Exception (visit #(review/start! % preview))))
                     (is (= 1 (count (:turns @(:state host))))))))
               (finally (batches/close! service)))))))))))
