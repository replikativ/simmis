(ns is.simm.desktop.timeline
  "Each mounted transcript owns a reading position. Expansion state is local
   to its keyed rows. Only admitted public activity labels reach this view."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- offset [box row]
  (- (.-top (.getBoundingClientRect row)) (.-top (.getBoundingClientRect box))))

(defn- capture [box]
  (when (< (.-scrollTop box) -12)
    (let [top (.-top (.getBoundingClientRect box))]
      (some (fn [row]
              (when (> (.-bottom (.getBoundingClientRect row)) top)
                [(.getAttribute row "data-message") (offset box row)]))
            (array-seq (.querySelectorAll box "[data-message]"))))))

(defn follow! [box]
  ;; The flex column is reversed so zero follows the live edge. Pin the
  ;; first visible message by identity when rows are prepended or expanded.
  (let [anchor (volatile! nil)
        loading? #(= "true" (.getAttribute box "data-loading"))
        remember! (fn []
                    (when-not (loading?)
                      (vreset! anchor (capture box))
                      (.toggle (.-classList box) "reading-history" (boolean @anchor))))
        restore! (fn []
                   (when-not (loading?)
                     (let [[id y] @anchor
                           row (when id (.querySelector box (str "[data-message='" id "']")))]
                       (cond
                         row (set! (.-scrollTop box) (+ (.-scrollTop box) (- (offset box row) y)))
                         :else (set! (.-scrollTop box) 0))
                       (remember!))))
        observer (js/MutationObserver. restore!)]
    (.observe observer box #js {:subtree true :childList true :characterData true
                                :attributes true :attributeFilter #js ["open" "data-loading" "data-cursor"]})
    (.addEventListener box "scroll" remember!)
    (restore!)
    (fn [] (.disconnect observer) (.removeEventListener box "scroll" remember!))))

(defn activity [work]
  (when (seq work)
    (el/div {:class "work-list"}
      (mapv (fn [group]
              (let [failed (count (filter #(#{:failed :cancelled} (:status %)) group))
                    run (:run (first group))]
                (el/details {:class "work-group" :key (:id (first group))}
                  (el/summary {} (str (count group) (if (= 1 (count group)) " action" " actions")
                                      (when (pos? failed) (str " · " failed " failed or cancelled"))))
                  (when run (el/code {} (str "Run " run)))
                  (mapv (fn [{:keys [id tool kind verb status]}]
                          (el/div {:key id :class "work-item"}
                            (el/span {} (or tool (str (name kind) " · " (name verb))))
                            (when status (el/span {} (name status))))) group))))
            (partition-by :run work)))))

(defn reference [text dispatch!]
  (when-let [[_ id] (re-find #"^Synthetic campaign screening · Scorecard ([a-f0-9-]{36})(?:\n|$)" text)]
    (el/button {:class "thread-action"
                :on-click (fn [_] (dispatch! [:scorecard id]) (dispatch! [:layout :open :campaigns]))}
      "Inspect comparison")))

(defn suggestions [workspace text]
  (when (re-matches #"/[a-z]*" text)
    (filterv #(str/starts-with? (:name %) text)
             (cond-> [{:name "/quote" :label "Quote the last message"
                       :value (when-let [msg (last (:chat workspace))]
                                (str "> " (str/replace (:text msg) "\n" "\n> ") "\n\n"))}]
               (:guide-enabled workspace)
               (into [{:name "/intake" :label "Check intake fields" :value "@guide intake "}
                      {:name "/research" :label "Draft a research plan" :value "@guide research "}])
               (and (:guide-enabled workspace) (:checklist workspace))
               (conj {:name "/check" :label "Check the room’s required keys" :value "@guide check "})))))
