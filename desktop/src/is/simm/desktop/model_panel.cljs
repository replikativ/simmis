(ns is.simm.desktop.model-panel
  "One explicit model request. Ordinary chat never opts into provider egress."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.notebook :as notebook]
            [org.replikativ.spindel.dom.elements :as el]))

(defn running? [run] (#{:running :stopping} (:status run)))

(defn route-label [route]
  (case route "luna" "Luna" "rehearsal" "Local rehearsal" route))

(defn submit! [dispatch! [_ cmd :as event]]
  (when (or (:direct cmd) (nil? (:route cmd)) (= "rehearsal" (:route cmd))
            (js/confirm (str "Send this message and role instructions to " (route-label (:route cmd)) " for one model call charged to the room budget?"
                             (when (:continue-from cmd) (str "\nInclude up to eight previous exchanges ending at Run " (:continue-from cmd)))
                             (when (:citation cmd) (str "\nInclude the contents of " (:citation cmd))))))
    (dispatch! event)))

(defn usd
  "A microdollar amount as dollars for display."
  [microdollars]
  (str "$" (.toFixed (/ (or microdollars 0) 1000000) 4)))

(defn- summary [{:keys [status handle model charged settled? silent? usage usage-incomplete?]}]
  (str handle " · " model " · " (name status)
       (when (some? charged) (str " · " (usd charged) " charged"))
       (when silent? " · chose silence")
       (when settled? " · wallet closed")
       (when-let [{:keys [input output cache-read]} (:tokens usage)]
         (str " · " (or input "?") " in / " (or output "?") " out"
              (when (pos? (or cache-read 0)) (str " · " cache-read " cache read"))))
       (when usage-incomplete? " · usage unknown")))

(defn invitation [{:keys [workspace pane waiting]} dispatch! message ids]
  (let [{:keys [routes microdollars blocked? runs]} (:models workspace)
        choices (for [{:keys [handle id active]} (:agents workspace)
                      :when (and active (some #{id} ids)) route routes]
                  [handle id route])]
    (when (and (seq routes) (seq ids))
      (el/div {:class "file-toolbar"}
        (when-not (some #(not= "rehearsal" %) routes)
          (el/element :small {} "Live replies are off. Rehearsal uses a scripted response."))
        (mapv (fn [[handle id route]]
                (el/button {:key (str id route) :class "thread-action"
                           :disabled (boolean (or waiting blocked? (running? (first runs)) (not (pos? microdollars))))
                           :on-click #(submit! dispatch! [:act {:op :ask-model :agent id :message message
                                                               :room (layout/room pane) :route route}])}
                 (if (= route "rehearsal") (str "Rehearse with " handle)
                   (str "Ask " handle " via " (route-label route) " ↗"))))
              choices)))))

(defn- review [{:keys [pane waiting]} dispatch! {:keys [proposal handle agent run published? review]}]
  (when (and proposal published?)
    (el/div {:class "room-source"}
      (el/strong {} (str handle " · SCI proposal"))
      (el/pre {} proposal)
      (if-let [row review]
        (if (= :rejected (:status row)) (el/span {} "Rejected") (notebook/output row))
        (el/div {:class "file-toolbar"}
          (el/element :small {} "Review before running. Changes the agent’s interpreter. Output stays private.")
          (mapv (fn [[decision label]]
                  (el/button {:key decision :disabled (boolean waiting)
                              :on-click #(dispatch! [:act {:op :repl :command run :room (layout/room pane)
                                                           :agent agent :decision decision :text proposal} pane])}
                    label))
                [[:approved "Approve and run"] [:rejected "Reject"]]))))))

