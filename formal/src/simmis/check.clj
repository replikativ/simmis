(ns simmis.check
  (:require [ansatz.core :as a]
            [clojure.test :refer [deftest is run-tests successful?]]
            [simmis.model :as m]
            [is.simm.desktop.sync.observation :as observation]
            [simmis.proof]))

(deftest kernel
  (doseq [theorem '[same-prefix observation-trace observed-progress dispatch-requires-authority fork-isolated claimed-stays-claimed slot-at-most-once acceptance-requires-review]]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env
                        (ansatz.kernel.Name/fromString (str theorem))))
        (str theorem))))

(deftest publication-order
  ;; Include commits already waiting for acknowledgement and commits
  ;; between the two reads, including several complete publications.
  (doseq [p (range 5) first-db (range p (+ p 2)) db (range first-db (+ first-db 5))]
    (is (= (= p db) (m/no-successor p db))))
  ;; Reversing the reads can pass the guard with a newer fold.
  (is (m/no-successor 2 1)))

;; JVM constructors use positional tags in declaration order.
(defn- replace-view [allowed] [0 allowed])
(defn- snapshot [stamp v] [1 stamp v])
(defn- delta [stamp base v] [2 stamp base v])
(defn- policy [allowed] [0 allowed])
(def fork [1])
(defn- dispatch [stamp] [2 stamp])

(def empty-view {:epoch 0 :allowed false :shown false :origin 0 :basis 0})
(def live {:generation 0 :live true :right true :count 0})

(deftest pinned-resource
  (let [shown (m/observe-all empty-view [(replace-view true) (snapshot 1 8)])
        withdrawn (m/observe shown (replace-view false))
        restored (m/observe withdrawn (replace-view true))
        fresh (m/observe restored (snapshot 3 1))]
    (is (:shown shown))
    (is (false? (:shown withdrawn)))
    (is (= withdrawn (m/observe withdrawn (snapshot 2 100))))
    (is (= restored (m/observe-all restored [(snapshot 1 99) (delta 1 99 100)
                                            (delta 3 0 1)])))
    (is (= [3 1 true] ((juxt :origin :basis :shown) fresh)))
    (is (= fresh (m/observe-all fresh [(snapshot 1 99) (snapshot 3 0) (delta 3 2 5)])))
    (is (= 5 (:basis (m/observe fresh (delta 3 1 5)))))
    ;; A reused epoch would accept that delayed packet. The host must rotate it.
    (is (:shown (m/observe (assoc restored :epoch 1) (snapshot 1 99))))))

(deftest desktop-observation
  ;; A poll has one successor. Label two opaque content identities by
  ;; their position in this trace, never by comparing the hashes.
  (let [first (m/observe-all empty-view [(replace-view true) (snapshot 1 1)])
        old (observation/remember {:directory [] :loaded {"r" {:chat [1]}}
                                   :view-heads {:directory "d" :chats {"r" {:all "a"}}}})
        next (m/observe first (delta 1 1 2))
        rejoined (m/observe-all next [(replace-view false) (replace-view true)])]
    (doseq [[state prior] [[first old] [rejoined nil]]
            issued [1 2 3]
            [base token] [[1 "a"] [2 "b"]]]
      (let [expected (m/observe state (delta issued base 2))
            received (observation/receive (:epoch state) issued prior
                                          {:directory {:retain "d"}
                                           :loaded {"r" {:chat {:retain token :append 2}}}})]
        (is (= (not= state expected) (= [1 2] (get-in received [:loaded "r" :chat]))))))
    (is (= (:shown (m/observe rejoined (snapshot 3 1)))
           (some? (observation/receive 3 3 nil {:directory [] :loaded {}}))))))

(deftest queued-dispatch
  (let [charged (m/admit live (dispatch 0))
        denied (m/admit charged (policy false))
        renewed (m/admit denied (policy true))]
    (is (= 1 (:count charged)))
    (is (= denied (m/admit denied (dispatch 1))))
    (is (= renewed (m/admit renewed (dispatch 0))))
    (is (= 2 (:count (m/admit renewed (dispatch 2)))))
    (is (= 1 (:count (m/run-host renewed [fork (policy true) (dispatch 4)
                                          fork (policy true) (dispatch 6)]))))))

(deftest occurrence-receipts
  (let [attempts [(dispatch 0) (policy false) (policy true) (dispatch 2)]
        fresh [(policy false) (dispatch 1) (policy true) (dispatch 0)]]
    ;; A fresh permission check alone admits the same work twice.
    (is (= 2 (:count (m/run-host live attempts))))
    (is (= 1 (:count (m/replay-slot live attempts))))
    (is (zero? (:count (m/replay-slot live fresh))))
    (is (= 1 (:count (m/replay-slot live (conj fresh (dispatch 2))))))
    (is (zero? (:count (m/replay-slot live [fork (policy true) (dispatch 2)]))))))

(defn- cascade [successor allowance]
  ;; Deliver every event twice. Only a new admission generates a successor.
  ;; Stop the experiment at 50 even if a policy has no causal limit.
  (loop [receipts {} target :var slot 0]
    (if (or (= slot 50) (= allowance (count receipts)))
      receipts
      (let [key [slot target]
            before (get receipts key live)
            after (m/replay-slot before [(dispatch 0) (dispatch 0)])]
        (if (= (:count before) (:count after))
          receipts
          (recur (assoc receipts key after) (successor target) (inc slot)))))))

(deftest fresh-events-can-still-loop
  (doseq [successor [{:var :mira :mira :var} identity]]
    (is (= 50 (count (cascade successor nil))))
    (let [limited (cascade successor 3)]
      (is (= #{[0 :var] [1 (successor :var)] [2 :var]} (set (keys limited))))
      (is (every? #(= 1 (:count %)) (vals limited))))))

(defn -main []
  (let [result (run-tests 'simmis.check)]
    (shutdown-agents)
    (when-not (successful? result) (System/exit 1))))
