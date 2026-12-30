(ns is.simm.simulation.store-test
  (:refer-clojure :exclude [run!])
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [datahike.versioning :as versioning]
            [is.simm.simulation.store :as store]
            [konserve.core :as k]))

(defn- advance
  "Keeps a list, a large value that never changes, and a map that grows and
   shrinks. A map that was large lists its entries in another order than the
   same map when it is read, and `:trail` never forgets an order."
  [tick state acts]
  (let [{:keys [shops] :as state} (update state :log into (map #(vector tick %)) acts)
        shops (assoc shops (keyword (str "s" (mod (* 7 tick) 13))) tick)
        shops (if (> (count shops) 9) (reduce dissoc shops (take 6 (sort (keys shops)))) shops)]
    (assoc state :shops shops :trail (hash [(:trail state) (keys shops)]))))

(def ^:private begin (constantly {:log [] :shops {} :trail 0 :pool (vec (range 5000))}))

(defn- run!
  "Go on as whoever hosts it does. Without `keep?` no state gets to the disk."
  [conn {:keys [tick state known]} until acts & {:keys [keep?] :or {keep? true}}]
  (loop [tick tick state state known known]
    (if (= tick until)
      {:tick tick :state state :known known}
      (let [tick (inc tick) given (get acts tick)
            {:keys [state known]} (store/after-step state known (advance tick state given))]
        (when given (store/record! conn tick (map #(hash-map :value % :actor "ada") given)))
        (if (and keep? (zero? (mod tick store/every)))
          (let [{:keys [state known]} (store/save! conn {:tick tick :state state :known known})]
            (recur tick state known))
          (recur tick state known))))))

(defn- with-simulation [f]
  (let [id (random-uuid) path (str (io/file (System/getProperty "java.io.tmpdir") (str "simulation-" id)))
        open #(store/open! {:id id :path path} {:title "Shops"} begin)]
    (try (f open) (finally (clojure.core/run! io/delete-file (reverse (file-seq (io/file path))))))))

(deftest it-goes-on-exactly-where-it-was
  (with-simulation
    (fn [open]
      (let [acts {5 ["a"] 599 ["b" "c"] 601 [{:type "x" :by "Ada"}] 730 ["d"]}
            conn (open)
            there (run! conn (store/resume conn advance) 730 acts)]
        (store/close! conn)
        (let [conn (open) again (store/resume conn advance)]
          (is (= {:title "Shops"} (store/about conn)))
          (is (= 730 (:tick again)) "nothing that was done is missing")
          (is (= (:state there) (:state again)))
          (is (= (map identity (get-in there [:state :shops])) (map identity (get-in again [:state :shops])))
              "not only equal, but in the same order")
          (is (= 131 (count (:past again))) "since the last saved state")
          (is (store/same? (:state (run! conn there 1300 nil)) (:state (run! conn again 1300 nil))))
          (testing "and any earlier moment can be seen"
            (is (= 700 (:tick (store/resume conn advance 700))))
            (is (= [[5 "a"] [599 "b"] [599 "c"]] (:log (:state (store/resume conn advance 600))))))
          (is (= [5 599 599 601 730] (map :tick (store/acts conn))))
          (testing "recent input counts stop at the observed tick and count a batch once"
            (is (= [] (store/recent-inputs conn 4 2)))
            (is (= [{:tick 599 :recorded 2}] (store/recent-inputs conn 599 1)))
            (is (= [{:tick 5 :recorded 1} {:tick 599 :recorded 2}] (store/recent-inputs conn 600 2))))
          (is (= "ada" (:actor (first (store/acts conn)))))
          (store/close! conn))))))

(deftest a-state-that-could-not-be-saved-changes-nothing
  (with-simulation
    (fn [open]
      (let [conn (open)
            there (run! conn (store/resume conn advance) 1250 {5 ["a"] 1250 ["b"]} :keep? false)
            again (store/resume conn advance)]
        (is (= [1250 1251] [(:tick again) (count (:past again))]) "all of it ran again")
        (is (store/same? (:state there) (:state again)))
        (store/close! conn)))))

(deftest a-copy-shares-the-past-and-nothing-after
  (with-simulation
    (fn [open]
      (let [main (open)
            there (run! main (store/resume main advance) 700 {10 ["a"] 650 ["b"]})
            {:keys [conn id]} (store/copy! main main {:tick 640 :state (:state (store/resume main advance 640)) :facts {:from 0}})]
        (is (= [10] (map :tick (store/acts conn))) "it doesn't know what was done later")
        (run! conn (store/resume conn advance) 700 {641 ["c"]})
        (is (= [10 641] (map :tick (store/acts conn))))
        (is (= [{:tick 10 :recorded 1} {:tick 641 :recorded 1}] (store/recent-inputs conn 700 8)))
        (is (= [10 650] (map :tick (store/acts main))) "and the first one doesn't notice")
        (is (store/same? (:state there) (:state (store/resume main advance 700))))
        (testing "a copy of a copy"
          (let [second (store/copy! main conn {:tick 641 :state (:state (store/resume conn advance 641)) :facts {:from id}})]
            (is (= [10 641] (map :tick (store/acts (:conn second)))))
            (store/close! (:conn second))))
        (store/close! conn)
        (store/close! main)
        (testing "both are found again"
          (let [main (open)
                [{:keys [branch]} & more] (store/copies main)
                conn (store/open-copy! main branch)]
            (is (= [{:id 2 :from 1}] (map #(select-keys % [:id :from]) more)))
            (is (= [[10 "a"] [641 "c"]] (:log (:state (store/resume conn advance)))))
            (store/close! conn) (store/close! main)))))))

(deftest what-does-not-change-is-stored-once
  (let [{:keys [known blobs parts]} (store/pack (begin))
        again (store/pack (assoc (begin) :pool (first (known :pool)) :trail 1) known)]
    (is (= [2 1] (map count [blobs parts])) "the pool and the rest")
    (is (= parts (:parts again)))
    (is (= #{(:root again) (first parts)} (set (keys (:blobs again)))) "nothing was written yet")
    (is (identical? (first (known :pool)) (:pool (:state again)))))
  (testing "states of every shape"
    (doseq [state [nil 1 [1 2] #{3 1} "a" {} {1 {:a nil}} {[1 2] (vec (range 2000)) "b" '(1 2)}]]
      (is (= state (:state (store/pack state))))
      (is (= (:root (store/pack state)) (:root (store/pack (:state (store/pack state))))))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"plain data" (store/pack {:f inc}))))

(deftest what-was-packed-before-is-saved-too
  (with-simulation
    (fn [open]
      (let [conn (open)
            large (assoc (begin) :pool (vec (range 3000)))
            {:keys [state known]} (store/pack large)
            again (store/pack state known)
            _ (store/save! conn {:tick 600 :state (:state again) :known (:known again)})
            there (store/resume conn advance)]
        (is (= [600 large] [(:tick there) (:state there)]) "with the parts that only the first pack saw")
        (is (= 1 (count (:blobs (store/pack (:state there) (:known there))))) "and from then on they are known")
        (store/close! conn)))))

(deftest a-damaged-state-is-run-again-from-an-earlier-one
  (with-simulation
    (fn [open]
      (let [conn (open)
            there (run! conn (store/resume conn advance) 1200 {5 ["a"] 900 ["b"]})
            _ (store/save! conn (assoc there :running? false))
            [state] (first (d/q '[:find ?s :where [?e :save/tick 1200] [?e :save/state ?s]] @conn))]
        (k/bassoc (:store @conn) state (.getBytes "nothing") {:sync? true})
        (let [again (store/resume conn advance)]
          (is (= [1200 false 601] [(:tick again) (:running? again) (count (:past again))]))
          (is (store/same? (:state there) (:state again))))
        (store/close! conn)))))

(deftest rules-that-fail-end-the-way-back
  (with-simulation
    (fn [open]
      (let [conn (open)]
        (run! conn (store/resume conn advance) 20 {20 ["a"]})
        (let [{:keys [tick failure running?]} (store/resume conn (fn [t s a] (if (= t 7) (throw (ex-info "No" {})) (advance t s a))))]
          (is (= [6 "No" false] [tick (ex-message failure) running?])))
        (store/close! conn)))))

(deftest a-copy-can-be-changed-and-deleted
  (with-simulation
    (fn [open]
      (let [main (open)
            copy! #(let [made (store/copy! main main {:tick 0 :state %2 :facts {:name %1 :by "ada"}})] (store/close! (:conn made)) made)
            there (run! main (store/resume main advance) 40 (into {} (map #(vector % ["a"])) (range 1 41)))
            [one two] [(copy! "One" (begin)) (copy! "Two" (assoc (begin) :pool (vec (range 7000))))]
            files #(count (filter (fn [f] (.isFile ^java.io.File f)) (file-seq (io/file (get-in @main [:config :store :path])))))]
        (store/change-copy! main 1 {:kept? true :facts {:name "First" :by "ada"}})
        (is (= [["First" "ada" true] ["Two" "ada" false]] (map (juxt :name :by :kept?) (store/copies main))))
        (is (every? inst? (map :used (store/copies main))))
        (store/delete-copy! main two)
        (is (= [1] (map :id (store/copies main))))
        (let [before (files)]
          (is (pos? (store/collect! main)))
          (is (< (files) (quot before 3))))
        (is (= 3 (:id (copy! "Three" (begin)))) "a link to the second one never shows another")
        (testing "what a crash leaves of a copy is removed"
          (versioning/branch! main :db :copy-lost)
          (store/close! main)
          (let [main (open)]
            (is (= #{:db (:branch one) (:branch (second (store/copies main)))} (set (versioning/branches main))))
            (is (store/same? (:state there) (:state (store/resume main advance))) "and nothing else is gone")
            (let [conn (store/open-copy! main (:branch one))]
              (is (= (begin) (:state (store/resume conn advance))))
              (store/close! conn))
            (store/close! main)))))))

(deftest collection-keeps-the-branch-set-stable
  (with-simulation
    (fn [open]
      (let [main (open)
            create versioning/branch!
            remove-branch versioning/delete-branch!
            collect d/gc-storage
            held? #(Thread/holdsLock main)
            finished? (atom false)
            sweep (fn [conn cutoff]
                    (is (held?) "the mark starts with a stable branch set")
                    (let [first? (atom true)]
                      (reify
                        clojure.lang.IPending
                        (isRealized [_] @finished?)
                        clojure.lang.IDeref
                        (deref [_]
                          (is (held?) "the same lock covers completion after interruption")
                          (when (compare-and-set! first? true false) (throw (InterruptedException.)))
                          (let [tick (future
                                       (store/record! main 1 [{:value "a" :actor "ada"}])
                                       (store/save! main {:tick 1 :state (advance 1 (begin) ["a"])})
                                       :saved)]
                            (is (= :saved (deref tick 10000 :timeout))))
                          (let [removed @(collect conn cutoff)]
                            (reset! finished? true)
                            removed)))))]
        (try
          (with-redefs [versioning/branch! (fn [& args]
                                             (is (held?) "publication owns the simulation lock")
                                             (apply create args))
                        versioning/delete-branch! (fn [& args]
                                                    (is (held?) "deletion owns the same lock")
                                                    (apply remove-branch args))
                        d/gc-storage sweep]
            (let [copy (store/copy! main main {:tick 0 :state (begin) :facts {}})]
              (store/close! (:conn copy))
              (is (thrown? InterruptedException (store/collect! main)))
              (is @finished?)
              (is (= [[1 "a"]] (:log (:state (store/resume main advance)))))
              (store/delete-copy! main copy)
              (is (= [] (store/copies main)))))
          (finally (store/close! main)))))))
