(ns is.simm.desktop.diagnostics-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.health :as health]
            [is.simm.desktop.incident :as incident]
            [replikativ.logging :as log]
            [replikativ.logging.journal :as journal]
            [taoensso.trove :as trove])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest independent-journals
  (let [root (.toFile (Files/createTempDirectory "journals" (make-array FileAttribute 0)))
        old trove/*log-fn*
        runs [(random-uuid) (random-uuid)]]
    (try
      (doseq [[id token] (map vector runs ["token" nil])]
        (let [dir (io/file root (str id))
              _ (.mkdir dir)
              {:keys [stats stop!]} (health/observe! token (str dir))
              service (health/service (str root) {:sessions (atom {}) :streams (atom {}) :diagnostic-stats stats} token)]
          (try
            (log/info ::ignored "routine")
            (log/warn ::failed {:stage :post :run id :reason :busy :body "sample"})
            (incident/report! :settle id (java.net.SocketTimeoutException. "do not copy this"))
            (incident/report! :acknowledge id (java.io.IOException. "do not copy this"))
            (incident/report! :arbitrary-stage id (ex-info "do not copy this" {:reason :arbitrary-reason}))
            (if token
              (let [[status text] (service "/prometheus" "Bearer token")]
                (is (= 200 status))
                (is (re-find #"simmis_diagnostics_up 1" text))
                (is (re-find #"simmis_diagnostics_capacity 1024" text))
                (is (re-find #"simmis_diagnostics_disk_free_bytes [0-9]+" text))
                (is (not (.contains text (str dir))))
                (is (re-find #"simmis_diagnostics_dropped_total 0" text))
                (is (re-find #"simmis_log_total.*diagnostics-test/failed" text))
                (is (re-find #"simmis_operation_failures_total.*timeout.*settle" text))
                (is (re-find #"simmis_operation_failures_total.*io.*acknowledge" text))
                (is (not (.contains text "arbitrary-")))
                (is (not (.contains text "do not copy this")))
                (is (not (.contains text (str id)))))
              (is (= 404 (first (service "/prometheus" nil)))))
            (finally (stop!)))
          (is (identical? old trove/*log-fn*))
          (is (= 4 (:written (stats))))))
      (doseq [id runs]
        (is (= [[id :post :busy nil] [id :settle :timeout nil]
                [id :acknowledge :io nil] [id :unknown :unknown nil]]
               (journal/project-reduce (io/file root (str id)) 0 Long/MAX_VALUE
                                    [[:run] [:stage] [:reason] [:body]] conj []))))
      (is (thrown? IllegalArgumentException (health/observe! "token" (str (io/file root "missing")))))
      (is (identical? old trove/*log-fn*))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))
