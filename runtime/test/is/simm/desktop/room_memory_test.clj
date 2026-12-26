(ns is.simm.desktop.room-memory-test
  "How much of the server's memory the code of agents may keep in a room."
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.room.capacity :as capacity]
            [dvergr.sandbox :as sandbox]
            [dvergr.sandbox.interpreters :as interpreters]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.programs :as programs]))

(defn- use-of [host actor room & [of]]
  (get-in (ops/invoke! host actor :workspace {:room room}) [:memory-use (or of :heap)]))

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

(deftest programs-that-keep-running-have-a-limit-of-their-own
  (let [megabyte 1048576 made (atom {}) ended (atom 0)] ; account -> megabytes, as machines would have it
    (with-redefs [programs/installed (delay ["python"]) programs/in-bubblewrap (delay ["python"])]
      (try
        (capacity/provide! :programs {:usage #(some->> (@made %) (* megabyte) (hash-map :held (* 30 megabyte) :limit))
                                      :set-limit! (fn [account bytes] (swap! made assoc account (quot (or bytes (* 700 megabyte)) megabyte)))
                                      :close! #(swap! made dissoc %) :name "Memory of programs" :advice "End some."})
        (c/with-company
          (fn [{:keys [admin open]}]
            (open
             (fn [host]
               (let [sam (c/add-person! host admin "Sam") room (c/room! host sam "One")
                     choose! #(do! host sam :set-programs (merge {:room room} %))
                     programs-of #((juxt :held :limit :own?) (use-of host sam room :programs))]
                 (is (:receipt (do! host admin :allow-programs {:enabled true})))
                 (testing "only on a server that can"
                   (is (= :invalid (refused host sam :set-programs {:room room :programs ["python"] :keep_running true}))))
                 (programs/keep-in! {:end! (fn [_] (swap! ended inc)) :forget! identity :memory (* 700 megabyte)})
                 (testing "only where the owner wants it"
                   (choose! {:programs ["python"]})
                   (is (= [nil nil nil] (programs-of)))
                   (is (empty? @made))
                   (choose! {:programs ["python"] :keep_running true})
                   (is (= [30 700 false] (programs-of)))
                   (choose! {:programs ["python"]})
                   (is (= [30 700 false] (programs-of)) "the choice stays when a command does not name it")
                   (is (:keep-programs? (c/entry host sam room))))
                 (testing "an admin limits it, apart from the code"
                   (do! host admin :set-room-memory {:of "programs" :megabytes 500})
                   (is (= [30 500 false] (programs-of)))
                   (do! host admin :set-room-memory {:of "programs" :megabytes 200 :room room})
                   (is (= [30 200 true] (programs-of)))
                   (is (false? (:own? (use-of host sam room))))
                   (is (= :denied (refused host sam :set-room-memory {:of "programs" :megabytes 900 :room room}))))
                 (testing "programs end when the owner or an admin no longer wants them"
                   (reset! ended 0)
                   (choose! {:programs ["python"] :keep_running false})
                   (is (= 1 @ended))
                   (is (= [nil nil nil] (programs-of)))
                   (choose! {:programs ["python"] :keep_running true})
                   (do! host admin :allow-programs {:enabled false})
                   (is (< 1 @ended))
                   (is (= [nil nil nil] (programs-of))))
                 (testing "never in bubblewrap what the owner wants in a machine"
                   (do! host admin :allow-programs {:enabled true})
                   (is (= ["python"] (:programs (c/entry host sam room))))
                   (programs/keep-in! nil)
                   (is (= [] (:programs (c/entry host sam room))))))))))
        (finally (programs/keep-in! nil) (capacity/provide! :programs nil))))))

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
