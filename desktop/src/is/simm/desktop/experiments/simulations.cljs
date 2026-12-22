(ns is.simm.desktop.experiments.simulations
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.interval :as interval]
            [is.simm.desktop.experiments.genealogy :as genealogy]
            [is.simm.desktop.experiments.scorecard :as scorecard]
            [is.simm.desktop.experiments.shop :as shop]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.dom.elements :as el]))

(defn money [n] (str (when (neg? n) "−") "€" (.toLocaleString (js/Math.round (js/Math.abs n)) "en-CA")))

(defn- stage-x [i] (+ 50 (* 100 i)))
(defn- slot-y [j] (+ 4 (* 5 j)))

(defn- segment [stage parent child]
  (let [dy (- (slot-y child) (slot-y parent))]
    (str "M" (stage-x stage) " " (slot-y parent) "c50 0 50 " dy " 100 " dy " ")))

(defn- genealogy-view [ranking slot select-slot!]
  (if-let [{:keys [parents size path roots]} (genealogy/trace-slot ranking slot)]
    (let [stages (range (count parents))
          labels (into ["Start"] (:cases ranking))
          dots (apply str (mapv (fn [i j] (str "M" (stage-x i) " " (slot-y j) "h0 ")) (range) path))
          width (* 100 (count labels))
          height (+ 3 (* 5 size))]
      (el/div {:class "particle-trace"}
        (el/div {:class "activity-links"}
          (el/element :label {} "Final particle "
            (el/element :select {:aria-label "Final particle"
                                 :on-input #(select-slot! (js/parseInt (.. % -target -value) 10))}
              (mapv #(el/element :option {:key % :value % :selected (= % (peek path))} (str (inc %))) (range size))))
          (el/span {} (str (get-in ranking [:population "screened"] 0) " of " size " sampled the screened policy")))
        (el/div {:class "trace-stages"}
          (mapv (fn [i label]
                  (el/div {:key i}
                    (el/strong {} label)
                    (el/div {} (str (roots i) " origins"))
                    (el/div {} (str "Particle " (inc (path i)))))) (range) labels))
        (el/svg {:width "100%" :height height :viewBox (str "0 0 " width " " height)
                 :preserveAspectRatio "none" :aria-hidden "true"}
          (el/element :path {:d (apply str (for [i stages j (range size)] (segment i (nth (parents i) j) j)))
                             :stroke "currentColor" :opacity "0.22" :fill "none" :vector-effect "non-scaling-stroke"})
          (el/element :path {:d (apply str (map segment stages path (next path))) :stroke "var(--accent)"
                             :stroke-width 2 :fill "none" :vector-effect "non-scaling-stroke"})
          ;; Round caps on zero-length segments keep markers circular as the pane stretches.
          (mapv (fn [[w color]]
                  (el/element :path {:key w :d dots :stroke color :stroke-linecap "round"
                                     :stroke-width w :vector-effect "non-scaling-stroke"}))
                [[7 "var(--accent)"] [3 "var(--mono-bg-base)"]]))
        (el/p {:class "team-note"}
          (str "After Start, each column follows one test case. Origins count distinct starting particles still represented. "
               "The sample reflects synthetic grades, not the chance of a real signup. Seed " (:seed ranking) "."))))
    (el/p {} "Particle ancestry unavailable for this comparison.")))

(defn- screening [{:keys [result slot card]} dispatch! select!]
  (let [{:keys [report history review installed]} result
        {:keys [id policy ranking created]} report
        parent (:parent policy)
        open! #(select! {:card %})]
    (el/div {:class "simulation-study"}
      (el/h3 {} "Synthetic campaign screening")
      (when (seq history)
        (el/div {:class "activity-links"}
          (scorecard/picker result card open!)
          (when parent
            (el/button {:class "desk-action" :on-click #(open! parent)} "View parent comparison"))
          (when (and installed (not= installed id))
            (el/button {:class "desk-action" :on-click #(open! installed)} "View installed worker"))))
      (if report
        (el/div {}
          (el/p {:class "team-note"}
            (str (.toLocaleString (js/Date. created)) " · " (subs id 0 8) " · "
                 (cond (= id installed) "Currently installed in simulation"
                       review (name (:decision review))
                       :else "Unreviewed")))
          (genealogy-view ranking (when (= id (:scorecard slot)) (:index slot))
                          #(select! {:card card :slot {:scorecard id :index %}}))
          (el/details {:key id}
            (el/summary {} "Test results and nested Runs")
            (scorecard/result report dispatch!)))
        (el/p {} "No saved comparisons yet. Run a comparison in Campaigns to see the screening steps here.")))))

(defn- scenarios [{:keys [result cursor trail]} select!]
  (let [{:keys [rows older]} result
        scale (reduce max 1 (for [row rows k [:p05 :p95]]
                              (js/Math.abs (get-in row [:evidence :versus-reference k]))))]
    (el/div {:class "simulation-study"}
      (el/h3 {} "Warehouse scenarios")
      (if (seq rows)
        (el/p {:class "team-note"}
          "Simulated profit change from each baseline. The line spans the 5th to 95th percentiles, the dot marks the median and the centre marks zero. Review decisions launch no campaigns.")
        (el/p {} "No saved scenarios yet. Save a weekly plan in Campaigns to compare it here."))
      (mapv (fn [{:keys [command position parent-position scenario budget evidence decision decision-position study-id]}]
              (let [{:keys [p05 p50 p95]} (:versus-reference evidence)]
                (el/section {:key command :class "scenario-row"}
                  (el/strong {} (str "#" position " · " scenario " · " (money budget) " / week"))
                  (el/span {} (if decision (str (name decision) " at #" decision-position) "Pending review"))
                  (el/div {:class "team-note"}
                    (str (when parent-position (str "From #" parent-position " · "))
                         "Baseline " (money (:baseline evidence)) " / week · " (:draws evidence) " draws"))
                  (interval/plot 0 scale [p05 p50 p95])
                  (el/div {:class "team-note" :title (str "Study " study-id)}
                    (str "Median " (money p50) " · " (money p05) " to " (money p95))))))
            rows)
      (el/div {:class "activity-links"}
        (when (seq trail)
          (el/button {:class "desk-action" :on-click #(select! {:cursor (peek trail) :trail (pop trail)})} "Newer scenarios"))
        (when older
          (el/button {:class "desk-action" :on-click #(select! {:cursor {:before older} :trail (conj (vec trail) cursor)})} "Older scenarios"))))))

(defn- starting-points [{:keys [states draws sha256]}]
  (el/div {:class "simulation-study"}
    (el/p {:class "team-note"} (str "Warehouse demand · " draws " synthetic draws per plan"))
    (mapv (fn [{:keys [name reference-budget start-backlog reduced-weeks plans]}]
            (el/details {:class "run-entry" :key name}
              (el/summary {} (str name " · " (money reference-budget) " / week baseline"))
              (el/p {} (str start-backlog " orders waiting · " reduced-weeks " reduced weeks"))
              (el/p {} (str "Weekly budgets " (apply str (interpose ", " (mapv #(money (:budget %)) plans)))))))
          states)
    (el/details {} (el/summary {} "Study revision") (el/code {} sha256))))

(defn- option-id [{:keys [section desk]}]
  (str (name section) "/" (:id desk)))

(defn- report-navigation [result report room select! dispatch!]
  (if-let [review (:review report)]
    (el/div {}
      (el/h3 {} "Wiki task revision")
      (when-let [{:keys [total validation held-out]} (:confirmation report)]
        (let [delta (fn [counts]
                      (str (:improvement counts 0) " improved, " (:regression counts 0) " regressed"))]
          (el/p {:class "wiki-confirmation"}
            (str "Across " total (if (:regression? report) " previously tested pairs · Validation " " pairs unseen by the editor · Validation ") (delta validation)
                 " · Held-out " (delta held-out)))))
      (el/p {} (str (if (:regression? report)
                         "The agent revised the task after reviewer feedback. These are repeat cases."
                         "The agent saw development results only.")
                       " Accepting the proposal saves the task in Memory. The live workflow stays unchanged."))
      (el/details {}
        (el/summary {} "Compare instructions")
        (mapv (fn [[label task]]
                (el/div {:key label}
                  (el/h4 {} label)
                  (el/p {:style {:white-space "pre-wrap"}} task)))
              [["Original" (get-in report [:tasks :original])]
               ["Revised" (get-in report [:tasks :revised])]]))
      (el/details {}
        (el/summary {} "What counts as a pass?")
        (el/p {} "A repeat must leave both pages byte-for-byte unchanged. A dispute must retain both original sources and name the missing evidence.")
        (el/p {} "For corrections, each value must be on its own source line. The overview must contain the current value and omit the old one, even if marked withdrawn. A failed check can reflect formatting or wording."))
      (el/div {:class "activity-tabs"}
        (mapv (fn [{:keys [id split]}]
                (let [active (= id (:selected result))]
                  (el/button {:key id :aria-pressed active :class (when active "selected")
                              :on-click #(select! {:report id})}
                    (str/capitalize split)))) (:reports result))
        (el/button {:class "desk-action"
                    :on-click #(dispatch! [:layout :open (reviews/destination {:room room :review review})])}
          "Review proposed task")))
    (when (next (:reports result))
      (el/element :select {:aria-label "Benchmark comparison"
                           :on-change #(select! {:report (.. % -target -value)})}
        (mapv (fn [{:keys [id title]}]
                (el/element :option {:key id :value id :selected (= id (:selected result))} title))
              (:reports result))))))

(defn view [{:keys [section desk sources selected result request] :as state} dispatch!]
  (let [navigate! #(dispatch! [:editor :simulations %])
        select! #(navigate! (assoc % :section section :room (:id desk)))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view"}
        (el/div {:class "settings-heading"}
          (el/h2 {} "Simulations")
          (when (seq sources)
            (el/element :select
              {:aria-label "Experiment"
               :on-change #(when-let [{:keys [section desk]} (first (filter (comp #{(.. % -target -value)} option-id) sources))]
                             (navigate! {:section section :room (:id desk)}))}
              (when-not selected (el/element :option {:disabled true :selected true :value ""} "Select experiment"))
              (mapv (fn [{:keys [desk title] :as item}]
                      (el/element :option {:key (option-id item) :value (option-id item) :selected (= item selected)}
                        (str title " · " (:title desk)))) sources))))
        (when (and (= "team" (:id desk)) (not= :evaluations section))
          (el/div {:class "activity-tabs"}
            (mapv (fn [[key label]]
                    (el/button {:key key :aria-pressed (= key section) :class (when (= key section) "selected")
                                :on-click #(navigate! {:section key :room (:id desk)})} label))
                  [[:experiments "Results"] [:scenarios "Scenarios"]])))
        (cond
          (nil? request) (el/p {} "No accessible experiment selected.")
          (nil? result) (el/p {} "Loading…")
          (:error result) (el/p {} "This evidence is unavailable.")
          :else
          (case (:op request)
            :scorecard (screening state dispatch! select!)
            :experiment-history (scenarios state select!)
            :shop-study (shop/view state select! dispatch!)
            :study (starting-points result)
            :evaluation-report
            (if-let [report (:comparison result)]
              (el/div {}
                (report-navigation result report (:id desk) select! dispatch!)
                (el/p {:class "team-note"} "Recorded attempts on the same cases. Expand a result to inspect failed checks and costs.")
                (scorecard/paired report))
              (el/p {} "No retained workflow evaluation for this room."))))))))
