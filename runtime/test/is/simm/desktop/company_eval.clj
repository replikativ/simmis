(ns is.simm.desktop.company-eval
  "Opt-in evaluation on fresh copies of Harbour Tools. Never called by the test runner."
  (:require [clojure.string :as str]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.models :as models]
            [is.simm.desktop.work-test :as work]))

(def task
  "Compare both pack sizes for drill bits in our stock simulation for one week from the start, with the same demand. Try both as order actions so I can save either from your answer. Which would fill every request? End with the recommended quantity alone on its own line. Leave the choice to me. Don't change any files or place an order.")

(defn- ask! [host {:keys [room agent sam kim]} model]
  (let [workspace #(c/call! host % :workspace {:room room})
        _ (do! host sam :set-room-model {:room room :basis (get-in (workspace sam) [:models :version]) :route model})
        start (System/nanoTime)
        run (get-in (do! host kim :ask-model {:room room :agent agent :text task}) [:receipt :run])
        args {:room room :run run}
        worker (:worker @(get-in ((:lookup host) room) [:models :active]))]
    (when (and worker (= :late (deref worker 300000 :late)))
      (do! host kim :stop-model args)
      (deref worker 30000 nil))
    (let [receipt (:run (c/call! host sam :model-run args))
          answer (some #(when (and (= :agent (:author-kind %)) (= run (get-in % [:model-run :run]))) %)
                       (:chat (workspace kim)))]
      {:receipt (assoc (select-keys receipt [:run :model :status :usage :charged :failure :settled?])
                       :elapsed-ms (quot (- (System/nanoTime) start) 1000000))
       :answer (:text answer) :tried (get-in answer [:model-run :tried])})))

(defn- compare! [host {:keys [place sam] :as company} model]
  (work/prepare-stock! host company)
  (let [revision #(:revision (c/call! host sam :files place))
        before (revision)
        {:keys [receipt answer tried] :as result} (ask! host company model)
        packs (work/pack-trials company tried)
        problems (cond-> (into (work/pack-problems packs) (work/disorder host company ["drill bits" "quantity"]))
                   (not= [:completed true model] ((juxt :status :settled? :model) receipt))
                   (conj "The requested model did not complete and settle")
                   (not= "40" (last (str/split-lines (str/trim (or answer "")))))
                   (conj "The last line must recommend 40")
                   (or (not= before (revision)) (seq (work/orders host company)))
                   (conj "The Memory changed before review"))]
    (assoc result :problems problems)))

(defn- review!
  "Play Kim and Sam only after the agent has finished its part."
  [host {:keys [place kim sam] :as company} {:keys [receipt tried]}]
  (let [large (get (work/pack-trials company tried) 40)
        id (get-in (do! host kim :draft-trial (assoc place :run (:run receipt) :trial (get-in large [:decision :id])))
                   [:receipt :proposal])
        draft (c/proposal host kim id)]
    (when (and (= :draft (:status draft)) (empty? (work/orders host company))
               (= large (dissoc (:trial draft) :room :run))
               (:receipt (c/decide! host kim draft "proposed"))
               (:receipt (c/decide! host sam (c/proposal host sam id) "accepted")))
      id)))

(defn attempt! [model]
  (when-not (some #{model} (models/configured "codex-subscription"))
    (throw (ex-info "Choose an available Codex subscription model" {:model model})))
  (binding [c/*folder* nil]
    (c/with-company {:prepare work/front-desk :models [model]}
      (fn [{:keys [open sam] :as company}]
        (let [result (open #(compare! % company model))
              problems (if (seq (:problems result))
                         (:problems result)
                         (if-let [id (open #(review! % company result))]
                           (open (fn [host]
                                   (let [p (c/proposal host sam id)]
                                     (cond-> (work/disorder host company ["drill bits" "quantity"])
                                       (not= ["40"] (work/orders host company)) (conj "Expected one order for 40")
                                       (not= [:accepted 40] [(:status p) (get-in p [:trial :with "ordered"])])
                                       (conj "The review did not survive reopening")))))
                           ["The order could not be reviewed"]))]
          (assoc result :problems problems :score (if (empty? problems) 1 0)))))))

(defn -main [model]
  (try (prn (attempt! model))
       (finally (shutdown-agents))))
