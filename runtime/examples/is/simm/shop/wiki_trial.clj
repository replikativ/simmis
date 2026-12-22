(ns is.simm.shop.wiki-trial
  "One change to the synthetic wiki task. Keep the grader and evidence fixed."
  (:require [clojure.string :as str]
            [clojure.java.io :as io]
            [hasch.core :as hasch]
            [dvergr.catalog.room :as room]
            [is.simm.shop.company :as company]
            [is.simm.shop.forecast :as forecast]
            [is.simm.workflow-eval :as ev]))

(defn revise! [control bundle development author]
  (ev/completed-study! development)
  (when-not (and (= (:id bundle) (:workflow development))
                 (= (:metadata (ev/selection bundle {:split "development"})) (:dataset development)))
    (throw (ex-info "Expected development feedback for this workflow" {})))
  (let [feedback (for [row (mapcat vals (vals (:arms development)))]
                   (select-keys row [:passed? :failed]))]
    (company/analyst! control (:id bundle) author (forecast/source "wiki-editor")
                      'shop.wiki-editor/main
                      (pr-str {:task (get-in bundle [:definition :task]) :feedback feedback}))))

(defn revised [bundle {:keys [basis text]}]
  (when-not (and (= basis (:id bundle)) (string? text) (<= 1 (count text) 2400)
                 (not (str/blank? text)) (not= text (get-in bundle [:definition :task])))
    (throw (ex-info "Expected a bounded task revision" {})))
  (room/bundle (:name bundle)
               (assoc (:files bundle) "workflow.edn" (pr-str (assoc (:definition bundle) :task text)))))

(defn- confirmation-summary
  "Development informed the edit. Only independent pairs count here."
  [[_ validation held]]
  (let [counts (fn [report] (select-keys (:changes report) [:improvement :regression]))]
    {:validation (counts validation) :held-out (counts held)
     :total (+ (:total validation) (:total held))}))

(defn- original-recording
  "Project trusted local evidence without executing a model, task or checker."
  [{:keys [original edit pairs]}]
  (let [bundle (room/bundle "shop-wiki" original)
        candidate (revised bundle edit)
        arm (ffirst (:arms (ffirst pairs)))]
    (doseq [[split pair] (map vector ["development" "validation" "held-out"] pairs)
            [study source] (map vector pair [bundle candidate])]
      (when-not (and (= (:workflow study) (:id source))
                     (= (:basis study) (ev/basis source))
                     (= (:dataset study) (:metadata (ev/selection source {:split split})))
                     (= [arm] (keys (:arms study))))
        (throw (ex-info "Study does not match the recorded wiki task" {}))))
    (let [reports (ev/confirmation-reports "Wiki maintenance" arm arm pairs)
          summary (confirmation-summary reports)]
      {:reports (mapv #(assoc % :confirmation summary) reports)
       :tasks {:original (get-in bundle [:definition :task]) :revised (:text edit)}
       :author (select-keys edit [:run :model])
       :changes [{:path "Experiments/Wiki/task.md" :before nil
                  :after (:text edit)}]})))

(defn- attempts [proof]
  (for [pair (:pairs proof) study pair rows (vals (:arms study))
        [[case-id _] {:keys [attempt content]}] rows]
    [attempt case-id (str (:workflow study)) content]))

(defn rescore
  "Run only the local rubric over retained Dvergr evidence and frozen gold.
   lookup resolves an attempt UUID in the original experiment room."
  [proof lookup]
  (original-recording proof)
  (let [source (slurp (io/resource "is/simm/evals/wiki-maintenance/checker.clj"))
        cases (:cases (room/bundle "shop-wiki" (:original proof)))
        grade (fn [[id case-id workflow content]]
                (let [a (lookup id)
                      metadata (get-in a [:attempt/environment :environment/metadata])
                      files (get-in a [:attempt/evidence :files])
                      gold (get-in cases [case-id :gold])]
                  (when-not (and (uuid? id) (= id (:attempt/id a)) (:attempt/content-id a)
                                 (or (nil? content) (= content (:attempt/content-id a)))
                                 (= workflow (:bundle metadata)) (= case-id (:case metadata))
                                 (map? files) (map? gold))
                    (throw (ex-info "Missing or mismatched wiki evidence" {:attempt id})))
                  (let [{:keys [dimensions checks]} (room/run-checker source {:gold gold :files files})]
                    (when-not (and (seq dimensions) (seq checks))
                      (throw (ex-info "Incomplete wiki verdict" {:attempt id})))
                    [id {:content (:attempt/content-id a) :dimensions dimensions
                         :failed (sort (map (comp name key) (remove val checks)))}])))]
    {:basis (hasch/uuid proof) :checker (hasch/uuid source)
     :grades (into {} (map grade) (attempts proof))}))

(def ^:private criteria
  [[:facts "Facts"] [:preservation "Preservation"] [:citations "Citations"] [:presentation "Presentation"]])

(defn- annotate [{:keys [grades checker]} same? report pair]
  (let [tally (fn [study dimension]
                (let [scores (keep #(get-in grades [(:attempt %) :dimensions dimension])
                                   (mapcat vals (vals (:arms study))))]
                  (if (seq scores) (str (count (filter true? scores)) "/" (count scores)) "—")))
        attach (fn [row]
                 (if same? row (assoc row :recheck (select-keys (grades (parse-uuid (:attempt row))) [:failed]))))]
    (-> report
        (assoc :rubric {:checker (str checker) :original? same?
                        :rows (mapv (fn [[k label]]
                                      {:label label :left (tally (first pair) k)
                                       :right (tally (second pair) k)}) criteria)})
        (update :rows #(mapv (fn [row] (-> row (update :left attach) (update :right attach))) %)))))

(defn recording [{:keys [rescore] :as proof}]
  (let [original (original-recording proof)]
    (if-not rescore
      original
      (let [ids (map first (attempts proof))
            same? (= (:checker rescore) (hasch/uuid (get-in proof [:original "checker.clj"])))]
        (when-not (and (= (:basis rescore) (hasch/uuid (dissoc proof :rescore)))
                       (:checker rescore) (= (count ids) (count (:grades rescore)))
                       (= (set ids) (set (keys (:grades rescore)))))
          (throw (ex-info "Regrade does not match the original attempts" {})))
        (update original :reports #(mapv (partial annotate rescore same?) % (:pairs proof)))))))
