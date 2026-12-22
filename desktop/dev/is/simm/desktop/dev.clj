(ns is.simm.desktop.dev
  "Interactive local desktop. The launcher retains the profile lock."
  (:require [clojure.main :as main]
            [clojure.test :as test]
            [is.simm.desktop.server :as server]))

(defn check! [ns-sym]
  (require ns-sym :reload)
  (test/run-tests ns-sym))

(defn -main [path port]
  ;; Use the production lifecycle and shutdown hook. EOF closes the server.
  (let [server (future
                 (try (server/-main path port)
                      (catch Throwable t
                        (.printStackTrace t)
                        (System/exit 1))))]
    (main/repl :init #(in-ns 'is.simm.desktop.dev))
    (System/exit (if (future-done? server) 1 0))))
