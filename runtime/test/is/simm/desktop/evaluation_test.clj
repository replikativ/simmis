(ns is.simm.desktop.evaluation-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.run :as run]
            [is.simm.desktop.evaluation :as evaluation]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- reason [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- run-ids [desk]
  (set (map :run/id (run/runs (:control desk)))))

(deftest exact-nested-evidence-and-recovery
  (let [root (.toFile (Files/createTempDirectory "simmis-eval-" (make-array FileAttribute 0)))
        actor (str (random-uuid))
        command (str (random-uuid))
        open (fn [f]
               (ledger/with-studio root
                 (fn [room]
                   (ops/with-workspace room nil actor {actor "Reviewer"} nil (constantly nil) f))))]
    (try
      (let [before
            (open
             (fn [desk]
               (is (= {:history [] :report nil} (evaluation/read-report desk nil)))
               (is (nil? (d/entity @(:conn desk) [:db/ident :simmis.eval/command])))
               (is (= :invalid (reason #(evaluation/run! desk actor "not-a-command"))))
               ;; Drop the first publication after native certification. No
               ;; result can leak through latest, even though the Scorecard exists.
               (with-redefs-fn
                 {#'evaluation/publish! (fn [& _] (throw (ex-info "interrupted" {:reason :offline})))}
                 #(is (= :offline (reason (fn [] (evaluation/run! desk actor command))))))
               (is (= 1 (count (experiment/scorecards (:control desk)))))
               (is (= {:history [] :report nil} (evaluation/read-report desk nil)))
               (is (= 9 (count (run-ids desk))))
               (run-ids desk)))
            {:keys [report receipt] :as response}
            (open
             (fn [desk]
               (is (= command (:interrupted (evaluation/status desk nil))))
               (is (= :conflict (reason #(evaluation/run! desk "other" command))))
               (let [result (evaluation/run! desk actor command)]
                 (is (= before (run-ids desk)))
                 result)))
            id (:id report)
            details (:attempts report)
            nested (filter #(= "screened" (:candidate %)) details)
            workers (keep :id (mapcat :steps nested))]
        (is (= {:command command :scorecard id} receipt))
        (is (= {"signup" 2 "screened" 3} (into {} (map (juxt :candidate :passed)) (:rows report))))
        (is (= 6 (count details)))
        (is (= 3 (count (set workers))))
        (is (= before (set (map parse-uuid (concat (map :id details) workers)))))
        (is (every? #(= "discarded" (:settlement %)) details))
        (is (= ["withdrawn"] (mapv :case (remove :passed details))))
        (is (every? (comp zero? :cost-usd) (concat [report] (:rows report) details)))
        (is (false? (get-in report [:comparison :comparisons 0 :decidable?])))
        (open
         (fn [desk]
           (is (nil? (:interrupted (evaluation/status desk nil))))
           (is (= id (get-in (evaluation/submit! desk actor command) [:receipt :scorecard])))
           (is (nil? (:worker @(:evaluation desk))))
           (is (= response (evaluation/run! desk actor command)))
           (is (= report (:report (evaluation/read-report desk id))))
           (is (= :missing (reason #(evaluation/read-report desk (str (random-uuid))))))
           (is (= before (run-ids desk)))
           (let [next-id (get-in (evaluation/run! desk actor (str (random-uuid))) [:report :id])]
             (is (not= id next-id))
             (is (= [next-id id] (mapv :id (:history (evaluation/read-report desk nil)))))
             (is (= next-id (get-in (evaluation/read-report desk nil) [:report :id])))
             (is (= report (:report (evaluation/read-report desk id))))
             (is (= 18 (count (run-ids desk)))))))
        (ledger/with-private root (str (random-uuid)) "Other room"
          (fn [room]
            (ops/with-workspace room nil actor {actor "Reviewer"} nil (constantly nil)
                                (fn [desk] (is (= :missing (reason #(evaluation/read-report desk id)))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))
