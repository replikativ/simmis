(ns is.simm.desktop.markdown
  "Render a small vocabulary of Markdown as ordinary Spindel elements.
   Never inject HTML, load author-supplied URLs or evaluate code."
  (:require ["marked" :refer [marked]]
            [org.replikativ.spindel.dom.elements :as el]))

(defn view [source]
  (letfn [(nodes [tokens depth]
            (mapv (fn [token]
                    (let [text (or (.-text token) (.-raw token) "")
                          children #(if (and (< depth 24) (.-tokens token))
                                      (nodes (.-tokens token) (inc depth)) text)]
                      (case (.-type token)
                        "space" nil
                        "heading" (el/element (case (.-depth token) 1 :h1 2 :h2 3 :h3 :h4) {} (children))
                        "paragraph" (el/p {} (children))
                        "blockquote" (el/element :blockquote {} (children))
                        "strong" (el/strong {} (children))
                        "em" (el/element :em {} (children))
                        "del" (el/element :del {} (children))
                        "codespan" (el/code {} text)
                        "code" (el/pre {} (el/code {} text))
                        "hr" (el/element :hr {})
                        "br" (el/element :br {})
                        "list" (if (< depth 24)
                                 (el/element (if (.-ordered token) :ol :ul) {}
                                             (nodes (.-items token) (inc depth))) text)
                        "list_item" (el/element :li {} (children))
                        "text" (children)
                        (.-raw token))))
                  tokens))]
    (try
      (el/div {:class "reading-view"} (nodes (.lexer marked source) 0))
      (catch :default _ (el/pre {} source)))))
