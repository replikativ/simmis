(ns is.simm.desktop.memory.actions
  "The actions of a typed page. The server says which there are and what they
   take, checks everything again and writes the sentence about what was done."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.forms :as forms]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- today [] (.toLocaleDateString (js/Date.) "en-CA"))

(defn- filled [{:keys [inputs]}]
  (into {} (keep (fn [{:keys [id value]}] (when value [id value]))) inputs))

(defn bar
  "Buttons for the actions of this page, or the form of the one that is open."
  [{:keys [actions path revision]} editor select! open! write! blocked?]
  (let [{chosen :path :keys [values]} (:action editor)
        choose! #(select! (if % (assoc editor :action %) (dissoc editor :action)))
        run! (fn [action values]
               (write! {:op :run-action :action (:path action) :path path :basis revision :today (today)
                        :text (js/JSON.stringify (clj->js (into {} (remove (comp str/blank? val)) values)))}))]
    (when (seq actions)
      (if-let [{:keys [title button inputs] :as action} (some #(when (= chosen (:path %)) %) actions)]
        (el/form {:key chosen :class "property-form action-form" :aria-label title
                  :on-submit (fn [e] (.preventDefault e) (when-not blocked? (run! action values)))}
          (el/strong {} title)
          (mapv (fn [{:keys [kind id value] :as input}]
                  (forms/property-input (assoc input :type kind) values (boolean (or blocked? value))
                                        #(choose! {:path chosen :values (assoc values %1 %2)}) nil open!))
                (remove :value inputs))
          (el/div {:class "file-toolbar"}
            (el/button {:type "submit" :disabled blocked?} button)
            (el/button {:type "button" :on-click #(choose! nil)} "Cancel")))
        (el/div {:class "page-actions" :role "group" :aria-label "Actions"}
          (mapv (fn [{:keys [title button inputs] :as action}]
                  (el/button {:key (:path action) :class "btn desk-action" :title title :disabled blocked?
                              ;; There may be nothing left to ask.
                              :on-click #(if (every? :value inputs) (run! action (filled action))
                                             (choose! {:path (:path action) :values (filled action)}))}
                    button))
                actions))))))

(defn about
  "What the file of an action does, or why it does not work."
  [{:keys [title on inputs says problem]}]
  (cond
    problem (el/p {:role "alert"} problem)
    title (el/p {:class "team-note"}
            (str title " · offered on pages with the type " (str/join " or " on)
                 (when (seq inputs) (str " · asks for " (str/join ", " inputs))) " · “" says "”"))))
