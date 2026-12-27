(ns is.simm.desktop.memory.notebook
  "Private, explicit evaluation of an admitted source revision or scratch text."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.memory.collections :as collections]
            [is.simm.desktop.ui.markdown :as markdown]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.memory.source-editor :as source]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- report-view [{:keys [kind columns rows]}]
  (let [peak (when (= kind :bars) (apply max (map second rows)))
        cell (fn [n value]
               (el/element :td {:key (str n)}
                 (when (and peak (number? value))
                   (el/div {:class "report-track" :aria-hidden "true"}
                     (el/div {:style {:width (str (if (pos? peak) (* 100 (/ value peak)) 0) "%")}})))
                 (if (nil? value) "—" (str value))))]
    (el/div {:class "property-table notebook-report"}
      (el/element :table {}
        (el/element :thead {}
          (el/element :tr {} (into [] (map-indexed (fn [n title] (el/element :th {:key (str n) :scope "col"} title))) columns)))
        (el/element :tbody {}
          (into [] (map-indexed (fn [n row] (el/element :tr {:key (str n)} (into [] (map-indexed cell) row)))) rows))))))

(defn- component [item]
  (case (:kind item)
    :card (collections/value-card item)
    (:bars :table) (report-view item)
    nil))

(defn output [{:keys [report status value stdout stderr command message session-quarantined?
                      value-truncated? stdout-truncated? stderr-truncated?]}]
  (el/div {:class "execution-output" :title command}
    (when (seq stdout) (el/pre {} stdout))
    (when (seq stderr) (el/pre {} stderr))
    (case status
      :rejected (el/span {} "Rejected")
      :complete (el/div {}
                  (when report
                    (if (= :stack (:kind report))
                      (el/div {:class "notebook-stack"} (mapv component (:items report)))
                      (component report)))
                  (when-not (and report (= ":reported" value))
                    (el/pre {} (str "⇒ " value))))
      :failed (el/p {:role "alert"} (str message (when session-quarantined? " · Session reset")))
      :running (el/p {:role "status"} "Evaluating…")
      :interrupted (el/p {} "Interrupted · outcome unknown. Review before starting again.")
      nil)
    (when (or value-truncated? stdout-truncated? stderr-truncated?) (el/element :small {} "Output truncated"))))

(def ^:private code-limit
  "What one private evaluation accepts, as the server checks it."
  32768)

