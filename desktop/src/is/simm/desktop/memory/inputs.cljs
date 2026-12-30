(ns is.simm.desktop.memory.inputs
  "Compose the ordinary form fields over a public frame. Only Apply emits an
   input. A local edit never becomes a reading or follows us to another copy."
  (:require [is.simm.desktop.memory.forms :as forms]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.browser :as browser]
            [org.replikativ.spindel.dom.elements :as el]
            [org.replikativ.spindel.dom.render :as render :include-macros true]
            [org.replikativ.spindel.incremental.interval :as iv]))

(defn- decoded [{:keys [type choices min max]} text]
  (when (seq text)
    (case type
      "boolean" ({"true" true "false" false} text)
      "choice" (some #(when (= text (str %)) %) choices)
      ("integer" "decimal")
      (let [x (js/Number text)]
        (when (and (js/Number.isFinite x) (<= min x max)
                   (or (= "decimal" type) (js/Number.isSafeInteger x))) x))
      nil)))

(defn- row [{:keys [id label type] :as field} current draft disabled? dispatch!]
  (let [editing? (some? draft)
        text (or draft current)
        value (decoded field text)]
    (el/form {:class "simulation-input" :key id :aria-label label
              :on-submit (fn [e]
                           (.preventDefault e)
                           (when (and editing? (some? value) (not disabled?))
                             (dispatch! [:apply {:type id :value value}])))}
      (el/div {:class "simulation-field"}
        (el/strong {} label
          (when (some? (:min field))
            (el/element :small {} (str " · " (:min field) " to " (:max field)))))
        (forms/control (assoc field :required true) text disabled? #(dispatch! [:edit id %]) nil))
      (el/div {:class "simulation-actions"}
        (el/element :small {} (str "Current · " (if (seq current) (forms/shown type current) "—")))
        (when editing?
          (el/button {:type "button" :aria-label (str "Reset " label)
                      :on-click #(dispatch! [:reset id])} "Reset"))
        (el/button {:type "submit" :aria-label (str "Apply " label)
                    :disabled (or disabled? (not editing?) (nil? value))} "Apply")))))

(defn- panel [{:keys [fields values live? target edits waiting? message]} dispatch!]
  (el/div {}
    (el/div {:class "simulation-fields"}
      (mapv (fn [{:keys [id] :as field}]
              (row field (get values id) (when live? (get edits [target id]))
                   (or (not live?) waiting?) dispatch!)) fields))
    (el/div {:role "status"} (when live? message))))

(defn- snapshot [^js frame]
  (let [fields (js->clj (some-> frame .-interface .-inputs) :keywordize-keys true)
        state (some-> frame .-state)]
    (when (seq fields)
      {:fields fields :target [(.-branch frame) (.-modelId frame)]
       :live? (boolean (and state (.-live frame)))
       :values (into {} (for [{:keys [id] :as field} fields
                              :let [x (when (and state (js/Object.hasOwn state id)) (aget state id))]]
                          [id (if (and (some? x)
                                       (or (string? x) (boolean? x) (js/Number.isFinite x))
                                       (= x (decoded field (str x))))
                                (str x) "")]))})))

(defn mount!
  "As in the sheet, only invalidate the local view when its data changes."
  [host submit!]
  (let [world (sp/world {:slice-ms 0})
        state (atom {})
        signal (sp/signal world {})
        change! (fn [f & args]
                  (let [[old new] (apply swap-vals! state f args)]
                    (when (not= old new)
                      (sp/with-world world (sp/write! signal new)))))
        dispatch! (fn [[op id text]]
                    (let [{:keys [target live? waiting?]} @state]
                      (when (and live? (not waiting?))
                        (case op
                          :edit (change! assoc-in [:edits [target id]] text)
                          :reset (change! update :edits dissoc [target id])
                          :apply (submit! target id)))))
        root (sp/with-world world (sp/spin (panel (iv/get-new (sp/track signal)) dispatch!)))
        mounted (sp/with-world world (render/render! host root (browser/make-dom-discharge js/document) {:world world}))]
    {:show! (fn [frame waiting? message]
              (let [data (snapshot frame)]
                (set! (.-hidden (.-parentElement host)) (nil? data))
                (change! (fn [s] (assoc data :edits (:edits s) :waiting? waiting? :message message)))))
     :submitted! (fn [target id] (change! update :edits dissoc [target id]))
     :stop! (fn []
              (sp/with-world world
                (render/unmount! mounted)
                (sp/release! root)
                (sp/release! signal))
              (sp/release-world! world))}))
