(ns simmis.check
  (:require [ansatz.core :as a]
            [clojure.test :refer [deftest is run-tests successful?]]
            [simmis.model :as m]
            [simmis.proof]))

(deftest kernel
  (doseq [theorem '[observation-trace observed-progress dispatch-requires-authority fork-isolated]]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env
                        (ansatz.kernel.Name/fromString (str theorem))))
        (str theorem))))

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

(defn -main []
  (let [result (run-tests 'simmis.check)]
    (shutdown-agents)
    (when-not (successful? result) (System/exit 1))))