(defn- body [code] (str/replace code #"\r?\n$" ""))

(defn- cell [{:keys [pane workspace directory waiting editor files cell-runs actions]} dispatch!
             {:keys [path revision text]} {:keys [id offset code end] :as unit}
             & [edit-cell! active]]
  (let [rows (:executions workspace)
        draft (:draft editor)
        editing? (= id (:cell active))
        region (:region draft)
        current (if editing?
                  (subs (:text draft) (:start region)
                        (- (count (:text draft)) (- (count text) (:end region))))
                  (or (:draft-code unit) (body code)))
        saved (if draft
                (when (and (= (:basis draft) (:revision files))
                           (= (:text draft) (get-in files [:document :text])))
                  (some #(when (= offset (:offset %)) %) (get-in files [:document :units])))
                unit)
        basis (if draft (:basis draft) revision)
        private? (fn [input] (not (and saved (= input (body (:code saved))))))
        key [(:id draft) id]
        commands (into {} cell-runs)
        runs (filter #(or (and draft (= key (commands (:command %))))
                          (and (= (:unit %) id) (= revision (:basis %)))
                          (and (:unit %) (= (:unit %) (:id saved)) (= basis (:basis %)))) rows)
        running? (= :running (:status (first runs)))
        displayed (if running? (second runs) (first runs))
        busy? (boolean (or waiting (some #(= :running (:status %)) rows)))
        enabled? (fn [input]
                   (and (not busy?) (not (str/blank? input))
                        (or (nil? draft) (:executable? active))
                        (or (not (private? input))
                            (and (some #{"simmis_repl"} actions) (<= (count input) code-limit)))))
        run! (fn [input]
               (when (enabled? input)
                 (if (private? input)
                   (dispatch! [:run-draft pane {:cell key :code input}])
                   (dispatch! [:act (merge (session/file-request directory pane)
                                           {:op :evaluate :path path :basis basis :unit (:id saved)}) pane]))))]
    (el/div {:key id :class "saved-cell"}
      (when end
        (if editing?
          ((:editor active) run!)
          (source/view {:id [(layout/route pane) id] :path "cell.clj" :value code
                        :label "Saved Clojure cell" :read-only? true
                        :on-activate edit-cell!})))
      (el/button {:disabled (not (enabled? current))
                  :title (when end "Run this cell · Ctrl/⌘ + Enter while editing")
                  :on-click #(run! current)}
        (cond running? "Evaluating…"
              (private? current) "Run cell · private draft"
              :else (str "Run cell · line " (count (str/split (subs text 0 offset) #"\r\n|[\r\n]" -1)))))
      (when (and (private? current) (> (count current) code-limit))
        (el/span {} " This is too long to run without saving it first."))
      (when displayed
        (el/details {:class "cell-receipt"}
          (el/summary {}
            (str (when (or running? (not= current (if (:unit displayed) (body (:code displayed)) (:code displayed))))
                   "Previous result · ")
                 (if-let [r (:basis displayed)] (str "Revision " (subs r 0 7)) "Private REPL")
                 " · Show executed code"))
          (el/pre {} (:code displayed))))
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
                     :original (select-keys document [:text :path :revision :units :sections])})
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
                   (= cell (:id unit)) (assoc :code (subs text start (shift end)) :draft-code (subs text start (shift end)))))
        next-region (when next-region
                      (-> next-region
                          (update :start shift) (update :end shift)
                          (assoc :original (assoc original :text text
                                                  :sections (mapv #(-> % (update :from shift) (update :to shift))
                                                                  (:sections original))
                                                  :units (mapv adjust (:units original))))))
        pos (if next-region caret (shift caret))]
    (assoc draft :inline? inline? :region next-region :selection {:anchor pos :head pos})))

(defn rebase-region
  "Without unsaved changes the active region belongs to the current revision
   again, so its cell can run as saved and later clicks start from there."
  [{:keys [text region] :as draft} {:keys [sections units] :as document}]
  (let [{:keys [start end cell]} region
        within? (fn [from to] (and (<= from start) (<= end to)))
        unit (when cell (some #(when (within? (:offset %) (or (:end %) 0)) %) units))]
    (if (and region (= text (:text document)) (or unit (not cell))
             (some #(within? (:from %) (:to %)) sections))
      (assoc draft :region (cond-> (assoc region :original (select-keys document [:text :path :revision :units :sections]))
                             unit (assoc :cell (:id unit))))
      draft)))

(defn- follow-block! [node]
  (let [scroll! (fn []
                  (when-let [target (.querySelector node "[data-jump]")]
                    (.scrollIntoView target #js {:block "center" :behavior "instant"})))
        observer (js/MutationObserver. scroll!)]
    (.observe observer node #js {:attributes true :subtree true :attributeFilter #js ["data-jump"]})
    (js/requestAnimationFrame scroll!)
    #(.disconnect observer)))

(defn page [state dispatch! wiki body-start {:keys [text units sections] :as document} edit! & [active]]
  ;; Keep exact original boundaries throughout an edit, including after a
  ;; save moves the head. Only the active region contributes new bytes.
  (let [prose (fn [wiki from to]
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
                                                   :original (select-keys document [:text :path :revision :units :sections])})))}
                      (if (= start (:at active)) ((:editor active) nil) (markdown/view part wiki))))))]
    (let [cells (into {} (map (juxt :offset identity)) units)
          {:keys [select-block! jump selection]} state
          target (or (:offset jump) (some #(when (some #{(:id jump)} (:groups %)) (:from %)) sections))
          ;; An item is found inside its list.
          wiki (cond-> wiki (and jump (not target)) (assoc :jump jump))]
      (el/div {:class "notebook-page" :ref follow-block!}
        (mapv
         (fn [{:keys [from to groups kind] :as section}]
           (let [id (peek groups)
                 chosen? (and selection (if (:id selection)
                                          (some #{(:id selection)} groups)
                                          (= from (:from selection))))
                 title (cond id "Block details" (#{:BulletList :OrderedList} kind) "List actions"
                             (= :Heading kind) "Section actions"
                             :else "Block actions")]
             (el/div {:key from :class (str "note-section" (when chosen? " chosen"))
                      :data-jump (when (= from target) (:token jump))}
               (when select-block!
                 (el/button {:class "block-handle" :aria-label title :title title
                             :on-click #(select-block! (assoc section :id id))}
                   (if id "◆" "⠿")))
               (if-let [unit (cells from)]
                 (cell state dispatch! document unit
                       (when edit! #(edit-code! edit! document body-start unit %)) active)
                 (prose wiki from to)))))
         (filterv #(>= (:from %) body-start) sections))))))

(defn edit-bar
  "What can be done with the text of an open file. `actions` come before Save."
  [{:keys [draft document waiting discard! store! keep!]} actions & [run]]
  (let [dirty? (session/changed? draft)
        moved? (session/moved? draft document)]
    (el/div {:class "edit-state"}
      (el/div {:class "code-bar"}
        (el/element :small {:role "status"}
          (cond (nil? draft) "" moved? "Changed elsewhere" dirty? "Not saved" :else "Saved"))
        actions
        (when (and dirty? (not moved?))
          (el/button {:disabled (boolean waiting) :on-click discard!} "Discard changes"))
        (when draft
          (el/button {:disabled (boolean (or waiting moved? (not dirty?))) :title "Ctrl/⌘ + S" :on-click store!} "Save"))
        run)
      (when moved?
        (el/div {:class "file-toolbar" :role "alert"}
          (el/span {} "This file was changed elsewhere while you were editing. Your text is still here.")
          (el/button {:on-click discard!} "Load the new version")
          (el/button {:on-click keep!} "Keep mine"))))))

(defn code-file
  "A source file as one editor. Ctrl+Enter runs what it shows, or the selected
   part, saved or not. Ctrl+S saves it. `shown` takes the place of the text:
   what comes out of it, for files that show something."
  [{:keys [pane workspace directory waiting editor files cell-runs actions]} dispatch! draft executable? save! & [shown]]
  (let [{:keys [id path text saved basis selection]} draft
        document (:document files)
        dirty? (session/changed? draft)
        moved? (session/moved? draft document)
        unit (when-not dirty? (first (:units document)))
        rows (:executions workspace)
        commands (into {} cell-runs)
        mine (filter #(or (= id (commands (:command %)))
                          (and (:unit %) (= (:unit %) (:id unit)))) rows)
        running? (= :running (:status (first mine)))
        busy? (boolean (or waiting (some #(= :running (:status %)) rows)))
        edit! #(dispatch! [:editor pane (assoc editor :draft %)])
        discard! #(dispatch! [:editor pane (-> editor (dissoc :draft) (update :discarded inc))])
        run! (fn [source]
               (when-not (or busy? (str/blank? source))
                 (if (and unit (= source text))
                   (dispatch! [:act (merge (session/file-request directory pane)
                                           {:op :evaluate :path path :basis basis :unit (:id unit)}) pane])
                   (when (and (some #{"simmis_repl"} actions) (<= (count source) code-limit))
                     (dispatch! [:run-draft pane {:cell id :code source}])))))
        store! (fn [source]
                 (when-not (or waiting moved? (= source saved))
                   (let [next (assoc draft :text source :was (:text document))]
                     (edit! next)
                     (save! next))))]
    (el/div {:class "code-file"}
      (when (or dirty? (not shown))
        (edit-bar {:draft draft :document document :waiting waiting :discard! discard! :store! #(store! text)
                   :keep! #(edit! (assoc draft :saved (:text document) :basis (:revision files)))}
                  nil
                  (when executable?
                    (el/button {:class "code-run" :disabled (boolean (or busy? (str/blank? text) (> (count text) code-limit)))
                                :title "Ctrl/⌘ + Enter. Runs only the selection when there is one."
                                :on-click #(run! text)}
                      (if running? "Running…" "Run")))))
      (or shown
          (source/view {:id [(layout/route pane) id] :path path :value text :selection selection
                        :label (str "Source of " path)
                        :on-change (fn [v selection] (edit! (assoc draft :text v :selection selection)))
                        :on-save store! :on-evaluate (when executable? run!) :evaluate-part? true}))
      (when-let [{:keys [code] :as latest} (first mine)]
        (el/div {:class "code-result" :aria-label "Result" :role "region"}
          (el/div {:class "code-result-body"}
            (output latest)
            (when (and (not running?) (not= (body code) (body text)))
              (el/details {}
                (el/summary {} (if (str/includes? text (body code)) "Result of the selected part" "The code has changed since this ran"))
                (el/pre {} code)))))))))

(defn- review-note [{:keys [room input draft command adopted]} busy? dispatch! pane]
  (when draft
    (el/div {:class "execution-output"}
      (el/strong {} (str (:path input) " · " (subs (:revision input) 0 8)))
      (el/details {}
        (el/summary {} "Original note")
        (el/pre {} (:original draft)))
      (el/p {} "Proposed note")
      (el/pre {} (:text draft))
      (if adopted
        (el/span {} "Adopted")
        (el/button {:disabled busy?
                    :on-click #(dispatch! [:act {:op :adopt-draft :room room :command command} pane])}
          "Adopt note")))))

(defn controls [{:keys [pane workspace waiting editor directory files]} dispatch!]
  (let [rows (:executions workspace)
        busy? (boolean (or (session/changed? (:draft editor)) waiting (some #(= :running (:status %)) rows)))
        agents (when (:models workspace) (filterv #(and (:id %) (:active %)) (:agents workspace)))
        agent (some #(when (= (:id %) (:repl-agent editor)) %) agents)
        {:keys [path revision form] :as note} (:document files)
        eligible? (and agent path (= revision (:head files)) (nil? form)
                       (not (:revision editor)) (<= (count (:text note)) 12000)
                       (re-find #"(?i)\.(md|markdown)$" path)
                       (not (re-find #"^(Entities|Collections|Schema)/" path)))
        fork? (and agent (:fork-note? editor))
        disabled? (or busy? (and fork? (not eligible?)))
        scratch (:scratch editor)
        text (or (:text scratch) "")
        run! #(when (and (not disabled?) (not (str/blank? %)))
                (dispatch! [:act (cond-> {:op :repl :room (layout/room pane) :text %}
                                  agent (assoc :agent (:id agent))
                                  fork? (assoc :draft true :citation (session/reference directory pane path revision))) pane]))]
    (el/div {:class "notebook"}
      (el/details {}
        (el/summary {} "Personal REPL")
        (when (seq agents)
          (el/element :select {:aria-label "Interpreter" :disabled busy?
                               :on-change #(dispatch! [:editor pane (assoc editor :repl-agent (.. % -target -value) :fork-note? false)])}
            (el/element :option {:value "" :selected (nil? agent)} "My session")
            (mapv (fn [{:keys [id handle]}]
                    (el/element :option {:key id :value id :selected (= id (:id agent))}
                      (str handle " · live SCI"))) agents)))
        (when (or eligible? fork?)
          (el/element :label {}
            (el/element :input {:type "checkbox" :checked (boolean fork?) :disabled busy?
                                :on-change #(dispatch! [:editor pane (assoc editor :fork-note? (.. % -target -checked))])})
            " Draft this note in a fork"))
        (el/p {} (cond
                   fork? (if eligible?
                           (str (:handle agent) " · Use (simmis.memory/read) and (simmis.memory/save! text). Review before adoption.")
                           "Select a current, saved Markdown note to draft.")
                   agent
                   (str "Changes " (:handle agent) "’s working state. Output stays private. Errors reset this interpreter.")
                   :else "Private to you in this room · session resets on restart. Saved files and scratch input share definitions."))
        (source/view {:id [(layout/route pane) :scratch] :path "scratch.clj" :value text
                      :selection (:selection scratch) :label "Scratch Clojure" :on-evaluate run!
                      :on-change (fn [v selection]
                                   (dispatch! [:editor pane (assoc editor :scratch {:text v :selection selection})]))})
        (el/button {:disabled (or disabled? (str/blank? text)) :on-click #(run! text)}
          (if fork? "Evaluate in fork · Ctrl+Enter" "Evaluate · Ctrl+Enter"))
        (mapv (fn [{:keys [command path basis code handle] :as row}]
                (el/details {:key command}
                  (el/summary {} (when handle (str handle " · ")) (if path (str path " · " (subs basis 0 8)) (subs code 0 (min 60 (count code)))))
                  (el/button {:on-click #(js/prompt "Copy Markdown link"
                                                     (str "[Evaluation](simmis:execution/" (layout/room pane) "/" command ")"))}
                    "Copy link")
                  (el/pre {} code) (output row) (review-note row busy? dispatch! pane))) rows)))))
