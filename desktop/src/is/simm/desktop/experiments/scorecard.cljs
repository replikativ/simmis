(ns is.simm.desktop.experiments.scorecard
  "Render retained evidence. Only the explicit run action admits work."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- percent [p] (str (js/Math.round (* 100 p)) "%"))

(defn- markdown [id rows]
  (str "Synthetic campaign screening · Scorecard " id
       (apply str (for [{:keys [candidate passed attempts cost-usd]} rows]
                    (str "\n- " candidate " · " passed "/" attempts " passed · "
                         (if (some? cost-usd) (str "USD " cost-usd) "unknown cost"))))
       "\nThree synthetic cases. Inconclusive."))

(defn result [{:keys [rows attempts id]} dispatch!]
  (el/div {:class "property-table"}
    (el/element :table {}
      (el/element :thead {} (el/element :tr {}
        (mapv #(el/element :th {:key %} %) ["Candidate" "Passed" "Rate" "95% interval" "Paid"])))
      (el/element :tbody {}
        (mapv (fn [{:keys [candidate passed attempts rate interval cost-usd]}]
                (el/element :tr {:key candidate}
                  (el/element :td {} candidate)
                  (el/element :td {} (str passed " / " attempts))
                  (el/element :td {} (percent rate))
                  (el/element :td {} (if interval (str (percent (first interval)) " – " (percent (last interval))) "Unavailable"))
                  (el/element :td {} (if (some? cost-usd) (str "USD " cost-usd) "Unknown")))) rows)))
    (el/p {} "Three synthetic cases are too few to establish a winner. Intervals are 95% Jeffreys intervals.")
    (el/code {} (str "Scorecard " id))
    (let [summary (markdown id rows)]
      (el/div {:class "file-toolbar"}
        (el/button {:on-click #(dispatch! [:cite (layout/pane :room "studio") summary])}
          "Discuss in Research studio")
        (el/element :a {:download (str "scorecard-" id ".md")
                        :href (str "data:text/markdown;charset=utf-8," (js/encodeURIComponent summary))}
          "Download summary")))
    (mapv (fn [{:keys [id candidate case passed expected actual steps settlement attempt-id]}]
            (el/details {:key id :class "room-source"}
              (el/summary {} (str (if passed "Pass" "Fail") " · " candidate " / " case))
              (el/p {} (str "Expected " expected " · Returned " actual))
              (el/code {} (str "Attempt " attempt-id))
              (el/code {} (str "Run " id " · " settlement))
              (mapv (fn [{:keys [name result id settlement]}]
                      (el/div {:key name}
                        (el/strong {} name) (el/span {} (str " · " result))
                        (when id (el/code {} (str "Child Run " id " · " settlement))))) steps))) attempts)))

(defn- workflow [{:keys [report version review installed starter running]} busy? dispatch!]
  (let [{:keys [id policy ranking screening-passed?]} report
        {:keys [parent proof source basis]} policy
        open! (fn [key] (dispatch! [:scorecard key]))
        decide! (fn [decision]
                  (dispatch! [:act {:op :decide-workflow :room "studio" :scorecard id
                                    :decision decision :basis version}]))]
    (el/div {}
      (when installed
        (el/button {:on-click #(open! installed)} (str "Installed simulation · " (subs installed 0 8))))
      (when ranking
        (el/details {:class "room-source"}
          (el/summary {} (str "Sampled policies · " (get-in ranking [:population "screened"] 0)
                              " of 32 screened"))
          (el/p {} (str "Uniform prior · −1 log weight per failed case · systematic resampling · seed "
                        (:seed ranking) ". This ranking never installs a worker."))
          (mapv (fn [k generation]
                  (el/p {:key k} (str k " · " (if (:resampled? generation)
                                                (str "parent indices " (pr-str (:ancestors generation)))
                                                "no resampling"))))
                (:cases ranking) (:history ranking))))
      (when policy
        (el/details {:class "room-source" :key id}
          (el/summary {} (str "Review tested worker" (when review (str " · " (name (:decision review))))))
          (when parent (el/button {:on-click #(open! parent)} (str "Parent · " (subs parent 0 8))))
          (when proof (el/p {} (str (:path proof) " · " (:revision proof))))
          (el/element :pre {} source)
          (when-not review
            (el/div {:class "file-toolbar"}
              (if (and screening-passed? (= basis version))
                (el/button {:disabled busy? :on-click #(decide! "approved")} "Install for simulations")
                (el/span {} (if screening-passed? "Re-test against the current installation." "Screening checks failed.")))
              (el/button {:disabled busy? :on-click #(decide! "rejected")} "Reject worker")))))
      (el/details {:class "room-source" :key (str "fork-" id)}
        (el/summary {} "Test a variation")
        (el/p {} "Return true for review or false for hold. A pinned Studio .clj citation replaces the editor input.")
        (el/form {:on-submit
                  (fn [e]
                    (.preventDefault e)
                    (let [data (js/FormData. (.-currentTarget e))
                          uri (not-empty (.trim (.get data "citation")))]
                      (open! nil)
                      (dispatch! [:act (cond-> {:op :benchmark :room "studio"}
                                         id (assoc :parent id)
                                         uri (assoc :citation uri)
                                         (nil? uri) (assoc :source (.get data "source")))])))}
          (el/element :textarea {:name "source" :rows 5 :aria-label "Screening worker source"
                                 :maxlength 12000 :value (or source starter)})
          (el/input {:name "citation" :aria-label "Pinned worker citation" :placeholder "simmis:memory/… (optional)"})
          (el/button {:type "submit" :disabled (boolean (or busy? running))} "Fork and test"))))))

(defn picker [{:keys [history report]} selected open!]
  (when (or selected (seq history))
    (el/element :select {:aria-label "Retained comparison"
                         :on-input #(open! (not-empty (.. % -target -value)))}
      (el/element :option {:value "" :selected (nil? selected)} "Latest comparison")
      (mapv (fn [{:keys [id created]}]
              (el/element :option {:key id :value id :selected (= id selected)}
                (str (.toLocaleString (js/Date. created)) " · " (subs id 0 8))))
            (cond-> history
              (and selected (= selected (:id report)) (not-any? #(= selected (:id %)) history))
              (conj report))))))

(defn view [{:keys [waiting evaluation actions scorecard-id]} dispatch!]
  (when (and (some #{"simmis_benchmark"} actions) (not= :denied (:error evaluation)))
    (let [{:keys [report running interrupted error]} evaluation]
      (el/div {:class "team-stack scorecard"}
        (el/h3 {} "Synthetic campaign screening")
        (el/p {} "Compare signup alone with a nested screening worker. Six offline attempts, no provider calls or messages sent.")
        (el/div {:class "file-toolbar"}
          (el/button {:class "btn desk-action" :disabled (boolean (or waiting running))
                      :on-click #(do (dispatch! [:scorecard nil])
                                     (dispatch! [:act (cond-> {:op :benchmark :room "studio"}
                                                       interrupted (assoc :command interrupted))]))}
            (cond running "Running comparison…" interrupted "Resume comparison" :else "Run comparison"))
          (picker evaluation scorecard-id #(dispatch! [:scorecard %])))
        (when error (el/p {:role "alert"} "Comparison unavailable."))
        (cond error nil
              (not= scorecard-id (:selection evaluation)) (el/p {} "Loading comparison…")
              :else (el/div {}
                      (workflow evaluation (boolean waiting) dispatch!)
                      (when report
                        (el/div {}
                          (el/button {:class "desk-action"
                                      :on-click #(do (dispatch! [:editor :simulations {:room "studio" :section :experiments :card (:id report)}])
                                                     (dispatch! [:layout :open :simulations]))}
                            "View experiment")
                          (result report dispatch!)))))))))

(defn- attempt [{:keys [passed failed attempt model elapsed charged recheck stopped-by]}]
  (el/element :td {}
    (el/details {}
      (el/summary {} (cond passed "Pass"
                           (= :model-steps stopped-by) "Failed · Step limit"
                           :else "Failed"))
      (when (seq failed) (el/p {} (str "Checks " (str/join ", " failed))))
      (when recheck
        (el/p {} (if (seq (:failed recheck))
                   (str "Regrade missed " (str/join ", " (:failed recheck)))
                   "Regrade passed all applicable checks")))
      (el/div {} model)
      (el/div {} (str (if elapsed (str (.toFixed (/ elapsed 1000) 1) " s") "Time unavailable")
                      " · " (if (some? charged) (str "$" (.toFixed (/ charged 1e6) 6) " charged") "Charge unavailable")))
      (el/code {} attempt))))

(defn paired [{:keys [title left right rows total basis dataset changes author rubric]}]
  (el/details {:class "run-entry workflow-comparison" :open true :key (str basis "/" (:split dataset))}
    (el/summary {} (str "Evaluation · " title))
    (when author
      (el/p {} (str "Original " (:passed left) "/" total " passed · Revised " (:passed right) "/" total
                    " passed · " (:improvement changes 0) " improved · " (:regression changes 0) " regressed")))
    (el/p {} (str total " paired attempts · Retained results only"
                  (when (> total (count rows)) " · First 32 pairs, regressions first")))
    (when rubric
      (el/details {:class "wiki-regrade"}
        (el/summary {} (if (:original? rubric) "Results by criterion" "Regrade by criterion"))
        (el/p {} (str (when-not (:original? rubric) "Same outputs, original grades unchanged. ")
                      "Cases with no new evidence only test preservation."))
        (el/element :table {}
          (el/element :thead {}
            (el/element :tr {}
              (el/element :th {} "Criterion") (el/element :th {} "Original") (el/element :th {} "Revised")))
          (el/element :tbody {}
            (mapv (fn [{:keys [label left right]}]
                    (el/element :tr {:key label}
                      (el/element :th {} label) (el/element :td {} left) (el/element :td {} right)))
                  (:rows rubric))))
        (el/code {} (str "Checker " (:checker rubric)))))
    (el/div {:class "property-table"}
      (el/element :table {}
        (el/element :thead {}
          (el/element :tr {}
            (el/element :th {} "Case")
            (mapv (fn [[side arm]]
                    (el/element :th {:key side}
                      (if author
                        (if (= side "A") "Original" "Revised")
                        (str side " · " (:candidate arm)))))
                  [["A" left] ["B" right]])))
        (el/element :tbody {}
          (mapv (fn [{:keys [case repetition left right]}]
                  (el/element :tr {:key (str case "/" repetition)}
                    (el/element :th {} (str case " · " (inc repetition)))
                    (attempt left) (attempt right))) rows))))
    (el/details {}
      (el/summary {} "Evidence and revisions")
      (when author
        (el/p {} (str "Task revised by " (:model author) " · Run " (:run author))))
      (when (:split dataset)
        (el/p {} (str "Dataset · " (:split dataset) " · " (:id dataset))))
      (el/p {} (str "Evaluation basis " basis))
      (mapv (fn [[side arm]]
              (el/p {:key side}
                (str side " · Workflow " (:workflow arm) " · Scorecard " (:scorecard arm)
                     (when-let [charge (:charged arm)]
                       (str " · $" (.toFixed (/ charge 1e6) 6) " ledger charge"))
                     (when-let [prior (:confirmed-from arm)] (str " · Validation scorecard " prior))
                     (when-let [rev (:memory-revision arm)] (str " · Memory revision " rev)))))
            [["A" left] ["B" right]]))))
