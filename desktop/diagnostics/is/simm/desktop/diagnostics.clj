(ns is.simm.desktop.diagnostics
  "One optional local diagnostic journal per server JVM."
  (:require [replikativ.logging.diagnostics :as diagnostics]
            [replikativ.logging.journal :as journal]
            [taoensso.trove :as trove]))

(defn start! [dir]
  (let [previous trove/*log-fn*
        capacity 1024
        writer (journal/start! dir :capacity capacity)]
    (try
      (let [handler (diagnostics/handler
                     {:next previous
                      :sinks [(:sink writer)]
                      :levels #{:warn :error :fatal}
                      :fields {:stage #{:restore :prepare :hire :checkpoint :request :reply :post :acknowledge
                                        :provider :tool :execute :record :publish :settle :evaluate :proposal :discard :schedule
                                        :connect :callback :connection-check :disconnect
                                        :mirror-remove :mirror-export :mirror-copy
                                        :mirror-schedule-start :mirror-schedule-stop
                                        :mirror-browse :mirror-select :mirror-preview :mirror-refresh
                                        :mirror-scheduled :mirror-propose :mirror-publish :mirror-manual :mirror-resolve
                                        :mirror-schedule-read :mirror-schedule-write
                                        :mirror-upload :mirror-verify :mirror-status :mirror-download}
                               :reason #{:stale :denied :missing :conflict :busy :limit :timeout :io :unknown}
                               :exception #{"java.io.IOException" "java.net.SocketTimeoutException"
                                            "java.util.concurrent.TimeoutException" "clojure.lang.ExceptionInfo"}}})]
        (trove/set-log-fn! (:log-fn handler))
        {:stats #(assoc ((:stats writer)) :capacity capacity :directory dir
                        :handler-failures (:failures ((:stats handler))))
         :stop! (fn []
                  (trove/set-log-fn! previous)
                  (when-not ((:stop! writer))
                    (binding [*out* *err*] (println "Diagnostic writer still draining at shutdown"))))})
      (catch Throwable t
        ((:stop! writer))
        (throw t)))))
