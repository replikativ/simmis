(ns is.simm.desktop.diagnostics
  "One optional local diagnostic journal per server JVM."
  (:require [replikativ.logging.diagnostics :as diagnostics]
            [replikativ.logging.journal :as journal]
            [taoensso.trove :as trove]))

(defn start! [dir]
  (let [previous trove/*log-fn*
        writer (journal/start! dir)]
    (try
      (let [handler (diagnostics/handler
                     {:next previous
                      :sinks [(:sink writer)]
                      :levels #{:warn :error :fatal}
                      :fields {:stage #{:restore :prepare :hire :checkpoint :request :reply :post :acknowledge
                                        :execute :record :publish :settle :evaluate :proposal :discard :schedule}
                               :reason #{:stale :denied :missing :conflict :busy :limit :timeout :io :unknown}
                               :exception #{"java.io.IOException" "java.net.SocketTimeoutException"
                                            "java.util.concurrent.TimeoutException" "clojure.lang.ExceptionInfo"}}})]
        (trove/set-log-fn! (:log-fn handler))
        {:stats #(assoc ((:stats writer)) :handler-failures (:failures ((:stats handler))))
         :stop! (fn []
                  (trove/set-log-fn! previous)
                  (when-not ((:stop! writer))
                    (binding [*out* *err*] (println "Diagnostic writer still draining at shutdown"))))})
      (catch Throwable t
        ((:stop! writer))
        (throw t)))))
