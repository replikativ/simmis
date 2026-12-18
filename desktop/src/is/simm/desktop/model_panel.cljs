(ns is.simm.desktop.model-panel
  "One explicit model request. Ordinary chat never opts into provider egress."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn running? [run] (#{:running :stopping} (:status run)))

(defn route-label [route]
  (case route "luna" "Luna" "rehearsal" "Local rehearsal" route))

(defn submit! [dispatch! [_ cmd :as event]]
  (when (or (:direct cmd) (nil? (:route cmd)) (= "rehearsal" (:route cmd))
            (js/confirm (str "Send this message and role instructions to " (route-label (:route cmd)) " for one dispatch?"
                             (when (:continue-from cmd) (str "\nInclude up to eight previous exchanges ending at Run " (:continue-from cmd)))
                             (when (:citation cmd) (str "\nInclude the contents of " (:citation cmd))))))
    (dispatch! event)))

(defn- summary [{:keys [status handle model dispatches settled? silent? usage usage-incomplete?]}]
  (str handle " · " model " · " (name status)
       (when (some? dispatches) (str " · " dispatches " dispatch"))
       (when silent? " · chose silence")
       (when settled? " · wallet closed")
       (when-let [{:keys [input output cache-read]} (:tokens usage)]
         (str " · " (or input "?") " in / " (or output "?") " out"
              (when (pos? (or cache-read 0)) (str " · " cache-read " cache read"))))
       (when usage-incomplete? " · usage unknown")))

(defn invitation [{:keys [workspace pane waiting]} dispatch! message ids]
  (let [{:keys [routes remaining blocked? runs]} (:models workspace)
        choices (for [{:keys [handle id active]} (:agents workspace)
                      :when (and active (some #{id} ids)) route routes]
                  [handle id route])]
    (when (and (seq routes) (seq ids))
      (el/div {:class "file-toolbar"}
        (when-not (some #(not= "rehearsal" %) routes)
          (el/element :small {} "Live replies are off. Rehearsal uses a scripted response."))
        (mapv (fn [[handle id route]]
                (el/button {:key (str id route) :class "thread-action"
                           :disabled (boolean (or waiting blocked? (running? (first runs)) (zero? remaining)))
                           :on-click #(submit! dispatch! [:act {:op :ask-model :agent id :message message
                                                               :room (layout/room pane) :route route}])}
                 (if (= route "rehearsal") (str "Rehearse with " handle)
                   (str "Ask " handle " via " (route-label route) " ↗"))))
              choices)))))

(defn stream [workspace message]
  (let [{:keys [trigger preview handle source] :as latest} (first (get-in workspace [:models :runs]))]
    (when (and (= message trigger) (running? latest))
      (el/div {:class "room-source" :aria-live "polite"}
        (el/element :small {} (str handle (when source (str " · Read " (:path source) " at " (:revision source)))))
        (el/div {:style {:white-space "pre-wrap"}} (or (not-empty preview) "Working…"))))))

(defn controls [{:keys [workspace pane waiting]} dispatch! draft]
  (let [{:keys [routes remaining runs blocked?]} (:models workspace)
        latest (first runs)
        active? (running? latest)
        previous (filter #(and (= (:agent draft) (:agent %)) (:published? %)) runs)
        refs (distinct (re-seq #"simmis:memory/[^\s]+" (or (:text draft) "")))
        agents (filter #(and (:id %) (:active %)) (:agents workspace))
        select! (fn [e]
                  (let [[agent route] (str/split (.. e -target -value) #":" 2)]
                    (dispatch! [:draft pane (cond-> (dissoc draft :agent :route :continue-from :citation)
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
                       (str handle " · " (route-label route) (when (not= route "rehearsal") " · external"))))))
            (when (and (:route draft) (or (seq previous) (:continue-from draft)))
              (el/element :select
                {:aria-label "Conversation history"
                 :on-change (fn [e]
                              (let [id (.. e -target -value)]
                                (dispatch! [:draft pane (if (seq id) (assoc draft :continue-from id)
                                                            (dissoc draft :continue-from))])))}
                (el/element :option {:value "" :selected (nil? (:continue-from draft))} "New conversation")
                (when (and (:continue-from draft) (not-any? #(= (:run %) (:continue-from draft)) previous))
                  (el/element :option {:selected true :value (:continue-from draft)}
                    (str "Continue · " (:continue-from draft))))
                (mapv (fn [{:keys [run trigger]}]
                        (let [prompt (some #(when (= trigger (:id %)) (:text %)) (:chat workspace))]
                          (el/element :option {:key run :value run :selected (= run (:continue-from draft))}
                            (str "Continue · " (if prompt (subs prompt 0 (min 38 (count prompt))) (subs run 0 8))))))
                      previous)))
            (when (and (:route draft) (seq refs))
              (el/element :select
                {:aria-label "File access"
                 :on-change (fn [e]
                              (let [uri (.. e -target -value)]
                                (dispatch! [:draft pane (if (seq uri) (assoc draft :citation uri)
                                                            (dissoc draft :citation))])))}
                (el/element :option {:value "" :selected (nil? (:citation draft))} "Links only")
                (mapv (fn [uri]
                        (el/element :option {:key uri :value uri :selected (= uri (:citation draft))}
                          (str "Read · " (last (str/split uri #"/"))))) refs)))
            (when (:route draft) (el/element :small {} (str remaining " dispatches available")))))
        (when blocked? (el/p {:role "alert"} "Run interrupted. Restart Studio to reconcile before another request."))
        (when latest
          (el/div {:class "file-toolbar" :role "status"}
            (el/element :small {} (summary latest))
            (when active?
              (el/button {:disabled (boolean (or waiting (= :stopping (:status latest))))
                          :on-click #(dispatch! [:act {:op :stop-model :room (layout/room pane) :run (:run latest)}])}
                "Stop Run"))))
        (when (and active? (not-any? #(= (:trigger latest) (:id %)) (:chat workspace)))
          (stream workspace (:trigger latest)))))))

(defn history [{:keys [models]}]
  (when models
    (el/details {:class "room-source"}
      (el/summary {} "Model Runs")
      (el/p {} "Room posts never spend dispatches. Select an agent and explicitly choose the conversation and file to share.")
      (mapv (fn [{:keys [run usage] :as entry}]
              (el/details {:key run}
                (el/summary {} (summary entry))
                (el/p {} (str "Run " run))
                (when-let [source (:source entry)]
                  (el/p {} (str "Read · " (:path source) " · " (:revision source))))
                (when (seq (:history entry))
                  (el/p {} (str (count (:history entry)) " previous exchanges"
                                (when (:trimmed? entry) " · older exchanges omitted")
                                " · " (str/join ", " (:history entry)))))
                (when usage
                  (el/p {} (str (if (:priced? usage)
                                  (str (:microdollars usage) " µUSD at registry rates")
                                  "Price unavailable")
                                (when-let [n (:notional-microdollars usage)]
                                  (str " · " n " µUSD notional")))))))
            (:runs models)))))
