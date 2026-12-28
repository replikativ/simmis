(ns is.simm.desktop.dev
  "Interactive local desktop. The launcher retains the profile lock."
  (:require [clojure.main :as main]
            [clojure.test :as test]
            [is.simm.desktop.server :as server]
            [nrepl.server :as nrepl]))

(defn check! [ns-sym]
  (require ns-sym :reload)
  (test/run-tests ns-sym))

(defn -main [path port]
  ;; Editors and agents attach here, on the interface of the server.
  (when-let [nrepl-port (System/getenv "SIMMIS_NREPL_PORT")]
    (println "nREPL on port" (:port (nrepl/start-server :bind (or (System/getenv "SIMMIS_LISTEN") "127.0.0.1") :port (parse-long nrepl-port)))))
  ;; Use the production lifecycle and shutdown hook. EOF closes the server.
  (let [server (future
                 (try (server/-main path port)
                      (catch Throwable t
                        (.printStackTrace t)
                        (System/exit 1))))]
    (main/repl :init #(in-ns 'is.simm.desktop.dev))
    (System/exit (if (future-done? server) 1 0))))
