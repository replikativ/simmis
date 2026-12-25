(ns is.simm.desktop.memory.sheet-bar
  "What is around the cells: toolbar, sheet tabs, menus. The views show plain
   data and send what was chosen as data, `[:style {:bold true}]`. A menu is an
   ordinary value too, so there is at most one and nothing to clean up."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.sheet-grid :as grid]
            [is.simm.desktop.memory.sheet-paint :as paint]
            [is.simm.desktop.memory.sheet-sim :as sim]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.browser :as browser]
            [org.replikativ.spindel.dom.elements :as el :include-macros true]
            [org.replikativ.spindel.dom.render :as render :include-macros true]
            [org.replikativ.spindel.incremental.interval :as iv]))

(def ^:private formats
  [["General" "Automatic"] ["0" "1235"] ["#,##0" "1,235"] ["#,##0.00" "1,234.50"] ["$#,##0.00" "$1,234.50"] ["€#,##0.00" "€1,234.50"]
   ["#,##0.00;[Red]-#,##0.00" "Red below zero"] ["0%" "12%"] ["0.0%" "12.3%"] ["yyyy-mm-dd" "2026-12-24"] ["d mmm yyyy" "24 Dec 2026"] ["h:mm" "13:30"] ["[h]:mm" "26:15"] ["@" "Text"]])
(def ^:private sizes [8 9 10 11 12 14 16 18 20 24 28 36 48])
(def ^:private swatches
  ["#000000" "#595959" "#a6a6a6" "#ffffff" "#c62828" "#e07b00" "#c79a00" "#2e7d32" "#0e7490" "#1f4e79" "#2563eb" "#7b2d8e"
   "#f2f2f2" "#d9d9d9" "#fde2e1" "#fdebd3" "#fff4c2" "#dff2df" "#d5f0f4" "#dbe6fd" "#e9dcf5" "#fbdce9" "#ffe699" "#b7dfb9"])
(def ^:private glyphs
  {:left "M2 4h12M2 8h8M2 12h10" :center "M2 4h12M4 8h8M3 12h10" :right "M2 4h12M6 8h8M4 12h10" :wrap "M2 4h12M2 8h9a2.5 2.5 0 0 1 0 5H8m2-2-2 2 2 2"
   :merge "M2 3h12v10H2zM5 8h6M7 6 5 8l2 2M9 6l2 2-2 2" :borders "M2.5 2.5h11v11h-11zM8 2.5v11M2.5 8h11" :chart "M3 13V8M7 13V3M11 13V6M1.5 13.5h13" :find "M7 2.5a4.5 4.5 0 1 1 0 9 4.5 4.5 0 0 1 0-9M10.5 10.5 14 14"
   :fill "M3 9l5-5 4.5 4.5L8 13H6zM7 3l2 2M14 10.5s1 1.5 0 2.5-2-1 0-2.5" :undo "M6 3 2.5 6.5 6 10M3 6.5h6a4 4 0 0 1 0 7H6" :redo "M10 3l3.5 3.5L10 10M13 6.5H7a4 4 0 0 0 0 7h3" :simulate "M1.5 13.5h13M2 12c3.5 0 3.5-8.5 6-8.5s2.5 8.5 6 8.5M8 3.5v10"})

(defn- content [x]
  (if (string? x) x
      (el/svg {:viewBox "0 0 16 16" :width "16" :height "16" :aria-hidden "true" :fill "none" :stroke "currentColor" :stroke-width "1.4" :stroke-linecap "round" :stroke-linejoin "round"}
        (el/element :path {:d (glyphs x)}))))
