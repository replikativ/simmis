(ns is.simm.shop.workflow
  "Let a room author the selection rule. Keep admission and confirmation external."
  (:require [clojure.string :as str]
            [is.simm.shop.autonomous :as auto]
            [is.simm.shop.company :as company]))

(defn- split-baseline [source]
  ;; A seam in the retained Juniper experiment, not a general Clojure parser.
  (let [i (str/index-of source "(defn forecast ")
        j (str/index-of source "(defn dispatch ")]
    (when-not (and i j (< i j))
      (throw (ex-info "Expected the Juniper forecasting and dispatch functions" {})))
    [(subs source 0 i) (subs source i j) (subs source j)]))

(defn- drive! [room baseline input author]
  (let [tasks (into {} (for [n [3 4 5]]
                         [n (auto/task (subvec (:history company/fixture) 0 n) 11 16)]))]
    (auto/run-driver! room "search"
                      (assoc input :tasks tasks :parts (split-baseline baseline)
                                   :max-trials (if author 12 6)) author)))

(defn develop!
  "One funded Run, optionally starting from a retained planner. Returns a
   builder for confirm! or an unresolved record with development evidence."
  [room db baseline author initial]
  (let [{:keys [brief basis]} (auto/fixture db)
        result (drive! room baseline {:brief brief :basis basis :text initial} author)]
    (assoc result :author-run (:run result))))

(defn search! [room baseline {:keys [text basis model run]}]
  (let [result (drive! room baseline {:basis basis :text text} nil)]
    (when (:error result) (throw (ex-info "Planner failed" result)))
    (assoc result :model model :author-run run)))

(defn changes [{:keys [builder] :as study}]
  (let [[program summary] (auto/changes study)
        {:keys [planner attempts selected]} builder]
    (when-not (and (seq planner) (uuid? (:author-run builder)) (<= 1 (count attempts) 6)
                   (nat-int? selected) (= 5 (:train (auto/selected builder))))
      (throw (ex-info "Missing workflow evidence" {})))
    [{:path "Experiments/Shop/planner.clj" :before nil :after planner}
     (assoc program :path "Experiments/Shop/selected.clj")
     (-> summary
         (assoc :path "Notes/Workflow-test.md")
         (update :after str "\nThe planner selected trial " (inc selected) " of " (count attempts)
                 ". Planner author Run " (:author-run builder) ".\n"))]))

(defn repair-changes [original repaired]
  (let [score (fn [study]
                (let [weeks (get-in study [:holdout :forecast :weeks])]
                  (/ (reduce + (map :crps weeks)) (double (count weeks)))))
        before (score original)
        after (score repaired)
        [planner program summary] (changes repaired)]
    (when-not (and (seq (get-in repaired [:builder :revisions]))
                   (= (get-in original [:holdout :forecast :opts])
                      (get-in repaired [:holdout :forecast :opts])))
      (throw (ex-info "Expected matching evaluation settings and retained failures" {})))
    [(assoc planner :path "Experiments/Shop/Repair/planner.clj")
     (assoc program :path "Experiments/Shop/Repair/selected.clj")
     (-> summary
         (assoc :path "Notes/Repair-test.md")
         (update :after str "\n## Comparison with the earlier workflow\n\n"
                 (format "Mean CRPS changed from %.1f to %.1f orders. " before after)
                 (if (> after before) "The forecast regressed despite passing the checks."
                     "This small sample is insufficient for adoption.") "\n"))]))
