(ns is.simm.desktop.ui.syntax
  "Shared CodeMirror grammars for editing and read-only Spindel code blocks."
  (:require ["@codemirror/language" :refer [StreamLanguage]]
            ["@codemirror/lang-json" :refer [json]]
            ["@codemirror/legacy-modes/mode/clojure" :refer [clojure]]
            ["@codemirror/legacy-modes/mode/python" :refer [python]]
            ["@codemirror/lang-javascript" :refer [javascript]]
            ["@lezer/highlight" :refer [classHighlighter highlightTree]]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private languages
  {"clojure" (delay (.define StreamLanguage clojure))
   "javascript" (delay (.-language (javascript #js {:typescript true})))
   "python" (delay (.define StreamLanguage python))
   "json" (delay (.-language (json)))})

(defn- canonical [info]
  (case (some->> info str/trim str/lower-case (re-find #"^\S+"))
    ("clj" "clojure" "cljs" "cljc" "edn" "bb" "sci") "clojure"
    ("javascript" "js" "ts" "typescript") "javascript"
    ("python" "py") "python"
    "json" "json"
    nil))

(defn grammar [info]
  (some-> (get languages (canonical info)) deref))

(defn- tokens [^js language text]
  ;; Keep plain runs together. Offsets from Lezer and JS substring are
  ;; both UTF-16. Do not retain a second copy of private message history.
  (let [parts (volatile! [])
        end (volatile! 0)
        add! (fn [to style]
               (when (< @end to)
                 (vswap! parts conj [style (subs text @end to)])
                 (vreset! end to)))]
    (highlightTree (.parse (.-parser language) text) classHighlighter
      (fn [from to style]
        (when-not (= style "tok-punctuation")
          (add! from nil)
          (add! to style))))
    (add! (count text) nil)
    @parts))

(defn block [info source]
  (let [text (or source "")
        ;; Large pastes stay selectable without filling the transcript
        ;; with thousands of DOM nodes. Language labels are never HTML.
        parts (when (<= (count text) 8192)
                (when-let [language (grammar info)]
                  (try (tokens language text) (catch :default _ nil))))]
    (el/pre {:class "syntax-block"}
      (if (and (seq parts) (<= (count parts) 512))
        (el/code {:data-language (canonical info)}
          (mapv (fn [i [style value]] (el/span {:key i :class style} value)) (range) parts))
        (el/code {} text)))))
