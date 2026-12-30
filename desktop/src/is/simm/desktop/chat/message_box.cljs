(ns is.simm.desktop.chat.message-box
  "The box for a message. What is written and sent is Markdown. Bold text looks bold while one
   types, and the marks around it show on the line of the cursor only.

   The element behaves like a textarea: it has a `value`, a `focus`, and an `input` event. Enter is
   a `submit` event of its own, because Android tells of that key twice."
  (:require ["@codemirror/state" :refer [EditorState Compartment Prec]]
            ["@codemirror/view" :refer [EditorView keymap placeholder]]
            ["@codemirror/commands" :refer [defaultKeymap history historyKeymap]]
            ["@codemirror/language" :refer [syntaxTree]]
            ["@codemirror/lang-markdown" :refer [markdown insertNewlineContinueMarkup deleteMarkupBackward]]
            ["@lezer/markdown" :refer [GFM]]
            [clojure.string :as str]
            [is.simm.desktop.memory.source-editor :as source-editor]
            [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

;; Formatting

(defn- replace! [^js view from to text anchor head]
  (.dispatch view #js {:changes #js {:from from :to to :insert text} :selection #js {:anchor anchor :head head}
                       :scrollIntoView true :userEvent "input"})
  true)

(defn- wrap!
  "Put `mark` around the selection, or take it away."
  [^js view mark]
  (let [^js doc (.. view -state -doc) ^js main (.. view -state -selection -main) n (count mark)
        text (.sliceString doc (.-from main) (.-to main))
        ;; Marks around a space do nothing.
        from (+ (.-from main) (- (count text) (count (str/triml text)))) inner (str/trim text)
        from (if (= "" inner) (.-from main) from) to (+ from (count inner))]
    (cond
      (and (<= n from) (= mark (.sliceString doc (- from n) from) (.sliceString doc to (+ to n))))
      (replace! view (- from n) (+ to n) inner (- from n) (- to n))
      (and (<= (* 2 n) (count inner)) (str/starts-with? inner mark) (str/ends-with? inner mark))
      (replace! view from to (subs inner n (- (count inner) n)) from (- to n n))
      :else (replace! view from to (str mark inner mark) (+ from n) (+ to n)))))

(defn- selected-lines [^js view]
  (let [^js doc (.. view -state -doc) ^js main (.. view -state -selection -main)]
    (mapv #(.line doc %) (range (.-number (.lineAt doc (.-from main))) (inc (.-number (.lineAt doc (.-to main))))))))

(defn- code! [^js view]
  (let [lines (selected-lines view)]
    (if (next lines)
      (let [from (.-from (first lines)) to (.-to (peek lines)) text (.sliceString (.. view -state -doc) from to)]
        (replace! view from to (str "```\n" text "\n```") (+ from 4) (+ from 4 (count text))))
      (wrap! view "`"))))

(defn- list! [^js view]
  (let [lines (selected-lines view) from (.-from (first lines)) to (.-to (peek lines))
        on? (every? #(re-find #"^\s*[-*+] " (.-text %)) lines)
        text (str/join "\n" (map #(if on? (str/replace (.-text %) #"^(\s*)[-*+] " "$1") (str "- " (.-text %))) lines))]
    (replace! view from to text (+ from (count text)) (+ from (count text)))))

(def ^:private web #"https?://\S+")

(defn- link! [^js view & [address]]
  (let [^js main (.. view -state -selection -main) from (.-from main) to (.-to main)
        text (.sliceString (.. view -state -doc) from to)
        address (or address (when (re-matches web text) text))
        label (if (= text address) "" text)
        whole (str "[" label "](" address ")")
        ;; The cursor goes to what is still missing.
        at (+ from (cond (= "" label) 1 address (count whole) :else (+ 3 (count label))))]
    (replace! view from to whole at at)))

(def ^:private formats {"bold" #(wrap! % "**") "italic" #(wrap! % "_") "code" code! "list" list! "link" #(link! %)})

;; Formatted text from elsewhere

(defn- markdown-of
  "The Markdown of a page fragment. Only what a message can show is kept."
  [^js node]
  ;; Code stands as it is, and joins the rest only at the end.
  (let [code (volatile! [])]
   (letfn [(inside [^js node] (str/join (map text (array-seq (.-childNodes node)))))
          (marked [mark ^js node]
            ;; Marks next to a space do nothing.
            (let [all (inside node) inner (str/trim all)]
              (if (= "" inner) all (str/replace all inner (fn [_] (str mark inner mark))))))
          (block [text] (str "\n\n" (str/trim text) "\n\n"))
          (items [^js node ordered?]
            (str/join "\n" (map-indexed (fn [i item]
                                          (str (if ordered? (str (inc i) ". ") "- ")
                                               (-> (inside item) str/trim (str/replace #"\n{2,}" "\n") (str/replace "\n" "\n  "))))
                                        (filter #(= "LI" (.-tagName %)) (array-seq (.-children node))))))
          (text [^js node]
            (if (= 3 (.-nodeType node)) (str/replace (.-data node) #"\s+" " ")
              (case (.-tagName node)
                ("STYLE" "SCRIPT" "META" "TITLE" "HEAD" nil) ""
                "BR" "\n"
                ;; Google Docs puts everything into a <b> that is not bold.
                ("B" "STRONG") (if (= "normal" (.. node -style -fontWeight)) (inside node) (marked "**" node))
                ("I" "EM") (marked "_" node)
                ("S" "DEL" "STRIKE") (marked "~~" node)
                "CODE" (marked "`" node)
                "PRE" (do (vswap! code conj (str/replace (.-textContent node) #"\n+$" ""))
                          (str "\n\n```\n\u0000" (dec (count @code)) "\u0000\n```\n\n"))
                "A" (let [href (or (.getAttribute node "href") "") label (str/trim (inside node))]
                      (if (and (re-matches web href) (not= label href) (not= "" label)) (str "[" label "](" href ")") (if (= "" label) "" (inside node))))
                "UL" (str "\n\n" (items node false) "\n\n")
                "OL" (str "\n\n" (items node true) "\n\n")
                "BLOCKQUOTE" (block (str/replace (str "> " (str/trim (inside node))) "\n" "\n> "))
                ("H1" "H2" "H3" "H4" "H5" "H6") (block (str "**" (str/trim (inside node)) "**"))
                ("P" "DIV" "TR" "TABLE" "SECTION" "ARTICLE") (block (inside node))
                ("TD" "TH") (str (inside node) " ")
                (inside node))))]
     (-> (inside node) (str/replace #"[ \t]+\n" "\n") (str/replace #"\n{3,}" "\n\n") str/trim
         (str/replace #"\u0000(\d+)\u0000" (fn [[_ n]] (nth @code (js/parseInt n))))))))

(defn- formatted
  "Markdown for text on the clipboard that has any formatting, else nil."
  [html]
  (when (seq html)
    (let [^js body (.-body (.parseFromString (js/DOMParser.) html "text/html"))]
      (when (.querySelector body "a[href],b,strong,i,em,s,del,code,pre,ul,ol,blockquote,h1,h2,h3,h4")
        (not-empty (markdown-of body))))))

(defn- paste! [^js event ^js view]
  (let [^js data (.-clipboardData event) text (str/trim (.getData data "text/plain"))
        ^js main (.. view -state -selection -main)]
    (cond
      ;; The room keeps files. That is done where the box is used.
      (transfer/pasted event) true
      (and (not (.-empty main)) (re-matches web text)) (link! view text)
      :else (if-let [written (formatted (.getData data "text/html"))]
              (do (.dispatch view (.replaceSelection (.-state view) written) #js {:scrollIntoView true :userEvent "input.paste"}) true)
              false))))

;; The element

(defn- tell! [^js box kind] (.dispatchEvent box (js/Event. kind #js {:bubbles false})) true)

(defn- extensions [^js box ^js hint]
  #js [(history)
       (.highest Prec (.of keymap #js [#js {:key "Enter" :run #(tell! box "submit") :shift insertNewlineContinueMarkup}
                                       #js {:key "Backspace" :run deleteMarkupBackward}
                                       #js {:key "Mod-b" :run (formats "bold")}
                                       #js {:key "Mod-i" :run (formats "italic")}
                                       #js {:key "Mod-e" :run (formats "code")}
                                       #js {:key "Mod-k" :run (formats "link")}]))
       (.of keymap (.concat #js [] historyKeymap defaultKeymap))
       (.highest Prec (.domEventHandlers EditorView
                        #js {:paste paste!
                             ;; Holding Enter down after completing a name must not send the message.
                             :keydown (fn [^js event _] (and (= "Enter" (.-key event)) (.-repeat event) (not (.-shiftKey event))))
                             ;; CodeMirror would write the text of a dropped file into the message.
                             :drop (fn [^js event _]
                                     (boolean (some #(or (= "Files" %) (= transfer/reference-type %)) (array-seq (.. event -dataTransfer -types)))))}))
       (markdown #js {:extensions GFM :addKeymap false})
       (.-lineWrapping EditorView)
       (.of (.-decorations EditorView) source-editor/formatting)
       (.of (.-contentAttributes EditorView) #js {:aria-label (or (.getAttribute box "data-label") "Message") :spellcheck "true" :autocapitalize "sentences" :autocorrect "on"})
       (.of hint (placeholder (or (.getAttribute box "data-placeholder") "")))
       (.of (.-updateListener EditorView)
            (fn [^js update] (when (and (.-docChanged update) (not (.-simmisSetting box))) (tell! box "input"))))])

(defn- mount! [^js box]
  (when-not (.-simmisView box)
    (let [hint (Compartment.)]
      (set! (.-simmisHint box) hint)
      (set! (.-simmisView box)
            (EditorView. #js {:parent box :state (.create EditorState #js {:doc (or (.-simmisText box) "") :extensions (extensions box hint)})})))))

(defn- unmount! [^js box]
  (when-let [^js view (.-simmisView box)]
    (set! (.-simmisText box) (.. view -state -doc toString))
    (.destroy view)
    (set! (.-simmisView box) nil)))

(defn- value [^js box]
  (if-let [^js view (.-simmisView box)] (.. view -state -doc toString) (or (.-simmisText box) "")))

(defn- set-value! [^js box text]
  (if-let [^js view (.-simmisView box)]
    (do (set! (.-simmisSetting box) true)
        (try (.dispatch view #js {:changes #js {:from 0 :to (.. view -state -doc -length) :insert text} :selection #js {:anchor (count text)}
                                  :scrollIntoView true})
             (finally (set! (.-simmisSetting box) false))))
    (set! (.-simmisText box) text)))

(defn- hint! [^js box text]
  (when-let [^js view (.-simmisView box)]
    (.dispatch view #js {:effects (.reconfigure (.-simmisHint box) (placeholder (or text "")))})))

(when-not (.get js/customElements "simmis-message-box")
  (.define js/customElements "simmis-message-box"
    (js* "(class extends HTMLElement {
      connectedCallback() { (~{})(this); }
      disconnectedCallback() { (~{})(this); }
      attributeChangedCallback(name, before, now) { if (before !== now) (~{})(this, now); }
      static get observedAttributes() { return ['data-placeholder']; }
      get value() { return (~{})(this); }
      set value(text) { (~{})(this, text); }
      focus() { this.simmisView && this.simmisView.focus(); }
    })" (fn [box] (mount! box)) (fn [box] (unmount! box)) (fn [box text] (hint! box text))
        (fn [box] (value box)) (fn [box text] (set-value! box text)))))

(defn view
  "`:on-…` get the element. `:on-commit` gives it the text of the draft."
  [{:keys [id label hint on-commit on-change on-enter on-paste on-keydown]}]
  ;; It has no children here. Those that it gets are its own.
  (el/element :simmis-message-box
    {:key id :class "message-box" :data-label label :data-placeholder hint
     :on-commit on-commit :on-paste on-paste :on-keydown on-keydown
     ;; The editor within has input events of its own.
     :on-input (fn [^js event] (when (identical? (.-target event) (.-currentTarget event)) (on-change (.-value (.-target event)))))
     :on-submit (fn [^js event] (on-enter) nil)}))

(defn focus! "Go to the box of the composer that `node` is in." [^js node]
  (some-> node (.closest ".conversation") (.querySelector "simmis-message-box") (.focus)))

(defn- tool [kind title]
  (el/button {:key kind :type "button" :class "shell-tool" :title title :aria-label title
              ;; The selection stays in the text.
              :on-mousedown (fn [event] (.preventDefault event) nil)
              :on-click (fn [^js event]
                          (let [^js box (.querySelector (.closest (.-currentTarget event) ".message-composer") "simmis-message-box")
                                ^js view (.-simmisView box)]
                            ((formats kind) view)
                            (.focus view))
                          nil)}
    (icons/icon (keyword kind))))

(defn tools []
  (el/div {:class "message-tools" :role "group" :aria-label "Formatting"}
    (tool "bold" "Bold (Ctrl+B)") (tool "italic" "Italic (Ctrl+I)") (tool "code" "Code (Ctrl+E)")
    (tool "list" "List") (tool "link" "Link (Ctrl+K)")))
