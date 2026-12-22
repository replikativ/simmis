(ns is.simm.desktop.sync.channel-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.sync.channel :as channel]))

(deftest updates-between-subscription-and-snapshot-are-visible
  (let [stream (channel/stream)
        read! #(channel/observe! stream %1 0 %2)
        snapshot (read! nil (fn [] (channel/invalidate! stream) {:position 1}))
        caught-up (read! (:cursor snapshot) (constantly {:position 2}))]
    (is (= 1 (:position snapshot)))
    (is (= 2 (:position caught-up)))
    (is (not= (:cursor snapshot) (:cursor caught-up)))
    (is (:paused? (read! (:cursor caught-up) (constantly {:position 2 :paused? true}))))))

(deftest one-change-wakes-all-previous-observers
  (let [stream (channel/stream)
        cursor (:cursor @stream)
        observers (repeatedly 3 #(future (channel/observe! stream cursor 1000 (constantly {:position 2}))))]
    (doall observers)
    (channel/invalidate! stream)
    (is (= [2 2 2] (mapv #(:position (deref % 2000 nil)) observers)))))
