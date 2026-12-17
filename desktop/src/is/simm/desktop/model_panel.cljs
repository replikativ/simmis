(ns is.simm.desktop.model-panel
  "One explicit model request. Ordinary chat never opts into provider egress."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn running? [run] (#{:running :stopping} (:status run)))

(defn submit! [dispatch! [_ cmd :as event]]
  (when (or (not= "luna" (:route cmd))
            (js/confirm "Send this message and the agent’s role instructions to Codex Luna? This uses one Studio dispatch. No files or prior messages are sent."))
    (dispatch! event)))

(defn- summary [{:keys [status handle model dispatches settled? usage usage-incomplete?]}]
  (str handle " · " model " · " (name status)
       (when (some? dispatches) (str " · " dispatches " dispatch"))
       (when settled? " · wallet closed")
       (when-let [{:keys [input output cache-read]} (:tokens usage)]
         (str " · " (or input "?") " in / " (or output "?") " out"
              (when (pos? (or cache-read 0)) (str " · " cache-read " cache read"))))
       (when usage-incomplete? " · usage unknown")))

(defn controls [{:keys [workspace pane waiting]} dispatch! draft]
  (let [{:keys [routes remaining runs blocked?]} (:models workspace)
        latest (first runs)
        active? (running? latest)
        agents (filter #(and (:id %) (:active %)) (:agents workspace))
        select! (fn [e]
                  (let [[agent route] (str/split (.. e -target -value) #":")]
                    (dispatch! [:draft pane (cond-> (dissoc draft :agent :route)
                                             route (assoc :agent agent :route route))])))]
    (when (or latest (:route draft) (seq agents))
      (el/div {:class "memory-links"}
        (when (or (:route draft) (seq agents))
          (el/div {:class "file-toolbar"}
            (el/element :select {:aria-label "Send as" :on-change select!}
              (el/element :option {:value "" :selected (nil? (:route draft))} "Room message")
              (when (and (:route draft)
                         (not (and (some #(= (:agent draft) (:id %)) agents) (some #{(:route draft)} routes))))
                (el/element :option {:value "unavailable" :disabled true :selected true} "Choose a new route"))
              (vec (for [{:keys [id handle]} agents route routes]
                     (el/element :option {:key (str id route) :value (str id ":" route)
                                          :selected (= [id route] [(:agent draft) (:route draft)])}
                       (str handle " · " (if (= route "luna") "Luna · external" "Local rehearsal"))))))
            (el/element :small {} (str remaining " Studio dispatches available"))))
        (when blocked? (el/p {:role "alert"} "Run interrupted. Restart Studio to reconcile before another request."))
        (when latest
          (el/div {:class "file-toolbar" :role "status"}
            (el/element :small {} (summary latest))
            (when active?
              (el/button {:disabled (boolean (or waiting (= :stopping (:status latest))))
                          :on-click #(dispatch! [:act {:op :stop-model :room (layout/room pane) :run (:run latest)}])}
                "Stop Run"))))
        (when (seq (:preview latest))
          (el/div {:style {:max-height "6em" :overflow "auto" :white-space "pre-wrap"}}
            (:preview latest)))))))

(defn history [{:keys [models]}]
  (when models
    (el/details {:class "room-source"}
      (el/summary {} "Model Runs")
      (el/p {} "Add an agent, then choose it in the composer. Each request uses only the selected agent and this message.")
      (mapv (fn [{:keys [run usage] :as entry}]
              (el/details {:key run}
                (el/summary {} (summary entry))
                (el/p {} (str "Run " run))
                (when usage
                  (el/p {} (str (if (:priced? usage)
                                  (str (:microdollars usage) " µUSD at registry rates")
                                  "Price unavailable")
                                (when-let [n (:notional-microdollars usage)]
                                  (str " · " n " µUSD notional")))))))
            (:runs models)))))
