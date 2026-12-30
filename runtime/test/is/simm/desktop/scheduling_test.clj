(ns is.simm.desktop.scheduling-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.runtime.host :as host]
            [is.simm.desktop.scheduling :as scheduling]
            [org.replikativ.spindel.core :as sp])
  (:import [java.util.concurrent Executor RejectedExecutionException]
           [java.util.concurrent.atomic LongAdder]))

(deftest a-fork-submits-through-its-rooms-account
  (let [late (scheduling/with-dispatcher
              (fn [{:keys [executor! stats]}]
                (let [account (executor!)
                      root (ctx/world {:executor account})]
                  (try
                    (is (not (identical? account (executor!))))
                    (let [child (ctx/fork-world! root)
                          before (:started (stats))]
                      (try
                        (is (= :run (sp/with-world child (sp/value (sp/task (host/blocking :run))))))
                        (is (< before (:started (stats))))
                        (finally
                          (sp/release-world! child)
                          (is (sp/await-complete child 5000 false)))))
                    (finally
                      (sp/release-world! root)
                      (is (sp/await-complete root 5000 false))))
                  (fn []
                    (is (thrown? RejectedExecutionException (.execute ^Executor account (fn []))))
                    (is (zero? (:queued (stats))))))))]
    (late)))

(deftest queued-until-entry
  (let [held (atom nil)
        pending (java.util.concurrent.ConcurrentHashMap.)
        started (LongAdder.) duration (LongAdder.)
        executor (#'scheduling/measured (reify Executor (execute [_ f] (reset! held f)))
                                       pending started duration)]
    (.execute ^Executor executor (fn [] (is (.isEmpty pending)) (is (= 1 (.sum started)))))
    (is (= 1 (.size pending)))
    (is (zero? (.sum started)))
    (.run ^Runnable @held)
    (is (<= 0 (.sum duration)))))
