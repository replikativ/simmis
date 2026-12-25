(ns is.simm.desktop.room-memory-test
  "How much of the server's memory the code of agents may keep in a room."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.operations :as ops]))

(defn- use-of [host actor room]
  (:memory-use (ops/invoke! host actor :workspace {:room room})))

(defn- limits [host actor rooms] (mapv #(:limit (use-of host actor %)) rooms))

(deftest an-admin-limits-the-memory-of-rooms
  (c/with-company
    (fn [{:keys [admin open]}]
      (let [quarter (quot (.maxMemory (Runtime/getRuntime)) (* 4 1048576)) made (atom nil)]
        (open
         (fn [host]
           (let [sam (c/add-person! host admin "Sam") rooms [(c/room! host sam "One") (c/room! host sam "Two")]
                 limit! (fn [args] (do! host admin :set-room-memory args) (limits host sam rooms))]
             (reset! made [sam rooms])
             (is (= [quarter quarter] (limits host sam rooms)))
             (testing "for every room, for one, and back"
               (is (= [500 500] (limit! {:megabytes 500})))
               (is (= [100 500] (limit! {:megabytes 100 :room (first rooms)})))
               (is (= [true false] (mapv #(:own? (use-of host sam %)) rooms)))
               (is (= [100 quarter] (limit! {})))
               (is (= [quarter quarter] (limit! {:room (first rooms)}))))
             (testing "a new room has it at once"
               (limit! {:megabytes 400})
               (is (= [400] (limits host sam [(c/room! host sam "Three")]))))
             (testing "nobody else decides, and nothing senseless is kept"
               (is (= :denied (refused host sam :set-room-memory {:megabytes 9000 :room (first rooms)})))
               (is (= :invalid (refused host admin :set-room-memory {:megabytes 0})))
               (is (= :missing (refused host admin :set-room-memory {:megabytes 100 :room (c/id)}))))
             (limit! {:megabytes 100 :room (first rooms)}))))
        (testing "after a restart"
          (open (fn [host] (let [[sam rooms] @made] (is (= [100 400] (limits host sam rooms)))))))))))

(deftest people-see-that-a-room-is-full
  (let [woken (atom #{})]
    (c/with-company {:wake! #(swap! woken conj %)}
      (fn [{:keys [admin open]}]
        (open
         (fn [host]
           (let [room (c/room! host admin "Data") desk ((:lookup host) room) world (:ctx (:control desk))
                 ctx (interpreters/register! (sandbox/create-interpreter) world {:policy :copy})
                 ev (fn [code] (let [p (promise)]
                                 (.start (Thread/ofVirtual) #(deliver p (sandbox/eval-code ctx code :timeout-ms 50000)))
                                 (deref p 60000 ::timeout)))
                 level (fn [] (System/gc) (Thread/sleep 300) (:level (use-of host admin room)))]
             (do! host admin :set-room-memory {:megabytes 64 :room room})
             (is (= :ok (level)))
             (reset! woken #{})
             (let [results (doall (for [i (range 8)] (do (level) (ev (str "(def big" i " (vec (range 500000)))")))))]
               (is (= [true false] (mapv :success [(first results) (last results)]))))
             (is (#{:low :full} (level)))
             (is (contains? @woken admin) "their view is refreshed")
             (ev (str "(do" (apply str (for [i (range 8)] (str " (def big" i " nil)"))) ")"))
             (is (= :ok (level))))))))))
