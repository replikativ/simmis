(ns is.simm.desktop.company-eval
  "Opt-in evaluation on fresh copies of Harbour Tools. Never called by the test runner."
  (:require [clojure.string :as str]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.models :as models]
            [is.simm.desktop.work-test :as work]))

(def stock-task
  "Compare both pack sizes for drill bits in our stock simulation for one week from the start, with the same demand. Try both as order actions so I can save either from your answer. Which would fill every request? End with the recommended quantity alone on its own line. Leave the choice to me. Don't change any files or place an order.")

(defn- ask! [host {:keys [room agent sam kim]} model task]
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
       :problems (if (= [:completed true model] ((juxt :status :settled? :model) receipt))
                   [] ["The requested model did not complete and settle"])
       :answer (:text answer) :tried (get-in answer [:model-run :tried])})))

(defn- compare! [host {:keys [place sam] :as company} model]
  (work/prepare-stock! host company)
  (let [revision #(:revision (c/call! host sam :files place))
        before (revision)
        {:keys [answer tried] :as result} (ask! host company model stock-task)
        packs (work/pack-trials company tried)
        problems (cond-> (into (work/pack-problems packs) (work/disorder host company ["drill bits" "quantity"]))
                   (not= "40" (last (str/split-lines (str/trim (or answer "")))))
                   (conj "The last line must recommend 40")
                   (or (not= before (revision)) (seq (work/orders host company)))
                   (conj "The Memory changed before review"))]
    (update result :problems into problems)))

(defn- review-order!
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

(def inquiry-task
  "Please put the new phone inquiry in our customer records as an Inquiry. Include the name and email, and note what they need, when, and their preferred time for calls. Link the tool in the note. Leave it in my draft for review.")

(defn- inquire! [host {:keys [kim sam room place] :as company} model]
  (do! host kim :post {:room room :text work/inquiry})
  (let [revision #(:revision (c/call! host sam :files place))
        before (revision)
        result (ask! host company model inquiry-task)
        [{:keys [id mine? status memory runs]} & more] (c/proposals host kim)
        draft (when id (c/proposal host kim id))
        problems (cond-> []
                   (not= before (revision)) (conj "The Memory changed before review")
                   (or more (not= [true :draft (:memory place) [(get-in result [:receipt :run])]]
                                  [mine? status memory runs]))
                   (conj "Expected one draft for Kim from this Run")
                   draft (into (work/inquiry-problems draft)))]
    (-> result
        (dissoc :tried)
        (assoc :draft id :path (get-in draft [:changes 0 :path]))
        (update :problems into problems))))

(defn- review-inquiry! [host {:keys [kim sam]} {:keys [draft]}]
  (when (and (:receipt (c/decide! host kim (c/proposal host kim draft) "proposed"))
             (:receipt (c/decide! host sam (c/proposal host sam draft) "accepted")))
    draft))

(defn- check-inquiry [host {:keys [sam kim place] :as company} id]
  (let [p (c/proposal host sam id)
        path (get-in p [:changes 0 :path])
        links (:references (c/call! host kim :knowledge (assoc place :path path)))]
    (cond-> (into (work/disorder host company ["Elena" "Drill" "inquiry"])
                  (mapcat #(work/customer-problems host % place "Elena Example" work/inquiry-values) [kim sam]))
      (not-any? #(= "Tools/Drill.md" (:resolved %)) links) (conj "The link does not reach the drill")
      (not= :accepted (:status p)) (conj "The customer review did not survive reopening"))))

(defn- check-order [host {:keys [sam] :as company} id]
  (let [p (c/proposal host sam id)]
    (cond-> (work/disorder host company ["drill bits" "quantity"])
      (not= ["40"] (work/orders host company)) (conj "Expected one order for 40")
      (not= [:accepted 40] [(:status p) (get-in p [:trial :with "ordered"])])
      (conj "The review did not survive reopening"))))

(defn attempt!
  ([model] (attempt! model "stock"))
  ([model story]
   (let [[ask review check] (case story
                              "stock" [compare! review-order! check-order]
                              "inquiry" [inquire! review-inquiry! check-inquiry])]
     (when-not (some #{model} (models/configured "codex-subscription"))
       (throw (ex-info "Choose an available Codex subscription model" {:model model})))
     (binding [c/*folder* nil]
       (c/with-company {:prepare work/front-desk :models [model]}
         (fn [{:keys [open] :as company}]
           (let [result (open #(ask % company model))
                 problems (if (seq (:problems result))
                            (:problems result)
                            (if-let [id (open #(review % company result))]
                              (open #(check % company id))
                              ["The draft could not be reviewed"]))]
             (assoc result :story story :problems problems :score (if (empty? problems) 1 0)))))))))

(defn -main [model & [story]]
  (try (prn (attempt! model (or story "stock")))
       (finally (shutdown-agents))))
