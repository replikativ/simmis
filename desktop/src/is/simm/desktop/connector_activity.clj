(ns is.simm.desktop.connector-activity
  "Only fixed, server-selected stages and outcomes enter measurements.
   Count completed attempts. A missing next step does not mean failure."
  (:require [is.simm.desktop.incident :as incident]
            [replikativ.metrics :as metrics]))

(defn- outcome [{:keys [error publication] result :outcome}]
  (cond
    error (or (#{:busy :declined :login :denied :changed} error) :unavailable)
    publication (or (#{:synced :unverified :conflict :awaiting-upload} publication) :unknown)
    result (or (#{:created :rejected} result) :unknown)
    :else :ok))

(defn measure! [stage f]
  (let [stage (or (incident/stages stage) :unknown)
        start (System/nanoTime)
        record! (fn [result]
                  (try
                    (metrics/inc! :simmis_connector_operations_total {:stage stage :outcome result})
                    (metrics/observe! :simmis_connector_operation_seconds {:stage stage}
                                      (/ (- (System/nanoTime) start) 1e9))
                    (catch Exception _ nil)))]
    (try
      (let [reply (f)]
        (record! (outcome reply))
        reply)
      (catch Exception e
        (record! :failed)
        (incident/report! stage nil e)
        (throw e)))))
