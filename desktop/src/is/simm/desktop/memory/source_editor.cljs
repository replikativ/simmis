(ns is.simm.desktop.memory.source-editor
  "A CodeMirror foreign view. Signals retain the source and selection for remounts;
   native editor handles live only on their own DOM element, never in a global
   registry or a forked computation. Disconnect releases the native editor."
  (:require ["@codemirror/state" :refer [EditorState Compartment]]
            ["@codemirror/view" :refer [EditorView keymap lineNumbers drawSelection Decoration]]
            ["@codemirror/commands" :refer [defaultKeymap history historyKeymap indentMore indentLess]]
            ["@codemirror/language" :refer [syntaxTree syntaxHighlighting]]
            ["@lezer/highlight" :refer [classHighlighter]]
            ["@codemirror/lang-markdown" :refer [markdown]]
            [is.simm.desktop.ui.syntax :as syntax]
            ["@codemirror/autocomplete" :refer [autocompletion]]
            ["@lezer/markdown" :refer [GFM]]
            [org.replikativ.spindel.dom.foreign]
            [is.simm.desktop.ui.markdown :as md]
            [clojure.string :as str])
  (:require-macros [org.replikativ.spindel.dom.foreign :refer [foreign-node]]))

(defn language [path]
  (let [path (str/lower-case (or path ""))]
    (cond
      (re-find #"\.(md|markdown)$" path) "markdown"
      (re-find #"\.(clj|cljs|cljc|edn|bb|sci)$" path) "clojure"
      (str/ends-with? path ".py") "python"
      (re-find #"\.(js|ts)$" path) "javascript"
      (str/ends-with? path ".json") "json"
      :else "text")))

(defn- wiki-marks! [^js state ^js marks]
  (let [doc (.-doc state)
        pattern (js/RegExp. (.-source md/wiki-pattern) "g")
        text (.toString doc)]
    (loop []
      (when-let [^js hit (.exec pattern text)]
        (let [start (.-index hit)
              end (.-lastIndex pattern)
              literal? (loop [^js node (.resolveInner (syntaxTree state) (inc start) 1)]
                         (when node
                           (or (#{"InlineCode" "CodeBlock" "FencedCode" "HTMLBlock" "Comment"} (.-name node))
                               (recur (.-parent node)))))]
          (when-not (or literal? (= "\\" (.charAt text (dec start))))
            (.push marks (.range (.mark Decoration
                                     #js {:class "md-wiki"
                                          :attributes #js {"data-wiki" (str/trim (aget hit 1))
                                                           "aria-label" "Click to follow · Alt + click to edit"}})
                                 start end))))
        (recur)))))

(defn- decorated [^js view wiki?]
  ;; Decorate source ranges. The cursor reveals the syntax on its line.
  (let [state (.-state view)
        doc (.-doc state)
        line (.lineAt doc (.. state -selection -main -head))
        away? (fn [from to] (or (< to (.-from line)) (> from (.-to line))))
        ;; The words of a link stay, when it has any. A page of a Memory shows its links by itself.
        link-part (fn [^js node]
                    (let [^js link (some-> node .-node .-parent) ^js marks (when (= "Link" (some-> link .-name)) (.getChildren link "LinkMark"))]
                      (when (and marks (.getChild link "URL") (away? (.-from link) (.-to link))
                                 (< (.-to (aget marks 0)) (.-from (aget marks 1)))) "md-marker")))
        marks #js []]
    (.iterate (syntaxTree state)
              #js {:enter
                   (fn [^js node]
                     (let [kind (.-name node) from (.-from node) to (.-to node)
                           class (case kind
                                   "StrongEmphasis" "md-strong" "Emphasis" "md-em"
                                   "InlineCode" "md-inline" "Strikethrough" "md-strike"
                                   "ATXHeading1" "md-h1" "ATXHeading2" "md-h2"
                                   ("ATXHeading3" "ATXHeading4") "md-h3"
                                   ("HeaderMark" "EmphasisMark" "CodeMark" "StrikethroughMark")
                                   (when (and (not= "FencedCode" (some-> node .-node .-parent .-name))
                                              (away? from to)) "md-marker")
                                   "Link" (when (and (not wiki?) (some-> node .-node (.getChild "URL"))) "md-link")
                                   ("LinkMark" "URL" "LinkTitle") (when-not wiki? (link-part node))
                                   nil)]
                       (when (and class (< from to))
                         (.push marks (.range (.mark Decoration #js {:class class}) from to)))
                       js/undefined))})
    (when wiki? (wiki-marks! state marks))
    (.set Decoration marks true)))

(defn- prose [view] (decorated view true))
(defn formatting "Decorations that show Markdown as it will look, without links to pages." [view] (decorated view false))

(defn- shift-item! [^js view out?]
  ;; Only consume Tab inside a simple bullet item. Preserve its descendants
  ;; and continuation lines in a single undoable transaction.
  (let [state (.-state view)
        selection (.. state -selection -main)
        doc (.-doc state)
        pos (.-head selection)
        ^js item (loop [^js node (.resolveInner (syntaxTree state) pos -1)]
               (when node
                 (case (.-name node)
                   "ListItem" node
                   ("FencedCode" "CodeBlock" "Blockquote") nil
                   (recur (.-parent node)))))]
    (if (and item (.-empty selection) (= "BulletList" (.. item -parent -name))
             (if out?
               (= "ListItem" (some-> item .-parent .-parent .-name))
               (= "ListItem" (some-> (aget item "prevSibling") .-name))))
      (let [line (.lineAt doc (.-from item))
            sibling (if out? (.. item -parent -parent) (aget item "prevSibling"))
            previous (.lineAt doc (.-from sibling))
            width (if out? (- (- (.-from item) (.-from line))
                              (- (.-from sibling) (.-from previous)))
                      (count (re-find #"[-+*] +" (.-text previous))))
            lines (mapv #(.line doc %) (range (.-number line) (inc (.-number (.lineAt doc (.-to item))))))]
        (if (and (<= 2 width 5) (re-find #"^ *[-+*] " (.-text line))
                 (re-find #"^ *[-+*] " (.-text previous))
                 (or (not out?) (every? #(or (str/blank? (.-text %))
                                              (str/starts-with? (.-text %) (.repeat " " width))) lines)))
          (do (.dispatch view #js {:changes (to-array
                                             (for [l lines :when (not (str/blank? (.-text l)))]
                                               #js {:from (.-from l) :to (+ (.-from l) (if out? width 0))
                                                    :insert (if out? "" (.repeat " " width))}))
                                   :scrollIntoView true :userEvent "input.indent"})
              true)
          false))
      false)))

(defn- indent! [^js view out?]
  ;; Keep Tab inside editable Markdown, including a fresh empty line.
  ;; Escape then Tab retains CodeMirror's keyboard exit. Do not split a
  ;; subtree when moving the first or outermost bullet is impossible.
  (let [state (.-state view)
        main (.. state -selection -main)]
    (when-not (.-readOnly state)
      (or (shift-item! view out?)
          (and (.-empty main)
               (boolean (re-find #"^ *[-+*] " (.-text (.lineAt (.-doc state) (.-head main))))))
          ((if out? indentLess indentMore) view)
          true))))

(defn- language-extension [name]
  (case name
    ("markdown" "inline")
    #js [(.of keymap #js [#js {:key "Tab" :run #(indent! % false)}
                          #js {:key "Shift-Tab" :run #(indent! % true)}])
         (markdown #js {:extensions GFM :codeLanguages syntax/grammar})
         (.-lineWrapping EditorView)
         (if (= name "inline") (.of (.-decorations EditorView) prose) (lineNumbers))]
    #js [(lineNumbers) (or (syntax/grammar name) #js [])]))

(defn- complete [^js el ^js context]
  (when (#{"inline" "markdown"} (.getAttribute el "data-language"))
    (when-let [match (.matchBefore context #"\[\[[^\]\n]*")]
    #js {:from (+ 2 (.-from match))
         :options (to-array (for [path (js/JSON.parse (or (.getAttribute el "data-links") "[]"))]
                              #js {:label path :apply (if (= "]]" (.sliceString (.. context -state -doc)
                                                                                (.-pos context) (+ 2 (.-pos context))))
                                                            path (str path "]]"))
                                   :type "text"}))})))

(defn- source [^js el] (or (.getAttribute el "data-source") ""))
(defn- readonly? [^js el] (= "true" (.getAttribute el "data-read-only")))

(defn- selection [^js el length]
  (let [raw (.getAttribute el "data-selection")
        ^js value (when raw (js/JSON.parse raw))
        clamp #(max 0 (min length (if (number? %) % 0)))]
    #js {:anchor (clamp (some-> value .-anchor)) :head (clamp (some-> value .-head))}))

(defn- notify! [^js el ^js update]
  (when (and (identical? (.-view update) (.-simmisEditorView el))
             (not (.-simmisApplying el))
             (or (.-docChanged update) (.-selectionSet update)))
    (let [^js state (.-state update) ^js main (.. state -selection -main)]
      (.dispatchEvent el
                      (js/CustomEvent.
                       "input" #js {:bubbles true :composed true
                                    :detail #js {:source (.toString (.-doc state))
                                                 :selection #js {:anchor (.-anchor main)
                                                                 :head (.-head main)}}})))))

(defn- request!
  "Tell the owner of the editor to save or evaluate the current source."
  [^js el ^js view kind]
  (let [^js state (.-state view)
        ^js main (.. state -selection -main)
        part? (and (= "evaluate" kind) (= "true" (.getAttribute el "data-evaluate-part")) (not (.-empty main)))]
    (.dispatchEvent el (js/CustomEvent. "input"
                                        #js {:bubbles true :composed true
                                             :detail #js {:request kind
                                                          :source (if part?
                                                                    (.sliceString (.-doc state) (.-from main) (.-to main) "\n")
                                                                    (.toString (.-doc state)))}}))
    true))

(defn- editor-state! [^js el]
  (let [text (source el)
          ^js lang (Compartment.)
          ^js permissions (Compartment.)
          state (.create EditorState
                         #js {:doc text :selection (selection el (count text))
                              :extensions
                              #js [;; Keep CR characters in mixed/CRLF documents;
                                   ;; never normalize source merely by opening it.
                                   (.of (.-lineSeparator EditorState) "\n")
                                   (history) (drawSelection)
                                   (autocompletion #js {:override #js [#(complete el %)]})
                                   (.of keymap (.concat
                                                #js [#js {:key "Mod-Enter"
                                                          :run #(and (= "true" (.getAttribute el "data-evaluate"))
                                                                     (request! el % "evaluate"))}
                                                     #js {:key "Mod-s"
                                                          :run #(and (= "true" (.getAttribute el "data-save"))
                                                                     (request! el % "save"))}]
                                                defaultKeymap historyKeymap))
                                   (syntaxHighlighting classHighlighter)
                                   (.of lang (language-extension (.getAttribute el "data-language")))
                                   (.of permissions #js [(.of (.-readOnly EditorState) (readonly? el))
                                                        (.of (.-editable EditorView) (not (readonly? el)))])
                                   (.of (.-contentAttributes EditorView)
                                        #js {:aria-label (or (.getAttribute el "aria-label") "File source")
                                             :spellcheck "false"})
                                   (.of (.-updateListener EditorView) #(notify! el %))]})]
      (set! (.-simmisLanguage el) lang)
      (set! (.-simmisPermissions el) permissions)
      state))

(defn mount! [^js el]
  (when-not (.-simmisEditorView el)
    (set! (.-simmisEditorView el)
          (EditorView. #js {:state (editor-state! el) :parent el}))
    (when (= "true" (.getAttribute el "data-auto-focus"))
      (.focus (.-simmisEditorView el)))
    nil))

(defn disconnect! [^js el]
  (when-let [^js view (.-simmisEditorView el)]
    (.destroy view)
    (set! (.-simmisEditorView el) nil)
    (set! (.-simmisLanguage el) nil)
    (set! (.-simmisPermissions el) nil)))

(defn sync! [^js el attribute old new]
  (when (not= old new)
    (when-let [^js view (.-simmisEditorView el)]
      (set! (.-simmisApplying el) true)
      (try
        (case attribute
          "data-source"
          (let [text (source el)
                current (.toString (.. view -state -doc))]
            ;; A mounted draft is the single writer for its owner. A frame
            ;; can echo an older input after another keystroke. Only previews
            ;; receive external replacements. Reset a draft with a new owner.
            (when (and (not= "true" (.getAttribute el "data-draft"))
                       (not= text current))
              ;; An authoritative replacement (reload, rollback, remote source)
              ;; is NOT a local edit. A fresh state prevents native undo from
              ;; reintroducing text from the previous document revision.
              (.setState view (editor-state! el))))
          "data-owner"
          (let [focused? (.-hasFocus view)]
            ;; Different room/document/execution context: no shared native
            ;; handle or undo history. Draft source/selection come from props.
            (disconnect! el)
            (mount! el)
            (when focused? (.focus (.-simmisEditorView el))))
          ;; Selection props restore a mount. The live editor already owns the
          ;; selection. An earlier frame must never undo more recent movement.
          "data-language"
          (.dispatch view #js {:effects (.reconfigure (.-simmisLanguage el)
                                                     (language-extension new))})
          "data-read-only"
          (.dispatch view #js {:effects (.reconfigure (.-simmisPermissions el)
                                                     #js [(.of (.-readOnly EditorState) (readonly? el))
                                                          (.of (.-editable EditorView) (not (readonly? el)))])})
          nil)
        (finally (set! (.-simmisApplying el) false))))))

(defn- register! []
  (when-not (.get js/customElements "simmis-source-editor")
    ;; The custom element owns its native resource even when moved/unmounted:
    ;; Spindel's unmount callback intentionally receives nil. The class is only
    ;; a device adapter; all application data comes from controlled attributes.
    (.define js/customElements "simmis-source-editor"
             (js* "(class extends HTMLElement {
               connectedCallback() { (~{})(this); }
               disconnectedCallback() { (~{})(this); }
               attributeChangedCallback(name, oldValue, newValue) { (~{})(this, name, oldValue, newValue); }
               static get observedAttributes() { return ['data-owner', 'data-source', 'data-language', 'data-read-only']; }
             })"
                  (fn [el] (mount! el)) (fn [el] (disconnect! el))
                  (fn [el a old new] (sync! el a old new))))))

(register!)

(defn view [{:keys [id path value selection read-only? on-change on-evaluate evaluate-part? on-save on-activate label auto-focus? inline? links wiki]}]
  (foreign-node
   {:tag :simmis-source-editor :key id :class "source-editor"
    :data-owner (pr-str id) :data-draft (str (boolean on-change))
    :aria-label (or label "File source")
    :data-source (or value "") :data-language (if inline? "inline" (language path))
    :data-links (js/JSON.stringify (clj->js (or links [])))
    :data-selection (js/JSON.stringify (clj->js (or selection {:anchor 0 :head 0})))
    :data-read-only (str (boolean read-only?))
    :data-evaluate (str (boolean on-evaluate))
    :data-evaluate-part (str (boolean evaluate-part?))
    :data-save (str (boolean on-save))
    :data-auto-focus (str (boolean auto-focus?))
    :on-click
    (fn [^js event]
      (let [el (.-currentTarget event)
            ^js view (.-simmisEditorView el)]
        (cond
          (and on-activate view (.-isCollapsed (js/getSelection)))
          (on-activate (or (.posAtCoords view #js {:x (.-clientX event) :y (.-clientY event)}) 0))

          (and wiki inline? (not (.-altKey event)) (not (.-shiftKey event))
               (.-isCollapsed (js/getSelection)))
          (when-let [target (some-> (.-target event) (.closest "[data-wiki]") (.getAttribute "data-wiki"))]
            (when-let [dest (md/destination wiki target)]
              (.preventDefault event)
              (.stopPropagation event)
              ((:open! wiki) dest))))))
    :on-input (fn [^js event]
                ;; Ignore the contenteditable's native bubbling input event;
                ;; only our source/selection snapshot is application input.
                (when (and (= (.-target event) (.-currentTarget event))
                           (.-detail event) (not read-only?))
                  (let [^js detail (.-detail event)]
                    (case (.-request detail)
                      "evaluate" (when on-evaluate (on-evaluate (.-source detail)))
                      "save" (when on-save (on-save (.-source detail)))
                      (on-change (.-source detail)
                                 {:anchor (.. detail -selection -anchor)
                                  :head (.. detail -selection -head)})))))}))
