(ns is.simm.desktop.incident
  "Operational failures. Never pass exception text or arbitrary ex-data to a sink."
  (:require [replikativ.logging :as log]
            [replikativ.metrics :as metrics]))

(defn report! [stage run e]
  (let [reason (or (#{:stale :denied :missing :conflict :busy :limit :timeout :io} (:reason (ex-data e)))
                   (cond
                     (or (instance? java.net.SocketTimeoutException e)
                         (instance? java.util.concurrent.TimeoutException e)) :timeout
                     (instance? java.io.IOException e) :io
                     :else :unknown))]
    (try
      (metrics/inc! :simmis_operation_failures_total {:stage stage :reason reason})
      (log/warn ::failure "Room operation failed"
                (cond-> {:stage stage :reason reason :exception (.getName (class e))}
                  (uuid? run) (assoc :run run)
                  (string? run) (assoc :run (parse-uuid run))))
      (catch Exception _ nil))))
