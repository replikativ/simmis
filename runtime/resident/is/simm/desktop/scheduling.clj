(ns is.simm.desktop.scheduling
  "The instance owns the dispatcher. Only opening a room creates a place in
   the rotation. Measure submission to worker entry, never task completion."
  (:require [org.replikativ.spindel.dispatch :as dispatch])
  (:import [java.util.concurrent ConcurrentHashMap Executor]
           [java.util.concurrent.atomic LongAdder]))

(defn- measured [^Executor executor ^ConcurrentHashMap pending ^LongAdder started ^LongAdder delay-ns]
  (reify Executor
    (execute [_ work]
      (java.util.Objects/requireNonNull work)
      (let [ticket (Object.) start (System/nanoTime)]
        (.put pending ticket start)
        (try
          (.execute executor
                    (fn []
                      (.remove pending ticket)
                      (.add delay-ns (- (System/nanoTime) start))
                      (.increment started)
                      (.run ^Runnable work)))
          (catch Throwable t
            (.remove pending ticket)
            (throw t)))))))

(defn with-dispatcher [serve]
  (with-open [dispatcher (dispatch/dispatcher)]
    (let [pending (ConcurrentHashMap.) started (LongAdder.) delay-ns (LongAdder.)]
      (serve {:executor! #(measured (dispatch/account dispatcher) pending started delay-ns)
              :stats (fn []
                       (let [now (System/nanoTime)]
                         {:queued (.size pending)
                          :oldest (/ (- now (reduce min now (.values pending))) 1e9)
                          :started (.sum started) :delay (/ (.sum delay-ns) 1e9)}))}))))
