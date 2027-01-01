(ns is.simm.desktop.incident
  "Operational failures. Never pass exception text or arbitrary ex-data to a sink."
  (:require [replikativ.logging :as log]
            [replikativ.metrics :as metrics]))

(def stages
  #{:notify :restore :prepare :hire :checkpoint :handover :request :reply :post :acknowledge
    :provider :tool :execute :record :publish :settle :evaluate :proposal :discard :schedule
    :evidence :receipt :record-result :usage :unknown
    :connect :callback :connection-check :disconnect :calendar-copy
    :mirror-remove :mirror-export :mirror-copy :mirror-schedule-start :mirror-schedule-stop
    :mirror-browse :mirror-select :mirror-preview :mirror-refresh :mirror-scheduled
    :mirror-propose :mirror-publish :mirror-manual :mirror-resolve :mirror-download
    :mirror-schedule-read :mirror-schedule-write :mirror-upload :mirror-verify :mirror-status})

(def reasons #{:stale :denied :missing :conflict :busy :limit :timeout :io :unknown})

(defn report! [stage run e]
  (let [stage (or (stages stage) :unknown)
        reason (or (reasons (:reason (ex-data e)))
                   (cond
                     (or (instance? java.net.SocketTimeoutException e)
                         (instance? java.util.concurrent.TimeoutException e)) :timeout
                     (instance? java.io.IOException e) :io
                     :else :unknown))]
    (try
      (metrics/inc! :simmis_operation_failures_total {:stage stage :reason reason})
      (catch Exception _ nil))
    (try
      ;; An unwritten usage interval still needs the ErrorsInLog alert.
      (log/log (if (= :usage stage) :error :warn) ::failure "Operation failed"
               (cond-> {:stage stage :reason reason :exception (.getName (class e))}
                 (uuid? run) (assoc :run run)
                 (string? run) (assoc :run (parse-uuid run))))
      (catch Exception _ nil))))

(defn at!
  "Report a failed operation once, then let its caller handle the original error."
  [stage run f]
  (try (f)
       (catch Throwable e
         (report! stage run e)
         (throw e))))
