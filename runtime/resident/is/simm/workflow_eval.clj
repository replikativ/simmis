(ns is.simm.workflow-eval
  "Offline workflow comparisons over native Dvergr scorecards.
   Only explicit task/program changes or a model swap may vary."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.agent.episode :as episode]
            [dvergr.agent.experiment.comparison :as comparison]
            [dvergr.agent.experiment.runner :as runner]
            [dvergr.catalog.room :as room]
            [dvergr.catalog.room-run :as benchmark]
            [dvergr.ops :as ops]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as memory]
            [dvergr.catalog.dataset :as dataset]))

(defn- check [ok message]
  (when-not ok (throw (ex-info message {}))))

(defn from-memory
  "Read one reviewed workflows/<name>/ folder from an already authorized
   Memory snapshot. No provider, checker execution, funding or installation.
   The caller supplies the Memory after authorization, never a room name."
  [db name]
  (check (and (string? name) (re-matches #"[a-z0-9][a-z0-9-]*" name)) "Invalid workflow name")
  (let [snapshot (atom db)
        prefix (str "workflows/" name "/")
        {:keys [revision files]} (memory/tree snapshot)
        entries (filterv #(str/starts-with? (:path %) prefix) files)]
    (check (and (<= 1 (count entries) 200)
                (<= (reduce + (map :size entries)) (* 16 1024 1024)))
           "Missing or oversized workflow folder")
    (let [sources (into {} (for [{:keys [path]} entries
                                 :let [text (memory/source snapshot path revision)]]
                             (do (check (string? text) "Missing workflow file")
                                 [(subs path (count prefix)) text])))]
      (assoc (room/bundle name sources) :memory-revision revision))))

(def selection dataset/selection)

(defn basis [{:keys [definition files]}]
  ;; Freeze all evidence, gold, checker, replay scripts, limits and tool profile.
  ;; Only explicitly named candidate sources under candidates/ may vary.
  (let [programs (filter #(str/starts-with? % "candidates/") (map :source (vals (:candidates definition))))]
    (str (hasch/uuid (assoc (apply dissoc files programs) "workflow.edn"
                            (dissoc definition :task :candidates))))))

(defn- cell [control bundle entry]
  (let [attempt (episode/attempt control (:attempt/id entry))
        receipt (:attempt/receipt attempt)
        case-id (get-in attempt [:attempt/environment :environment/metadata :case])]
    (check (= (str (:id bundle)) (get-in attempt [:attempt/environment :environment/metadata :bundle]))
           "Attempt belongs to a different workflow revision")
    (check (and attempt (= (:attempt/content-id entry) (:attempt/content-id attempt)))
           "Missing or changed certified attempt")
    {:key [case-id (:repetition entry)]
     :agent (:candidate/agent-content-id entry)
     :model (:attempt/model receipt)
     :stopped-by (get-in receipt [:attempt/metrics :stopped-by])
     :attempt (:attempt/id entry) :content (:attempt/content-id entry)
     :passed? (:passed? entry) :reward (:reward entry)
     :failed (into #{} (keep (fn [[k passed]] (when-not passed k))) (:attempt/checks receipt))
     :spend (:spend entry) :elapsed-ms (:attempt/elapsed-ms receipt)}))

(defn snapshot [bundle opts {:keys [home room experiment scorecard failed-cells]}]
  (check (and (zero? (or failed-cells -1)) (seq (:scorecard/entries scorecard)))
         "Incomplete benchmark. Resolve unfunded or failed cells before comparing.")
  (check (= room (:name bundle)) "Wrong workflow room")
  (runner/with-home home
    (fn [daemon]
      (let [control (ops/resolve-room daemon room)]
        (check (= (dataset/plan-metadata bundle (selection bundle opts))
                  (get-in scorecard [:scorecard/experiment :experiment/dataset :dataset/metadata]))
               "Scorecard dataset differs from the requested selection")
        {:basis (basis bundle)
         :conditions (select-keys opts [:budget-dollars :timeout-ms :max-model-steps :params])
         :prompt-id (some-> (:prompt opts) hasch/uuid) :workflow (:id bundle) :experiment experiment
         :scorecard (:scorecard/content-id scorecard)
         :arms (into {}
                     (for [[candidate entries] (group-by :candidate/id (:scorecard/entries scorecard))]
                       (let [rows (mapv #(cell control bundle %) entries)
                             keyed (into (sorted-map) (map (juxt :key identity)) rows)]
                         (check (= (count rows) (count keyed)) "Duplicate case and repetition")
                         [candidate keyed])))}))))

(defn compare-arms [before left after right]
  (mapv (fn [{:keys [before after] :as pair}]
          (assoc pair :change (case [(:passed? before) (:passed? after)]
                                 [true false] :regression [false true] :improvement
                                 [true true] :both-pass [false false] :both-fail)))
        (comparison/paired-cases before left after right)))

(defn- execution-id [bundle opts]
  ;; Exclude operational options (funding source, home and selected split).
  (hasch/uuid [(:id bundle) (select-keys opts [:models :candidates :params :prompt :budget-dollars
                                              :timeout-ms :max-model-steps :fake-models?])
               (or (:repetitions opts) 1)]))

(defn- identities [data]
  (update-vals (:arms data) #(set (map :agent (vals %)))))

(defn- run-study! [bundle opts previous]
  (let [{:keys [cases metadata]} (selection bundle opts)
        cal (:calibration (benchmark/benchmark! bundle {:home (:home opts) :check? true}))]
    (check (:ok? cal) (str "Calibration failed " (:problems cal)))
    (let [result (benchmark/benchmark! bundle (assoc opts :fault-retries 0))
          data (cond-> (assoc (snapshot bundle opts result) :execution (execution-id bundle opts))
                 metadata (assoc :dataset metadata)
                 previous (assoc :confirmed-from (:scorecard previous))
                 (:memory-revision bundle) (assoc :memory-revision (:memory-revision bundle)))
          _ (when metadata (comparison/require-complete! data cases (or (:repetitions opts) 1)))
          _ (when previous
              (check (= (identities previous) (identities data))
                     "Resolved candidate changed between evaluations"))
          prefix (io/file (:home result) (str (:experiment result) "-" (:scorecard data)
                                              (when previous (str "-from-" (:scorecard previous)))))]
      (spit (str prefix ".edn") (pr-str data))
      (spit (str prefix ".md") (:report result))
      data)))

(defn evaluate! [bundle opts]
  (run-study! bundle opts nil))

(defn confirm!
  "Run the whole held-out split of a frozen development or validation study.
   Only the caller supplies funding. No options are inherited from the prior job."
  [bundle previous opts]
  (let [split (get-in previous [:dataset :split])]
    (check (and (#{"development" "validation"} split)
                (:scorecard previous) (= (:workflow previous) (:id bundle))
                (= (:execution previous) (execution-id bundle opts))
                (= (:dataset previous) (:metadata (selection bundle {:split split})))
                (nil? (:cases opts)) (= "held-out" (:split opts)))
           "Confirmation requires an unchanged complete study and explicit held-out split")
    (comparison/require-complete! previous (get-in previous [:dataset :cases]) (or (:repetitions opts) 1))
    (run-study! bundle opts previous)))

(defn -main [dir config]
  (try
    (let [opts (edn/read-string (slurp config))]
      (check (and (:home opts) (or (seq (:models opts)) (seq (:candidates opts)))
                  (pos? (:max-total-dollars opts 0))) "Supply home, candidates and a spending ceiling")
      (let [data (evaluate! (room/read-dir dir) opts)]
        (prn (assoc (dissoc data :arms) :candidates (keys (:arms data))))))
    (finally (shutdown-agents))))

(defn report
  "A bounded, display-only excerpt for an administrator. Retain the full
   scorecards for inspection. No prompts, files or provider responses."
  [title before left after right]
  (let [rows (compare-arms before left after right)
        header (fn [data arm]
                 (cond-> {:candidate (str arm) :workflow (str (:workflow data))
                          :scorecard (str (:scorecard data))}
                   (:memory-revision data) (assoc :memory-revision (str (:memory-revision data)))))
        result (fn [r]
                 {:passed (:passed? r) :stopped-by (:stopped-by r) :failed (sort (map str (:failed r)))
                  :attempt (str (:attempt r)) :model (str (:model r))
                  :elapsed (:elapsed-ms r) :charged (get-in r [:spend :ledger :charged])})]
    {:format :simmis/paired-v1 :title title :basis (:basis before)
     :left (header before left) :right (header after right)
     :dataset (select-keys (:dataset before) [:id :split :version])
     :changes (frequencies (map :change rows))
     :total (count rows)
     :rows (mapv (fn [{[id repetition] :key :keys [before after]}]
                   {:case (str id) :repetition repetition :left (result before) :right (result after)})
                 (take 32 (sort-by #(case (:change %) :regression 0 :both-fail 1 :improvement 2 3) rows)))}))

(defn- checked-study! [study report?]
  (let [rows (mapcat vals (vals (:arms study)))
        acceptable? (fn [{:keys [failed stopped-by passed? reward]}]
                      (or (not (contains? failed :completed?))
                          ;; A certified step exhaustion is an observed failure
                          ;; for display only. Never use partial work as feedback.
                          (and report? (= :model-steps stopped-by)
                               (false? passed?) (= 0.0 reward))))]
    (check (and (:scorecard study) (seq rows) (every? acceptable? rows))
           "An attempt did not complete. Inspect its Run before using this study.")
    study))

(defn completed-study! [study] (checked-study! study false))

(defn confirmation-reports
  "Two fixed candidates across complete splits. Pair within each split only.
   Recompute all counts from individual attempts before truncating display rows."
  [title left-id right-id pairs]
  (let [splits (mapv #(get-in (first %) [:dataset :split]) pairs)
        signature (fn [study arm]
                    [(:execution study) (:workflow study) (get-in study [:dataset :id])
                     (get (identities study) arm)
                     (set (map second (keys (get-in study [:arms arm]))))])]
    (check (and (every? #(= 2 (count %)) pairs)
                (= ["development" "validation" "held-out"] splits)) "Expected three ordered splits")
    (doseq [[side arm] [[first left-id] [second right-id]]
            :let [studies (mapv #(checked-study! (side %) true) pairs)
                  [dev validation held] studies]]
      (check (and (:execution dev) (get-in dev [:dataset :id])
                  (apply = (map #(signature % arm) studies))
                  (:scorecard validation) (= (:scorecard validation) (:confirmed-from held)))
             "Confirmation must trace to the same candidate on validation")
      (let [ids (mapcat #(get-in % [:dataset :cases]) studies)]
        (check (= (count ids) (count (set ids))) "Overlapping evaluation splits")))
    (mapv (fn [split [left right]]
            (let [paired (report (str title " · " split) left left-id right right-id)
                  totals (fn [data arm]
                           (let [entries (get-in data [:arms arm])
                                 rows (vals entries)
                                 n (count (set (map second (keys entries))))]
                             (comparison/require-complete! {:arms {arm entries}} (get-in data [:dataset :cases]) n)
                             (check (every? (fn [[k row]] (= k (:key row))) entries) "Misidentified case")
                             {:passed (count (filter :passed? rows))
                              :charged (when (every? #(number? (get-in % [:spend :ledger :charged])) rows)
                                         (reduce + (map #(get-in % [:spend :ledger :charged]) rows)))
                              :confirmed-from (some-> (:confirmed-from data) str)}))]
              (-> paired
                  (update :left merge (totals left left-id))
                  (update :right merge (totals right right-id)))))
          splits pairs)))
