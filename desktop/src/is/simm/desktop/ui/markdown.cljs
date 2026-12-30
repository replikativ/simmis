(ns is.simm.desktop.ui.markdown
  "Render a small vocabulary of Markdown as ordinary Spindel elements.
   Never inject HTML, load author-supplied URLs or evaluate code."
  (:require [is.simm.desktop.ui.syntax :as syntax]
            ["marked" :refer [marked Marked]]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(def wiki-pattern #"\[\[([^\[\]|\r\n]+)(?:\|([^\[\]\r\n]+))?\]\]")
(def ^:private wiki-start (js/RegExp. (str "^!?" (.-source wiki-pattern))))

(def ^:private wiki-markdown
  ;; Let Marked select inline prose. Backticks, fences and escaped examples
  ;; must not acquire navigation controls.
  (Marked. #js {:extensions
                #js [#js {:name "wikilink" :level "inline"
                          :start (fn [s] (.search s #"!?\[\["))
                          :tokenizer
                          (fn [s]
                            (when-let [[raw target label]
                                       (re-find wiki-start s)]
                              #js {:type "wikilink" :raw raw :embed (str/starts-with? raw "!") :target (str/trim target)
                                   :text (str/trim (or label target))}))}]}))

(defn wiki-path [paths target]
  ;; UUID fragments follow identity, never the former occupant's path.
  (when-not (re-find #"#\^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$" target)
    (let [page (first (str/split target #"#" 2))]
      (when paths (some paths [page (str page ".md")])))))

(defn destination
  "`locate`, when there is one, finds the file of a wiki link outside a Memory."
  [{:keys [paths rooms destinations locate]} target & [url?]]
  (if-let [[_ kind room id] (re-matches #"simmis:(message|thread|execution)/([a-z0-9-]+)/([0-9a-f-]{36})" target)]
    (when (contains? rooms room)
      {:room room :resource {(case kind "message" :anchor "execution" :execution :thread) id}})
    (let [k (str (if url? "url:" "wiki:") target)]
      (if (contains? destinations k)
        (get destinations k)
        (when-not url? (if locate (locate target) (wiki-path paths target)))))))

(defn preview-address [dest]
  (if-let [room (when-not (or (:path dest) (:review dest)) (:room dest))]
    (when-let [message (or (get-in dest [:resource :anchor]) (get-in dest [:resource :thread]))]
      {:room room :message message})
    (when (and dest (not (:review dest))) (if (string? dest) {:path dest} dest))))

(defn- picture [{:keys [picture] :as wiki} target url? label k]
  (when-let [dest (and picture (destination wiki target url?))]
    (picture dest label k)))

(defn- wiki-link [{:keys [open!] :as wiki} token]
  (let [target (.-target token)]
    (if-let [path (destination wiki target)]
      (el/button {:class "wiki-link" :type "button" :data-peek (some-> path preview-address pr-str)
                  :on-click (fn [e] (.stopPropagation e) (open! path))}
        (.-text token))
      (el/span {:class "unresolved-link" :title (str "Unresolved · " target)} (.-text token)))))

(defn- without-identity
  "The text without what names its paragraph or list item for links."
  [text]
  (str/replace text #"[ \t]+\^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}[ \t]*$" ""))

(defn- web-host [href]
  (when (re-find #"(?i)^https?://" href)
    (try (not-empty (.-host (js/URL. href))) (catch :default _ nil))))

(defn- web-link
  "Opens another site, only when somebody chooses it. Where it leads is said unless its text does."
  [href host text label]
  (el/span {}
    (el/a {:class "web-link" :href href :title href :target "_blank" :rel "noopener noreferrer"
           :on-click (fn [e] (.stopPropagation e))}
      label)
    (when-not (#{href (str/replace href #"^http://" "")} text) (el/span {:class "web-host"} (str " (" host ")")))))

(defn view [source & [wiki]]
  (letfn [(nodes [tokens depth]
            (vec (map-indexed (fn [i token]
                    (let [text (or (.-text token) (.-raw token) "")
                          children #(if (and (< depth 24) (.-tokens token))
                                      (nodes (.-tokens token) (inc depth)) text)]
                      (case (.-type token)
                        "wikilink" (or (when (.-embed token) (picture wiki (.-target token) false (when (not= text (.-target token)) text) i))
                                       (wiki-link wiki token))
                        "link" (if-let [dest (and wiki (destination wiki (.-href token) true))]
                                 (el/button {:class "wiki-link" :type "button" :data-peek (some-> dest preview-address pr-str)
                                             :on-click (fn [e] (.stopPropagation e) ((:open! wiki) dest))}
                                   (children))
                                 (if-let [host (web-host (.-href token))]
                                   (web-link (.-href token) host text (children))
                                   (.-raw token)))
                        ;; Only pictures of the same Memory, never from an address on the web.
                        "image" (or (picture wiki (.-href token) true text i) (.-raw token))
                        "space" nil
                        "heading" (el/element (case (.-depth token) 1 :h1 2 :h2 3 :h3 :h4) {} (children))
                        "paragraph" (el/p {} (children))
                        "blockquote" (el/element :blockquote {} (children))
                        "strong" (el/strong {} (children))
                        "em" (el/element :em {} (children))
                        "del" (el/element :del {} (children))
                        "codespan" (el/code {} text)
                        "code" (syntax/block (.-lang token) text)
                        "table"
                        (when (< depth 24)
                          (let [row (fn [tag cells]
                                      (el/element :tr {}
                                        (mapv (fn [cell] (el/element tag {} (nodes (.-tokens cell) (inc depth)))) cells)))]
                            (el/div {:class "property-table"}
                              (el/element :table {}
                                (el/element :thead {} (row :th (.-header token)))
                                (el/element :tbody {} (mapv #(row :td %) (.-rows token)))))))
                        "hr" (el/element :hr {})
                        "br" (el/element :br {})
                        "list" (if (< depth 24)
                                 (el/element (if (.-ordered token) :ol :ul) {}
                                             (nodes (.-items token) (inc depth))) text)
                        "list_item" (el/element :li {:data-jump (when-let [{:keys [id] at :token} (:jump wiki)]
                                                                (when (some-> (first (.-tokens token)) .-raw str/trimr
                                                                              (str/ends-with? (str " ^" id)))
                                                                  at))}
                                      (when (.-task token)
                                        (el/input {:type "checkbox" :disabled true :checked (boolean (.-checked token))}))
                                      (children))
                        "text" (if (.-tokens token) (el/span {} (children)) (without-identity text))
                        (.-raw token))))
                  tokens)))]
    (try
      (el/div {:class "reading-view"} (nodes (if wiki (.lexer wiki-markdown source) (.lexer marked source)) 0))
      (catch :default _ (el/pre {} source)))))