(defn stream [{:keys [workspace] :as state} dispatch! message]
  (let [{:keys [preview handle source] :as latest}
        (some #(when (= message (:trigger %)) %) (get-in workspace [:models :runs]))]
    (if-not (running? latest)
      (review state dispatch! latest)
      (el/div {:class "room-source" :aria-live "polite"}
        (el/element :small {} (str handle (when source (str " · Read " (:path source) " at " (:revision source)))))
        (el/div {:style {:white-space "pre-wrap"}} (or (not-empty preview) "Working…"))))))

(defn one-off [{:keys [workspace pane drafts]} dispatch!]
  (let [draft (get drafts pane)
        choices (for [{:keys [id active handle preferred]} (:agents workspace)
                      :when (and id active) route (sort-by #(not= preferred %) (get-in workspace [:models :routes]))]
                  [id handle route])]
    (when (and (seq choices) (not (:reply draft)) (not (layout/thread pane)))
      (el/details {:class "room-source"}
        (el/summary {} "One-off request")
        (el/element :small {} "Choose a model for this draft only. Attach a revision or select prior exchanges in the composer.")
        (el/div {:class "file-toolbar"}
          (mapv (fn [[id handle route]]
                  (el/button {:key (str id route)
                              :on-click (fn []
                                          (dispatch! [:draft pane (assoc (dissoc draft :citation :continue-from)
                                                                        :agent id :route route)])
                                          (dispatch! [:layout :context pane]))}
                    (str handle " · " (route-label route)))) choices))))))

(defn controls [{:keys [workspace pane waiting] :as state} dispatch! draft]
  (let [{:keys [routes microdollars runs blocked?]} (:models workspace)
        latest (first runs)
        active? (running? latest)
        previous (filter #(and (= (:agent draft) (:agent %)) (:published? %)) runs)
        refs (distinct (re-seq #"simmis:memory/[^\s]+" (or (:text draft) "")))
        selected (some #(when (= (:agent draft) (:id %)) %) (:agents workspace))]
    (when (or latest (:route draft) blocked?)
      (el/div {:class "memory-links"}
        (when (:route draft)
          (el/div {:class "file-toolbar"}
            (el/button {:class "thread-action" :aria-label "Cancel one-off request"
                        :on-click #(dispatch! [:draft pane (dissoc draft :agent :route :continue-from :citation)])}
              (str (or (:handle selected) "Unavailable") " · " (route-label (:route draft)) " ×"))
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
            (when (:route draft) (el/element :small {} (str (usd microdollars) " room budget left")))))
        (when blocked? (el/p {:role "alert"} "Run interrupted. Restart Studio to reconcile before another request."))
        (when latest
          (el/div {:class "file-toolbar" :role "status"}
            (el/element :small {} (summary latest))
            (when active?
              (el/button {:disabled (boolean (or waiting (= :stopping (:status latest))))
                          :on-click #(dispatch! [:act {:op :stop-model :room (layout/room pane) :run (:run latest)}])}
                "Stop Run"))))
        (when (and active? (not-any? #(= (:trigger latest) (:id %)) (:chat workspace)))
          (stream state dispatch! (:trigger latest)))))))

(defn history [{:keys [workspace] :as state} dispatch!]
  (when-let [models (:models workspace)]
    (el/details {:class "room-source"}
      (el/summary {} "Model Runs")
      (el/p {} "Direct requests use the selected assistant’s conversation. One-off requests can include a chosen file revision.")
      (mapv (fn [{:keys [run usage] :as entry}]
              (el/details {:key run}
                (el/summary {} (summary entry))
                (el/p {} (str "Run " run))
                (review state dispatch! entry)
                (when-let [source (:source entry)]
                  (el/p {} (str "Read · " (:path source) " · " (:revision source))))
                (when-let [{:keys [estimated-input capacity output-reserve prior-sources tools]} (:context entry)]
                  (el/p {} (str "Context · ≈" estimated-input " of " capacity " input tokens · "
                                output-reserve " reserved for output"
                                (when (pos? prior-sources)
                                  (str " · " prior-sources " earlier sources rechecked"))
                                (when (seq tools) " · SCI proposals only"))))
                (when (or (seq (:history entry)) (:trimmed? entry))
                  (el/p {} (str (count (:history entry)) " previous exchanges"
                                (when (:trimmed? entry) " · older exchanges omitted")
                                (when (seq (:history entry)) (str " · " (str/join ", " (:history entry)))))))
                (when usage
                  (el/p {} (str (if (:priced? usage)
                                  (str (:microdollars usage) " µUSD at provider rates")
                                  "Price unavailable")
                                (when-let [n (:notional-microdollars usage)]
                                  (str " · " n " µUSD notional")))))))
            (:runs models)))))
