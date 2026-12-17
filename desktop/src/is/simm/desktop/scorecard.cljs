(ns is.simm.desktop.scorecard
  "Render retained evidence. Only the explicit run action admits work."
  (:require [is.simm.desktop.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- percent [p] (str (js/Math.round (* 100 p)) "%"))

(defn- markdown [id rows]
  (str "Synthetic campaign screening · Scorecard " id
       (apply str (for [{:keys [candidate passed attempts cost-usd]} rows]
                    (str "\n- " candidate " · " passed "/" attempts " passed · "
                         (if (some? cost-usd) (str "USD " cost-usd) "unknown cost"))))
       "\nThree synthetic cases. Inconclusive."))

(defn- result [{:keys [rows attempts id]} dispatch!]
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

(defn view [{:keys [waiting evaluation actions scorecard-id]} dispatch!]
  (when (and (some #{"simmis_benchmark"} actions) (not= :denied (:error evaluation)))
    (let [{:keys [report history running interrupted error]} evaluation]
      (el/div {:class "team-stack scorecard"}
        (el/h3 {} "Synthetic campaign screening")
        (el/p {} "Compare signup alone with a nested screening worker. Six offline attempts, no provider calls or messages sent.")
        (el/div {:class "file-toolbar"}
          (el/button {:class "btn btn-primary" :disabled (boolean (or waiting running))
                      :on-click #(do (dispatch! [:scorecard nil])
                                     (dispatch! [:act (cond-> {:op :benchmark :room "studio"}
                                                       interrupted (assoc :command interrupted))]))}
            (cond running "Running comparison…" interrupted "Resume comparison" :else "Run comparison"))
          (when (or scorecard-id (seq history))
            (el/element :select {:aria-label "Retained comparison"
                                 :on-input #(dispatch! [:scorecard (not-empty (.. % -target -value))])}
              (el/element :option {:value "" :selected (nil? scorecard-id)} "Latest comparison")
              (mapv (fn [{:keys [id created]}]
                      (el/element :option {:key id :value id :selected (= id scorecard-id)}
                        (str (.toLocaleString (js/Date. created)) " · " (subs id 0 8)))) history))))
        (when error (el/p {:role "alert"} "Comparison unavailable."))
        (cond error nil
              (not= scorecard-id (:selection evaluation)) (el/p {} "Loading comparison…")
              report (result report dispatch!))))))
