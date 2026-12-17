(ns is.simm.desktop.notebook
  "Private, explicit evaluation of an admitted source revision or scratch text."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.markdown :as markdown]
            [is.simm.desktop.session :as session]
            [is.simm.desktop.source-editor :as source]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- report-view [{:keys [kind columns rows]}]
  (let [peak (when (= kind :bars) (apply max (map second rows)))
        cell (fn [value]
               (el/element :td {}
                 (when (and peak (number? value))
                   (el/div {:class "report-track" :aria-hidden "true"}
                     (el/div {:style {:width (str (if (pos? peak) (* 100 (/ value peak)) 0) "%")}})))
                 (if (nil? value) "—" (str value))))]
    (el/div {:class "property-table notebook-report"}
      (el/element :table {}
        (el/element :thead {}
          (el/element :tr {} (mapv #(el/element :th {:scope "col"} %) columns)))
        (el/element :tbody {}
          (mapv (fn [row] (el/element :tr {} (mapv cell row))) rows))))))

(defn output [{:keys [report status value stdout stderr command message session-quarantined?
                      value-truncated? stdout-truncated? stderr-truncated?]}]
  (el/div {:class "execution-output" :title command}
    (when (seq stdout) (el/pre {} stdout))
    (when (seq stderr) (el/pre {} stderr))
    (case status
      :complete (el/div {}
                  (when report (report-view report))
                  (when-not (and report (= ":reported" value))
                    (el/pre {} (str "⇒ " value))))
      :failed (el/p {:role "alert"} (str message (when session-quarantined? " · Session reset")))
      :running (el/p {:role "status"} "Evaluating…")
      :interrupted (el/p {} "Interrupted · outcome unknown. Review before starting again.")
      nil)
    (when (or value-truncated? stdout-truncated? stderr-truncated?) (el/element :small {} "Output truncated"))))

(defn- cell [{:keys [pane workspace directory waiting editor]} dispatch!
             {:keys [path revision text]} {:keys [id offset code end]} & [edit-cell!]]
  (let [rows (:executions workspace)
        runs (filter #(and (= id (:unit %)) (= revision (:basis %))) rows)
        running? (= :running (:status (first runs)))
        displayed (if running? (second runs) (first runs))]
    (el/div {:key id :class "saved-cell"}
      (when end
        (source/view {:id [(layout/route pane) id] :path "cell.clj" :value code
                      :label "Saved Clojure cell" :read-only? true
                      :on-activate (when (and edit-cell! (not running?)) edit-cell!)}))
      (when edit-cell!
        (el/button {:disabled (boolean (or waiting running?)) :on-click #(edit-cell! 0)} "Edit cell"))
      (el/button {:disabled (boolean (or (:draft editor) waiting (some #(= :running (:status %)) rows)))
                  :on-click #(dispatch! [:act (merge (session/file-request directory pane)
                                                    {:op :evaluate :path path :basis revision :unit id}) pane])}
        (if running?
          (if displayed "Evaluating… · previous result below" "Evaluating…")
          (if end (str "Run cell · line " (count (str/split (subs text 0 offset) #"\r\n|[\r\n]" -1)))
              "Run saved file")))
      (when displayed (output displayed)))))

(defn- clicked-offset [e source]
  ;; Rendered text may omit emphasis markers or decode entities. Trust a
  ;; unique literal match only, and stay inside this prose segment.
  (let [selection (js/getSelection)
        node (.-anchorNode selection)
        fragment (when (and node (= 3 (.-nodeType node)) (.contains (.-currentTarget e) node))
                   (.-nodeValue node))
        start (when (seq fragment) (str/index-of source fragment))]
    (if (and start (= start (str/last-index-of source fragment)))
      (+ start (.-anchorOffset selection))
      0)))

(defn- edit-code! [edit! {:keys [text] :as document} body-start {:keys [offset end id]} caret]
  ;; Flexmark can remove container prefixes from the executable text. Only
  ;; splice ordinary fences. For a nested or empty fence edit the whole file.
  (let [raw (subs text offset end)
        [_ opener body] (re-matches #"((?:```+|~~~+)[^\r\n]*\r?\n)([\s\S]*?)(?:\r?\n)[ \t]*(?:```+|~~~+)[ \t]*[\r\n]*" raw)
        start (+ offset (count opener))]
    (if (and body (or (zero? offset) (= "\n" (subs text (dec offset) offset))))
      (edit! true (min caret (count body)) {:cell id :start start :end (+ start (count body)) :body-start body-start
                     :original (select-keys document [:text :path :revision :units])})
      (edit! false start))))

(defn switch-region
  "A new click is relative to the last segmented source. Transfer its ranges
   to the current draft without parsing unfinished Markdown or saving it."
  [{:keys [text region] :as draft} inline? caret next-region]
  (let [{:keys [original start end cell]} region
        delta (- (count text) (count (:text original)))
        shift #(if (>= % end) (+ % delta) %)
        adjust (fn [unit]
                 (cond-> (-> unit (update :offset shift) (update :end shift))
                   (= cell (:id unit)) (assoc :code (subs text start (shift end)))))
        next-region (when next-region
                      (-> next-region
                          (update :start shift) (update :end shift)
                          (assoc :original (assoc original :text text
                                                  :units (mapv adjust (:units original))))))
        pos (if next-region caret (shift caret))]
    (assoc draft :inline? inline? :region next-region :selection {:anchor pos :head pos})))

(defn page [state dispatch! wiki body-start {:keys [text units] :as document} edit! & [active]]
  ;; Keep exact original boundaries throughout an edit, including after
  ;; autosave moves the head. Only the active region contributes new bytes.
  (let [prose (fn [from to]
                (let [raw (subs text from to)
                      start (+ from (count (re-find #"^(?:\r?\n)+" raw)))
                      end (max start (- to (count (re-find #"(?:\r?\n)+$" raw))))
                      part (subs text start end)]
                  (when (< start end)
                    (el/div {:class (when edit! "editable-prose")
                             :on-click (fn [e]
                                         (when (and edit! (not= start (:at active)) (.-isCollapsed (js/getSelection)))
                                           (edit! true (clicked-offset e part)
                                                  {:start start :end end :body-start body-start
                                                   :original (select-keys document [:text :path :revision :units])})))}
                      (if (= start (:at active)) (:editor active) (markdown/view part wiki))))))]
    (el/div {:class "notebook-page"}
      (mapv (fn [start unit]
              (el/div {:key (:id unit)}
                (prose start (:offset unit))
                (if (= (:id unit) (:cell active))
                  (el/div {:class "saved-cell"} (:editor active))
                  (cell state dispatch! document unit
                        (when edit! #(edit-code! edit! document body-start unit %))))))
            (cons body-start (map :end units)) units)
      (prose (or (:end (last units)) body-start) (count text)))))

(defn controls [{:keys [pane workspace waiting editor] :as state} dispatch! document]
  (let [rows (:executions workspace)
        busy? (boolean (or (:draft editor) waiting (some #(= :running (:status %)) rows)))
        scratch (:scratch editor)
        text (or (:text scratch) "")
        run! #(when (and (not busy?) (not (str/blank? text)))
                (dispatch! [:act {:op :repl :room (layout/room pane) :text text} pane]))]
    (el/div {:class "notebook"}
      (when-let [unit (first (:units document))]
        (when-not (:end unit) (cell state dispatch! document unit)))
      (el/details {}
        (el/summary {} "Personal REPL")
        (el/p {} "Private to you in this room · session resets on restart. Saved files and scratch input share definitions.")
        (source/view {:id [(layout/route pane) :scratch] :path "scratch.clj" :value text
                      :selection (:selection scratch) :label "Scratch Clojure" :on-evaluate run!
                      :on-change (fn [v selection]
                                   (dispatch! [:editor pane (assoc editor :scratch {:text v :selection selection})]))})
        (el/button {:disabled (or busy? (str/blank? text)) :on-click run!} "Evaluate · Ctrl+Enter")
        (mapv (fn [{:keys [command path basis code] :as row}]
                (el/details {:key command}
                  (el/summary {} (if path (str path " · " (subs basis 0 8)) (subs code 0 (min 60 (count code)))))
                  (el/pre {} code) (output row))) rows)))))
