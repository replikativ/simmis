(ns is.simm.desktop.experiments.shop
  "Local navigation over a retained synthetic study. No model calls."
  (:require [is.simm.desktop.ui.interval :as interval]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.ui.syntax :as syntax]
            [is.simm.desktop.ui.markdown :as markdown]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- table [head rows]
  (el/div {:class "property-table"}
    (el/element :table {}
      (el/element :thead {}
        (el/element :tr {} (mapv #(el/element :th {:key %} %) head)))
      (el/element :tbody {}
        (mapv (fn [row]
                (el/element :tr {:key (first row)}
                  (mapv (fn [k v] (el/element :td {:key k} (if (map? v) v (str v)))) head row))) rows)))))

(defn- picker [title values current label change!]
  (el/element :label {} (str title " ")
    (el/element :select {:aria-label title :on-change #(change! (js/parseInt (.. % -target -value) 10))}
      (mapv #(el/element :option {:key % :value % :selected (= current %)} (label %)) values))))

(defn- evidence [title rows decision]
  (el/details {:class "run-entry"}
    (el/summary {} title)
    (el/p {} (:question decision))
    (el/p {} (:reason decision))
    (table ["Week" "Orders" "Slots" "Sent" "Waiting" "Returns"] rows)
    (el/p {:class "team-note"} (str "Run " (:run decision) " · Memory " (:basis decision)))))

(defn- run-details [{:keys [run simulation evidence]}]
  (let [{:keys [diagnosis builder model revision selected attempts balance]} evidence]
    (el/details {:class "simulation-note"}
      (el/summary {} "View Run")
      (el/p {} (str "Recorded pilot · " model " · USD $"
                    (.toFixed (/ (- 100000 balance) 1e6) 6) " total at list price"))
      (el/p {:class "team-note"} (str "Original Memory " revision))
      (el/p {} (str "Diagnosis " diagnosis))
      (el/p {} (str "Builder " builder))
      (table ["Attempt" "Ordinary" "Capacity" "Backlog"]
             (mapv (fn [{:keys [attempt checks]}]
                     (into [(str attempt (when (= selected attempt) " · selected"))]
                           (map #(if (get checks %) "Pass" "Fail") [:ordinary :capacity :backlog])))
                   attempts))
      (el/p {} (str "Simulation " simulation " · 18 scenarios × 4 weeks"))
      (el/p {} (str "Report " run)))))

(defn inline [room {:keys [question answer id review source-path source submitted path markdown] :as card} dispatch!]
  (el/div {:class "message-body simulation-card"}
    (el/p {} question)
    (el/div {:class "team-note"} "Recorded simulation · 700 orders per week · 681 waiting · No newsletter")
    (markdown/view answer)
    (el/div {:class "activity-links"}
      (mapv (fn [[mode title]]
              (el/button {:key title :class "desk-action"
                          :on-click #(do (dispatch! [:editor :simulations {:room room :section :shop :report id :mode mode}])
                                         (dispatch! [:layout :open :simulations]))}
                title))
            (cond-> [[:fixed "Explore simulation"]]
              (:forecast? card) (conj [:forecast "Explore forecast"])
              (:design? card) (conj [:design "Compare staffing"])))
      (when (:wiki-trial? card)
        (el/button {:class "desk-action"
                    :on-click #(do (dispatch! [:editor :simulations {:room room :section :evaluations}])
                                   (dispatch! [:layout :open :simulations]))}
          "Compare wiki tasks"))
      (el/button {:class "desk-action"
                  :on-click #(dispatch! [:layout :open (reviews/destination {:room room :review review})])}
        "Review changes"))
    (el/details {:class "simulation-note"}
      (el/summary {} (str "View source · " source-path))
      (el/p {:class "team-note"} (str "Submitted revision " submitted))
      (syntax/block "clojure" source))
    (el/details {:class "simulation-note"}
      (el/summary {} (str "View report · " path))
      (markdown/view markdown))
    (run-details card)))

(defn- scenario [{:keys [result volume shifts promotion report]} select!]
  (let [{:keys [company baseline quiet projection builder selected balance]} result
        {:keys [history planning]} company
        initial (nth (peek history) 4)
        volume (or volume (second (:orders planning)))
        shifts (or shifts 0)
        promotion (or promotion 0)
        change! #(select! (merge (cond-> {:volume volume :shifts shifts :promotion promotion} report (assoc :report report)) %))
        plan (fn [n promo]
               (some #(when (= [volume n promo] [(:volume %) (:shifts %) (:campaign %)]) %) (:plans projection)))
        base (plan 0 false)
        choice (plan shifts (= promotion 1))
        end (second (peek (:path choice)))
        weeks (:weeks planning)]
    (el/div {:class "simulation-study"}
      (el/h3 {} "Juniper House · Monday planning")
      (el/p {:class "team-note"} "Fictional kitchenware shop in Victoria, BC · Recorded experiment · No live orders or model calls")
      (el/p {} (str initial " orders are waiting. " (:question baseline)))
      (if-let [card (:card result)]
        (el/div {}
          (el/p {:class "team-note"} "Analyst’s answer at 700 orders per week without a newsletter")
          (markdown/view (:answer card)))
        (el/p {} (:reason baseline)))
      (el/div {:class "activity-links"}
        (picker "Weekly orders" (:orders planning) volume str #(change! {:volume %}))
        (picker "Extra shifts" [0 1 2] shifts #(str % " / week") #(change! {:shifts %}))
        (picker "Newsletter" [0 1] promotion ["Off" "Weekly"] #(change! {:promotion %})))
      (el/p {}
        (el/strong {} (str end " orders waiting after " weeks " weeks"))
        (str " · C$" (* weeks (:weekly-cost choice)) " extra cost"))
      (table ["Week" "New orders" "Slots" "Sent" "Waiting" "Without changes"]
             (mapv (fn [i [sent waiting] [_ baseline-waiting]]
                     [(inc i) (:arrivals choice) (:capacity choice) sent waiting baseline-waiting])
                   (range weeks) (:path choice) (:path base)))
      (el/p {:class "team-note"} (str (:options company) " The last column uses the same underlying order volume with no extra shifts or newsletter."))
      (evidence "What happened over eight weeks?" history baseline)
      (evidence "What if demand fell instead?" (into (subvec history 0 4) (:quiet company)) quiet)
      (el/details {:class "run-entry"}
        (el/summary {} "Inspect proposed simulator")
        (if-let [card (:card result)]
          (el/div {}
            (markdown/view (:markdown card))
            (el/p {:class "team-note"} (str "Draft · " (:path card) " · " (subs (:revision card) 0 8))))
          (syntax/block "clojure" (:source projection)))
        (el/p {:class "team-note"} (str (:model baseline) " · List price in USD · $"
                                       (.toFixed (/ (- 100000 balance) 1e6) 6) " for the study"))
        (el/p {:class "team-note"} (str "Builder " builder " · Selected attempt " selected " · Simulation " (:run projection)))))))

(defn- band [[lo mid hi]]
  (str mid " (" lo "–" hi ")"))

(defn- forecast-view [{:keys [room replicate report result mode stress?]} select! dispatch!]
  (let [design? (= mode :design)
        {:keys [replicates program room-source holdout review author stress source] memo :report} (get result mode)
        options {:mode mode :report report :replicate (or replicate 0) :stress? stress?}
        {:keys [staffing forecast]} (nth (if stress? stress replicates) (:replicate options))
        {:keys [target waiting]} (:planning staffing)
        radius (reduce max 1 (for [rep (concat replicates stress)
                                   policy (get-in rep [:staffing :policies])
                                   x (:interval policy)]
                               (js/Math.abs (- x target))))
        average (fn [k] (.toFixed (/ (reduce + (map k (:weeks holdout))) (count (:weeks holdout))) 1))]
    (el/div {:class "simulation-study"}
      (el/h3 {} (if design? "Which staffing rule holds up?" "Can packing keep up with demand?"))
      (if design?
        (el/p {} "The candidate books shifts using the last three weeks of orders. Its forecast underestimated all three withheld weeks. Try the continued growth model to see how that changes the decision.")
        (el/p {} (str "Juniper House starts with " waiting " orders waiting. The model extends eight weeks of rising demand. "
                    "Even two extra shifts may leave a larger queue. No newsletter is assumed.")))
      (el/div {:class "activity-links"}
        (when design?
          (picker "Demand model" [0 1] (if stress? 1 0) ["Slowing growth" "Continued growth"]
                  #(select! (assoc options :stress? (= 1 %)))))
        (picker "Forecast seed" (range (count replicates)) (or replicate 0)
                #(str (get-in replicates [% :forecast :opts :seed]))
                #(select! (assoc options :replicate %)))
        (el/button {:class "desk-action"
                    :on-click #(dispatch! [:layout :open (reviews/destination {:room room :review review})])}
          (if design? "Review strategy and memo" "Review forecast code")))
      (el/h4 {} "After four weeks")
      (table ["Extra shifts / week" "Mean cost" "Waiting · median (10–90%)" (str "≤ " target " waiting")]
             (mapv (fn [{:keys [shifts cost interval within]}]
                     [(case shifts :adaptive "Adaptive" :candidate "Candidate" (str shifts))
                      (str "C$" (.toFixed cost 0))
                      (el/div {} (band interval) (interval/plot target radius interval))
                      (str within " / " (:trials staffing))])
                   (:policies staffing)))
      (el/p {:class "team-note"}
        (str "Dots mark medians. The centre line marks the target. All policies face the same demand paths. Adaptive staffing uses the sixth of eight sorted predictive draws each week to aim for "
             target " or fewer waiting orders. This is an illustrative target. Switch seeds to check sensitivity."))
      (when memo
        (el/details {:class "run-entry"}
          (el/summary {} "Read the agent’s decision memo")
          (el/p {:class "team-note"} "Agent recommendation · Both seeds and both demand models")
          (markdown/view (:text memo))))
      (el/details {:class "run-entry"}
        (el/summary {} "How much demand does the model expect?")
        (table ["Week" "New orders · median (10–90%)"]
               (mapv (fn [{:keys [week interval]}] [week (band interval)]) (:weeks forecast))))
      (el/details {:class "run-entry"}
        (el/summary {} (if design? "How did the candidate forecast perform?" "How did the forecast perform?"))
        (el/p {} "Fit on weeks 1–5, checked against weeks 6–8. Three observations are too few to establish calibration.")
        (table ["Week" "Forecast · median (10–90%)" "Observed"]
               (mapv (fn [{:keys [week interval observed]}] [(+ 5 week) (band interval) observed]) (:weeks holdout)))
        (el/p {} (str "Mean CRPS in orders, lower is better. Model " (average :crps)
                      " · Continue average growth " (average :drift) " · Repeat last week " (average :persistence) "."))
        (el/p {:class "team-note"} "The trend could flatten. Seasonality, cancellations and stockouts are outside the model."))
      (el/details {:class "run-entry"}
        (el/summary {} "Source and Runs")
        (el/p {:class "team-note"} (str "Demand model by " (:model author) " · Author Run " (:run author)
                                       " · Holdout Run " (:run holdout) " · Forecast Run " (:run forecast)))
        (el/p {} (str "Foerster SMC · " (get-in forecast [:opts :particles]) " particles · final effective sample size "
                      (.toFixed (:ess forecast) 1) " · dispatch seed " (:seed staffing)))
        (when design?
          (el/div {}
            (el/p {} (str (count (:checks staffing)) " self-tests passed · Six independent dispatch cases · Policy Run " (:run staffing)))
            (el/p {} (str "Memo Run " (:run memo)))
            (when-let [repair (:repair author)]
              (el/p {} (str "Corrected an idle-shift cost expectation · Repair Run " (:run repair))))
            (when stress? (el/p {} "The stress forecast uses the model in Demand forecast. The candidate code below supplies the staffing rule."))))
        (syntax/block "clojure" (or program source))
        (when room-source
          (el/div {}
            (el/p {} "Dispatch room · host-provided policy")
            (syntax/block "clojure" room-source)))))))

(defn- repair-history [{:keys [revisions metrics]}]
  (when (seq revisions)
    (el/details {:class "run-entry"}
      (el/summary {} (str "Development history · " (count revisions)
                          " failed " (if (= 1 (count revisions)) "version" "versions")
                          " · " (:model-calls metrics) " model calls"))
      (mapv (fn [i {:keys [error attempts planner]}]
              (el/details {:key i :class "run-entry"}
                (el/summary {} (str "Version " (inc i) " · " (count attempts) " simulation trials"))
                (el/p {} error)
                (syntax/block "clojure" planner)))
            (range) revisions))))

(defn- regression-view [{:keys [recommendation rows seeds runs]}]
  (let [label {:rising "Rising orders" :quiet "Quiet weeks"
               :stress "Continued growth" :challenge "Four hand-picked cases"}
        amount (fn [scenario metric x]
                 (case metric
                   :within (str x " / " (if (= scenario :stress) 128 4))
                   :cost (str "C$" (.toFixed x 2))
                   :crps (.toFixed x 1)))]
    (el/details {:class "run-entry"}
      (el/summary {} (if (= :retain recommendation)
                       "Regression detected · Keep the earlier workflow"
                       "No regression detected · Ready for review"))
      (el/p {} "Both workflows faced the same tests. A worse result on any row keeps the earlier workflow recommended.")
      (table ["Test" "Earlier" "Repair" "Change"]
             (mapv (fn [{scenario :case :keys [metric before after change]}]
                     [(str (label scenario) " · " (case metric :crps "Forecast error" :within "Within target" :cost "Mean cost"))
                      (amount scenario metric before) (amount scenario metric after)
                      (case change :regression "Worse" :improvement "Better" "Same")])
                   rows))
      (el/p {:class "team-note"}
        (str "Forecast error is mean CRPS in orders across " (count seeds)
             " seeds. Lower is better. Each forecast still has only three withheld weeks."))
      (el/details {:class "run-entry"}
        (el/summary {} "Replay runs")
        (table ["Case" "Earlier Run" "Repair Run"]
               (mapv (fn [{:keys [key before after]}]
                       [(if (vector? key) (str (label (first key)) " · " (second key)) (label key))
                        (str (:run before)) (str (:run after))]) runs))))))

(defn- independent-view [room {:keys [builder forecast holdout stress challenge review]} original dispatch!]
  (let [weeks (get-in holdout [:forecast :weeks])
        mean-score (fn [rows k] (.toFixed (/ (reduce + (map k rows)) (count rows)) 1))
        planner (:planner builder)
        row (fn [label result n]
              (let [{:keys [within cost interval]} (:score result)]
                [label (str within " / " n) (str "C$" (.toFixed cost 2)) (band interval)]))]
    (el/div {:class "simulation-study"}
      (el/h3 {} (if planner "Did the new workflow improve the forecast?" "Can the shop keep the queue under control?"))
      (when planner
        (el/div {}
          (el/p {} (str "The planner selected trial " (inc (:selected builder)) " of " (count (:attempts builder))
                        ". It saw five weeks. The next three were reserved for independent scoring."))
          (when original
            (el/p {} (str "Mean CRPS on the withheld weeks went from "
                          (mean-score (get-in original [:holdout :forecast :weeks]) :crps)
                          " to " (mean-score weeks :crps) " orders. Lower is better.")))
          (repair-history builder)
          (el/details {:class "run-entry"}
            (el/summary {} "How did the planner choose?")
            (el/p {} (:reason builder))
            (table ["Trial" "Training weeks" "Forecast" "Result"]
                   (mapv (fn [i trial]
                           [(inc i) (:train trial) (if (:baseline? trial) "Original" "Alternative")
                            (cond (= i (:selected builder)) "Selected" (:passed? trial) "Passed" :else "Failed")])
                         (range) (:attempts builder)))
            (syntax/block "clojure" planner))))
      (el/p {} "The agent wrote and tested the whole simulation. We replayed its staffing rule with different demand. Success means ending week four with at most 1,000 orders waiting.")
      (el/button {:class "desk-action"
                  :on-click #(dispatch! [:layout :open (reviews/destination {:room room :review review})])}
        (if planner "Review workflow and results" "Review experiment and results"))
      (table ["Demand" "Within target" "Mean cost" "Waiting · median (10–90%)"]
             [(row "Agent forecast" forecast 128) (row "Continued growth" stress 128)])
      (el/p {:class "team-note"} "These are conditional simulations. Check the forecast against the three weeks withheld from the agent before trusting the success rate.")
      (el/h4 {} "What happened in the withheld weeks?")
      (table ["Week" "Orders · median (10–90%)" "Observed"]
             (mapv (fn [{:keys [week interval observed]}] [(+ 5 week) (band interval) observed]) weeks))
      (el/p {} (str "Mean CRPS in orders, lower is better. Agent " (mean-score weeks :crps)
                    " · Continue average growth " (mean-score weeks :drift) "."))
      (el/details {:class "run-entry"}
        (el/summary {} "Compare with fixed shifts")
        (table ["Extra shifts per week" "Agent forecast" "Continued growth" "Four hand-picked cases"]
               (mapv (fn [a b c] [(if (= :candidate (:shifts a)) "Agent" (str (:shifts a)))
                                  (:within a) (:within b) (:within c)])
                     (conj (:fixed forecast) (:score forecast))
                     (conj (:fixed stress) (:score stress))
                     (conj (:fixed challenge) (:score challenge)))))
      (el/details {:class "run-entry"}
        (el/summary {} "Source and Runs")
        (el/p {} (str (:model builder) " · Builder " (:run builder)))
        (table ["Development attempt" "Result"]
               (mapv (fn [{:keys [attempt passed?]}] [(str attempt) (if passed? "Passed" "Failed")])
                     (:attempts builder)))
        (el/p {} (str "Holdout " (:run holdout) " · Forecast " (:run forecast) " · Stress " (:run stress)))
        (syntax/block "clojure" (:source builder))))))

(defn view [{:keys [mode result] :as state} select! dispatch!]
  (el/div {}
    (when (or (:forecast result) (:design result) (:independent result))
      (el/div {:class "activity-tabs"}
        (mapv (fn [[key label]]
                (let [active (= key (or mode :fixed))]
                  (el/button {:key label :aria-pressed active :class (when active "selected")
                              :on-click #(select! (assoc (select-keys state [:report :volume :shifts :promotion :replicate])
                                                         :mode key))}
                    label)))
              (cond-> [[:fixed "Fixed scenarios"]]
                (:forecast result) (conj [:forecast "Demand forecast"])
                (:design result) (conj [:design "Staffing comparison"])
                (:independent result) (conj [:independent "Agent experiment"])
                (:workflow result) (conj [:workflow "Forecast workflow"])))))
    (case mode
      :independent (when-let [study (:independent result)]
                     (independent-view (:room state) study nil dispatch!))
      :workflow
      (let [repair? (and (:repair result) (:repair? state))]
        (el/div {}
          (when (:repair result)
            (picker "Workflow version" [0 1] (if repair? 1 0)
                    ["Earlier workflow" "Automatic repair"]
                    #(select! (assoc (select-keys state [:mode :report]) :repair? (= 1 %)))))
          (when-let [comparison (:regression result)] (regression-view comparison))
          (independent-view (:room state) (if repair? (:repair result) (:workflow result))
                            (if repair? (:workflow result) (:independent result)) dispatch!)))
      (:forecast :design)
      (if (get result mode)
        (forecast-view state select! dispatch!)
        (el/p {} "This recording is unavailable."))
      (scenario state select!))))