(defn- button [act shown label command & [{:keys [off? mark class] :as more}]]
  (let [on? (when (contains? more :on?) (boolean (:on? more)))]
   (el/button {:key label :type "button" :class (or class "thread-action") :title label :disabled (boolean off?) :data-mark mark
              :aria-label (when (or (keyword? shown) (< (count shown) 4)) label) :aria-pressed (when (some? on?) (str on?)) :on-click #(act command %)}
    (content shown))))
(defn- line [k] (el/i {:key k :class "sheet-space"}))
(defn- choice [act class label value options command]
  (el/select {:key label :class (str "sheet-format " class) :aria-label label :value value :on-change #(act (command (.. % -target -value)))}
    (mapv (fn [[v text]] (el/option {:key v :value v :selected (= v value)} text)) options)))
(defn- field [act label id]
  (el/input {:key label :class "sheet-search" :aria-label label :placeholder label :autocomplete "off" :data-field id :on-keydown #(act [:find-key] %)}))

;; ------------------------------------------------------------------ the rows

(defn book-bar "What is typed in the two fields stays theirs until it is taken." [{:keys [status save? newer? changed? fixed?]} act]
  (let [{:keys [text problem? go?]} status]
    (el/div {:class "sheet-bar"}
      (el/input {:class "sheet-name" :aria-label "Go to cell" :autocomplete "off" :on-focus #(.select (.-target %)) :on-keydown #(act [:go-to] %) :on-blur #(act [:shown])})
      (el/textarea {:class "sheet-formula" :aria-label "Content of the cell" :spellcheck "false" :rows "1" :disabled (boolean fixed?)})
      (el/span {:class (str "sheet-status" (when problem? " sheet-problem") (when go? " sheet-goto")) :role "status" :on-click #(when go? (act [:next-difference]))} text)
      (el/button {:class "thread-action" :hidden (not newer?) :title "Apply your changes to the newer revision" :on-click #(act [:latest])} "Continue on latest")
      (el/button {:class "desk-action" :hidden (not changed?) :disabled (not save?) :title "Save a revision (Ctrl+S)" :on-click #(act [:save])} "Save")
      (el/button {:class "thread-action" :hidden (not changed?) :title "Discard all changes" :on-click #(act [:discard])} "Discard"))))

(defn tools [{:keys [editable? undo? redo? style example]} act]
  (let [{:keys [format size bold italic underline strike align wrap]} style format (or format "General") size (str (or size 11))
        find (button act :find "Find and replace (Ctrl+F)" [:find])
        aligned #(let [on? (= align %3)] (button act %1 %2 [:style {:align (if on? "" %3)}] {:on? on?}))]
    (el/div {:class "sheet-tools"}
      (if-not editable? find
        [(button act :undo "Undo (Ctrl+Z)" [:undo] {:off? (not undo?)}) (button act :redo "Redo (Ctrl+Y)" [:redo] {:off? (not redo?)}) (line "a")
         (choice act "sheet-size" "Text size" size (cond->> (mapv (fn [n] [(str n) (str n)]) sizes) (not (some #(= size (str %)) sizes)) (into [[size size]])) #(vector :style {:size (js/Number %)}))
         (button act "B" "Bold (Ctrl+B)" [:style {:bold (not bold)}] {:on? bold}) (button act "I" "Italic (Ctrl+I)" [:style {:italic (not italic)}] {:on? italic :mark "italic"})
         (button act "U" "Underline (Ctrl+U)" [:style {:underline (not underline)}] {:on? underline :mark "underline"}) (button act "S" "Strikethrough" [:style {:strike (not strike)}] {:on? strike :mark "strike"})
         (button act "A" "Text colour" [:menu :ink]) (button act :fill "Fill colour" [:menu :fill]) (button act :borders "Borders" [:menu :borders]) (line "b")
         (aligned :left "Align left" "left") (aligned :center "Align centre" "center") (aligned :right "Align right" "right") (button act :wrap "Wrap text" [:style {:wrap (not wrap)}] {:on? wrap}) (button act :merge "Merge or unmerge cells" [:merge]) (line "c")
         (choice act "" "Number format" format (cond-> formats (not (some #(= format (first %)) formats)) (conj [format example])) #(vector :style {:format %}))
         (button act ".0−" "Fewer decimals" [:decimals false]) (button act ".0+" "More decimals" [:decimals true]) (line "d")
         (button act "Σ" "Sum" [:total]) (button act "Cells ▾" "Insert, delete, hide" [:menu :cells]) (button act "Data ▾" "Sort, filter, freeze" [:menu :data])
         (button act :chart "Insert a chart of the selected cells" [:menu :chart]) (button act :simulate "What if some numbers turn out different?" [:simulate]) find]))))

(defn finding [{:keys [open? editable? found]} act]
  (el/div {:class "sheet-tools sheet-finding" :hidden (not open?)}
    (field act "Find" "find") (el/span {:key "found" :class "sheet-found"} (or found ""))
    (button act "↑" "Previous" [:find true]) (button act "↓" "Next" [:find false])
    (when editable? [(field act "Replace with" "replace")
                     (button act "Replace" "Replace in this cell" [:replace false]) (button act "Replace all" "Replace in all sheets" [:replace true])])
    (button act "×" "Close" [:end-find])))

(defn- selected! [^js node] (when node (.focus node) (.select node)))

(defn foot [{:keys [tabs renaming editable? total]} act]
  (el/div {:class "sheet-foot"}
    (el/div {:class "sheet-tabs"}
      (mapv (fn [{:keys [index name on?]}]
              (if (and on? renaming)
                (el/input {:key "renaming" :class "sheet-rename" :aria-label "Name of the sheet" :maxlength "31" :ref (fn [^js node] (when node (set! (.-value node) name) (selected! node)))
                           :on-blur #(act [:renamed (.. % -target -value)])
                           :on-keydown #(do (.stopPropagation %) (case (.-key %) "Enter" (act [:renamed (.. % -target -value)]) "Escape" (act [:renamed nil]) nil))})
                (el/button {:key index :type "button" :class "thread-action" :title (str name (when editable? ". Double-click to rename"))
                                    :on-click #(act [:sheet index]) :on-dblclick #(act [:rename]) :on-contextmenu #(act [:sheet-menu index] %) :aria-current (when on? "true")} name))) tabs)
      (when editable? (button act "+" "Add a sheet" [:add-sheet]))
      (when editable? (button act "⋯" "Rename, move or delete this sheet" [:menu :sheet])))
    (el/span {:class "sheet-total"} (or total ""))))

;; --------------------------------------------------------------------- menus

(defn- open! "Place a menu at its point, inside the window." [act id [x y] ^js node]
  (when node
    (.addEventListener node "toggle" #(when (= "closed" (.-newState %)) (act [:closed id])))
    (.showPopover node)
    (let [box (.getBoundingClientRect node)]
      (set! (.. node -style -left) (str (max 6 (min x (- js/innerWidth (.-width box) 6))) "px")) (set! (.. node -style -top) (str (max 6 (min y (- js/innerHeight (.-height box) 6))) "px")))
    (some-> (.querySelector node "input,button:not(:disabled)") .focus)))
(defn- arrows! [^js event]
  (when-let [by ({"ArrowDown" 1 "ArrowUp" -1} (.-key event))]
    (let [all (vec (array-seq (.querySelectorAll (.-currentTarget event) "button:not(:disabled),input"))) i (.indexOf all (.-activeElement js/document))]
      (when (seq all) (.preventDefault event) (.focus (nth all (mod (+ i by) (count all))))))))
(defn- pick [act label command] (el/button {:key label :type "button" :class "thread-action" :on-click #(act [:pick command])} label))

(defn- filter-choices [{:keys [column area values on search other? more]} act]
  (let [shown (filterv #(str/includes? (str/lower-case %) (str/lower-case search)) values) check (fn [k text on? command] (el/label {:key k :class "sheet-check"} (el/input {:type "checkbox" :checked on? :on-change #(act command)}) text))]
    [(pick act "Sort first to last" [:sort false column area]) (pick act "Sort last to first" [:sort true column area]) (el/hr {:key "line"})
     (when other? (el/p {:key "other"} "This column has a condition set in Excel. Choosing values replaces it."))
     (el/input {:key "search" :type "search" :class "sheet-search" :aria-label "Search values" :placeholder "Search values" :value search :on-input #(act [:filter {:search (.. % -target -value)}])})
     (el/div {:key "values" :class "sheet-values"}
       (check "all" "All" (every? on shown) [:filter {:on (reduce (if (every? on shown) disj conj) on shown)}])
       (mapv (fn [v] (check (str "v" v) (if (= "" v) "(empty)" v) (contains? on v) [:filter {:on ((if (on v) disj conj) on v)}])) shown))
     (when more (el/p {:key "more"} (str "The first 1,000 of " more " values.")))
     (el/div {:key "do" :class "sheet-row"} (button act "Apply" "Apply the filter" [:filter-by column area values (filterv on shown)]) (pick act "Remove filter" [:command {:unfilter true}]))]))

(defn menu "One small window over the page, or nothing." [{:keys [id at kind items color] :as shown} act]
  (el/div {}
    (when shown
      (el/div {:key id :class (str "sheet-pop " (name kind)) :popover "auto" :on-keydown arrows! :ref #(open! act id at %)}
        (case kind
          :colors (let [k (:of shown) dark? (paint/dark?)]
                    [(el/div {:key "all" :class "sheet-swatches"}
                       (mapv (fn [hex] (el/button {:key hex :type "button" :class "thread-action" :aria-label (str (if (= k :ink) "Text " "Fill ") hex) :title (str (if (= k :ink) "Text " "Fill ") hex) :style {:background-color (paint/paper dark? hex)} :on-click #(act [:pick [:style {k hex}]])})) swatches))
                     (el/label {:key "other"} "Another " (el/input {:type "color" :class "sheet-custom" :aria-label "Another colour" :value color :on-change #(act [:pick [:style {k (.. % -target -value)}]])}))
                     (pick act (if (= k :ink) "Automatic" "No fill") [:style {k ""}])])
          :filter-menu (filter-choices shown act)
          (into [] (map-indexed (fn [i item] (if item (pick act (first item) (second item)) (el/hr {:key (str "line" i)})))) items))))))

;; ---------------------------------------------------------------- all of it

(defn mount!
  "Show a workbook in `host`. Its views live in a world of their own, so that
   scrolling and typing do not concern the rest of the page. Returns what takes
   the next frame, and what ends it."
  [host frame act]
  ;; A frame is drawn whole before anything else happens: the next key goes to
  ;; the text field it opened.
  (let [world (sp/world {:slice-ms 0}) sources (update-vals frame #(sp/signal world %)) shown (volatile! frame)
        row (fn [view k] (let [source (sources k)] (sp/with-world world (sp/spin (let [state (iv/get-new (sp/track source))] (view state act))))))
        bar (row book-bar :bar) tools (row tools :tools) finding (row finding :finding) foot (row foot :foot) menu (row menu :menu) panel (row sim/panel :simulation) [canvas & parts] (grid/canvas world sources)
        root (sp/with-world world
               (sp/spin (el/div {:class "sheet-root"}
                          (sp/await bar) (sp/await tools) (sp/await finding)
                          (el/div {:class "sheet-middle"}
                            (el/div {:class "sheet-scroll" :tabindex "0" :role "application" :aria-label "Cells. Arrow keys move, typing edits."} (sp/await canvas))
                            (sp/await panel))
                          (sp/await foot) (sp/await menu))))
        ;; A workbook may open while the page is being updated, in the world of the page.
        mounted (sp/with-world world (render/render! host root (browser/make-dom-discharge js/document) {:world world}))]
    {:show! (fn [frame]
              (let [old @shown] (vreset! shown frame)
                (sp/with-world world (render/batch (doseq [[k v] frame] (when (not= v (old k)) (sp/write! (sources k) v)))))))
     :stop! (fn []
              (sp/with-world world
                (render/unmount! mounted)
                (doseq [x (concat [root bar tools finding foot menu panel canvas] parts (vals sources))] (sp/release! x)))
              (sp/release-world! world))}))
