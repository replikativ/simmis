(ns is.simm.desktop.evaluation-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.run :as run]
            [is.simm.desktop.evaluation :as evaluation]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.files :as files]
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

(deftest reviewed-policy-is-pinned-and-recovered
  (let [root (.toFile (Files/createTempDirectory "simmis-policy-" (make-array FileAttribute 0)))
        actor (str (random-uuid))
        open (fn [f]
               (ledger/with-studio root
                 #(ops/with-workspace % nil actor {actor "Reviewer"} nil (constantly nil) f)))
        cmd #(str (random-uuid))
        choose (fn [desk request] (ops/invoke! desk actor :decide-workflow request))
        decision (fn [id] {:command (cmd) :basis 0 :scorecard id :decision "approved"})
        source "(defn main [x] (= [true false] [(:signed-up x) (:withdrawn x)]))"]
    (try
      (let [[accepted rejected]
            (open
             (fn [desk]
               (let [key (cmd)
                     {good :report} (evaluation/run! desk actor key {:source source})
                     {bad :report} (evaluation/run! desk actor (cmd) {:source "(defn main [_] nil)" :parent (:id good)})
                     yes (decision (:id good))
                     no (assoc (decision (:id bad)) :decision "rejected")]
                 (is (= 32 (reduce + (vals (get-in good [:ranking :population])))))
                 (is (some :resampled? (get-in good [:ranking :history])))
                 (is (= :conflict (reason #(evaluation/run! desk actor key {:source "different"}))))
                 (is (= (:id good) (get-in bad [:policy :parent])))
                 (is (some #(= "Invalid" (:actual %)) (:attempts bad)))
                 (is (= :invalid (:error (choose desk (decision (:id bad))))))
                 (is (:receipt (choose desk no)))
                 (is (:receipt (choose desk yes)))
                 (is (= :stale (:error (choose desk (decision (:id good))))))
                 [yes no])))]
        (open
         (fn [desk]
           (is (:receipt (choose desk accepted)))
           (is (:receipt (choose desk rejected)))
           (is (= (:scorecard accepted) (:installed @(:state desk))))
           (is (= 18 (count (run-ids desk))))
           (let [plan (get-in (evaluation/run! desk actor (cmd)) [:report :policy])]
             (is (= (:scorecard accepted) (:parent plan)))
             (is (= source (:source plan)))
             (is (pos? (:basis plan)))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest a-worker-citation-pins-the-published-source
  (let [root (.toFile (Files/createTempDirectory "simmis-citation-" (make-array FileAttribute 0)))
        actor (str (random-uuid))]
    (try
      (ledger/with-studio root
        (fn [room]
          (ops/with-workspace room nil actor {actor "Reviewer"} nil (constantly nil)
            (fn [desk]
              (files/with-stores root
                (fn [lookup]
                  (let [host (assoc desk :file-conn lookup :studio desk)
                        call (fn [op args] (ops/invoke! host actor op (assoc args :room "studio")))
                        conn (lookup "studio")
                        save (fn [text] (files/save! conn actor {:basis (files/head conn) :path "worker.clj"
                                                                 :command (str (random-uuid)) :text text}))
                        _ (save evaluation/starter)
                        revision (files/head conn)
                        _ (save "(defn main [_] nil)")
                        job (str (random-uuid))
                        uri (str "simmis:memory/studio/2/" revision "/worker.clj")
                        cmd {:command job :citation uri}]
                    (is (= :denied (:error (call :benchmark (assoc cmd :citation (str "simmis:memory/team/1/" revision "/worker.clj"))))))
                    (is (:receipt (call :benchmark cmd)))
                    (when-let [worker (:worker @(:evaluation desk))]
                      (is (not= :timeout (deref worker 60000 :timeout))))
                    (let [card (call :scorecard {})]
                      (is (= revision (get-in card [:report :policy :proof :revision])))
                      (is (= evaluation/starter (get-in card [:report :policy :source])))
                      (is (true? (get-in card [:report :screening-passed?])))
                      (is (nil? (:installed card)))
                      (is (= (get-in card [:report :id]) (get-in (call :benchmark cmd) [:receipt :scorecard])))))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest scenario-history-pages-by-submission-and-shows-current-review
  (let [rows (mapv #(hash-map :command (str %) :position % :op :experiment :parent (str (dec %))) (range 1 24))
        saved (reduce #'ops/fold ops/initial rows)
        page (ops/experiment-history saved nil)
        revised (reduce #'ops/fold saved
                        [{:command "review" :op :resolve :position 24 :proposal "3" :decision :rejected}
                         {:command "later" :op :experiment :position 25}])
        older (ops/experiment-history revised (:older page))]
    (is (= [] (:rows (ops/experiment-history ops/initial nil))))
    (is (= (range 23 3 -1) (map :position (:rows page))))
    (is (= 3 (:parent-position (last (:rows page)))))
    (is (= [3 2 1] (mapv :position (:rows older))))
    (is (= [:rejected 24] ((juxt :decision :decision-position) (first (:rows older)))))
    (is (nil? (:older older)))
    (is (= :invalid (reason #(ops/experiment-history revised 100))))))
