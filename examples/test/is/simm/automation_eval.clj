(ns is.simm.automation-eval
  "Repeat production-path automation tests in disposable rooms. Uses the
   test provider only. Timings include room initialization and recovery."
  (:require [clojure.test :as t]
            [is.simm.desktop.model-turn-test :as turns]
            [is.simm.desktop.files-test :as files]
            [is.simm.desktop.wiki-test :as wiki]
            [is.simm.reference-memory-test :as reference]))

(def traces
  {:scheduled #'turns/wiki-follows-room-after-activation
   :graph-update #'turns/scheduled-wiki-uses-published-neighborhood
   :snapshots #'turns/query-published-memories-in-an-assignment
   :adoption #'turns/selected-wiki-synthesis
   :temporal #'files/portable-links-and-temporal-renames
   :alignment #'wiki/evidence-and-references-travel-as-one-cut
   :lookup #'reference/separate-versioned-reference-memory})

(defn run-traces [repetitions]
  (assert (and (integer? repetitions) (<= 1 repetitions 20)))
  (vec
   (for [rep (range repetitions) [id v] traces]
     (binding [t/*report-counters* (ref t/*initial-report-counters*)]
       (let [start (System/nanoTime)]
         (t/test-vars [v])
         (let [{:keys [test pass fail error] :as counters} @t/*report-counters*]
           {:trace id :repetition rep :checks counters
            :passed? (and (= 1 test) (pos? pass) (zero? (+ fail error)))
            :elapsed-ms (quot (- (System/nanoTime) start) 1000000)}))))))

(defn -main [file & [n]]
  (try
    (let [rows (run-traces (parse-long (or n "1")))]
      (spit file (pr-str rows))
      (when-not (every? :passed? rows)
        (throw (ex-info "Automation regression" {:file file}))))
    (finally (shutdown-agents))))
