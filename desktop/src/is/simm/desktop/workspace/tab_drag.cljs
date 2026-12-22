(ns is.simm.desktop.workspace.tab-drag
  "Native desktop drag adapter. Only the drop marker tracks pointer motion.
   A successful drop commits one layout transition."
  (:require [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.dom.elements :as el]))

(defn marker [signal]
  (el/component
    (let [{:keys [x y w h]} (iv/get-new (sp/track signal))]
      (el/div {:class "tab-drop-marker" :aria-hidden "true"
               :style {:display (if x "block" "none")
                       :left (str x "px") :top (str y "px")
                       :width (str w "px") :height (str h "px")}}))))

(defn- strip-target [bar x column]
  (let [tabs (array-seq (.querySelectorAll bar ":scope > .tab"))
        box (.getBoundingClientRect bar)
        slot (or (first (keep-indexed
                          (fn [i tab]
                            (let [r (.getBoundingClientRect tab)]
                              (when (< x (+ (.-left r) (/ (.-width r) 2))) i))) tabs))
                 (count tabs))
        edge (if-let [next (nth tabs slot nil)]
               (- (.-left (.getBoundingClientRect next)) 3)
               (+ (.-right (.getBoundingClientRect (last tabs))) 1))]
    {:target {:column column :slot slot}
     :x (max (.-left box) (min edge (- (.-right box) 3)))
     :y (+ (.-top box) 4) :w 3 :h (- (.-height box) 8)}))

(defn- destination [e layout source]
  (let [node (.-target e)
        x (.-clientX e)
        main (.closest node ".columns-container")
        column (.closest node "section[data-stack]")
        bar (.closest node ".tab-bar")
        i (when column (js/Number (.getAttribute column "data-stack")))
        box (when main (.getBoundingClientRect main))
        edge (when (and box (not bar) (layout/can-split? layout source))
               (cond (< x (+ (.-left box) 36)) :left
                     (> x (- (.-right box) 36)) :right))]
    (cond
      edge {:target edge :x (if (= edge :left) (.-left box) (- (.-right box) 36))
            :y (.-top box) :w 36 :h (.-height box)}
      (and column bar) (strip-target bar x i)
      (and column (not (some #{source} (get-in layout [:columns i :tabs]))))
      (let [r (.getBoundingClientRect column)]
        {:target {:column i} :x (.-left r) :y (.-top r) :w (.-width r) :h (.-height r)}))))

(defn install! [root signal state dispatch!]
  (let [current-layout #(:layout @state)
        source (volatile! nil)
        shown (volatile! nil)
        mark! (fn [m] (when (not= @shown m) (vreset! shown m) (sp/write! signal m)))
        end! (fn [_] (vreset! source nil) (mark! nil))
        start! (fn [e]
                 (when-let [tab (.closest (.-target e) "[data-tab-route]")]
                   (let [route (.getAttribute tab "data-tab-route")
                         data (.-dataTransfer e)]
                     (vreset! source (some #(when (= route (layout/route %)) %) (layout/tabs (current-layout))))
                     (.setData data "application/x-simmis-pane" "move")
                     (set! (.-effectAllowed data) "move"))))
        over! (fn [e]
                (when-let [k @source]
                  ;; Intercept only local tab drags, including over foreign editors.
                  (.preventDefault e)
                  (.stopPropagation e)
                  (let [m (destination e (current-layout) k)]
                    (set! (.. e -dataTransfer -dropEffect) (if m "move" "none"))
                    (mark! m))))
        leave! (fn [e] (when (and @source (not (.contains root (.-relatedTarget e)))) (mark! nil)))
        drop! (fn [e]
                (when-let [k @source]
                  (.preventDefault e)
                  (.stopPropagation e)
                  (end! e)
                  (when-let [target (:target (destination e (current-layout) k))]
                    (dispatch! [:layout :move k target]))))
        events [["dragstart" start!] ["dragover" over!] ["dragleave" leave!] ["drop" drop!] ["dragend" end!]]]
    (doseq [[event f] events] (.addEventListener root event f true))
    ;; Removing a source element can prevent the browser's dragend.
    (add-watch state ::drag
               (fn [_ _ old new]
                 (when (and @source (or (not= (:status old) (:status new))
                                        (not= (:layout old) (:layout new))))
                   (end! nil))))
    (fn []
      (remove-watch state ::drag)
      (doseq [[event f] events] (.removeEventListener root event f true)))))
