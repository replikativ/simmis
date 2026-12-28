(ns is.simm.documents.blocks
  "Reversible semantic grouping over an exact Markdown syntax view.

   Inert and source-preserving. A paragraph and a list item carry their identity
   as ` ^uuid` after their own text, anything else between two comments. Unmarked
   syntax is provisional, not an assertion of stable identity. The table in
   doc/spec.md says how text and blocks correspond."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]))

(def profile {:id :simmis/markdown-blocks :version 2})
(def ^:private max-group-depth 100)

(defn- canonical-uuid [s]
  (when (string? s)
    (try (let [id (java.util.UUID/fromString s)] (when (= s (str id)) id))
         (catch IllegalArgumentException _ nil))))

(defn- marker [source node]
  (when (#{:HtmlCommentBlock :HtmlInlineComment} (:kind node))
    (let [text (str/trim (subs source (:from node) (:to node)))]
      (cond
        (= text "<!-- /simmis:block -->") {:kind :close}
        (str/starts-with? text "<!-- simmis:block")
        (if-let [[_ s] (re-matches #"<!-- simmis:block ([^ ]+) -->" text)]
          (if-let [id (canonical-uuid s)] {:kind :open :id id} {:kind :invalid})
          {:kind :invalid})
        (str/starts-with? text "<!-- /simmis:block") {:kind :invalid}))))

(defn paragraph-anchor [source {:keys [kind from to]}]
  (when (= :Paragraph kind)
    (when-let [[suffix anchor] (re-find #"[ \t]+\^([A-Za-z0-9-]+)[ \t]*(?:\r?\n)?\z" (subs source from to))]
      (let [end (- to (count suffix))]
        (when (> end from) {:anchor anchor :end end :id (canonical-uuid anchor)})))))

(defn- portable [source {:keys [from to] :as node}]
  (let [{:keys [id end]} (paragraph-anchor source node)]
    (when id
      {:id id :identity-status :explicit :portable? true :from from :to to
       :syntax [(assoc node :to end)] :children []})))

(def lists #{:BulletList :OrderedList})
(def ^:private list-items #{:BulletListItem :OrderedListItem :TaskListItem})

(defn own-text
  "The paragraph with which a list item begins, if it does."
  [{:keys [kind children]}]
  (when (list-items kind) (some-> (first children) (#(when (= :Paragraph (:kind %)) %)))))

(defn anchor
  "What a paragraph or a list item is called in links, see `paragraph-anchor`."
  [source node]
  (paragraph-anchor source (or (own-text node) node)))

(defn item-block
  "A list item as a block, if it has an identity."
  [source {:keys [from to] :as node}]
  (when-let [id (and (own-text node) (:id (anchor source node)))]
    {:id id :identity-status :explicit :item? true :from from :to to
     :syntax [node] :children []}))

(defn items
  "All items of a list, each before the ones below it."
  [node]
  (when (lists (:kind node))
    (mapcat #(cons % (mapcat items (:children %))) (:children node))))

(defn- plain-block [document-id revision node]
  {:id (hasch/uuid [:provisional-block document-id revision (:from node) (:to node)])
   :identity-status :provisional :from (:from node) :to (:to node)
   :syntax [node] :children []})

(defn- append-block [stack block]
  (update-in stack [(dec (count stack)) :children]
             (fn [children] (conj children (assoc block :ordinal (count children))))))

(defn- ours?
  "Whether frontmatter that could not be read says something to Simmis. Any other
   is that of an ordinary Markdown file from elsewhere, and only text."
  [{:keys [source frontmatter]}]
  (boolean (re-find #"(?m)^[ \t\"'{]*simmis(-id)?[\"']?[ \t]*:" (or (:raw frontmatter) source))))

(defn project
  "Derive groups without writing or executing source. Comments must occupy
   top-level Markdown comment nodes; markers inside code/HTML examples are
   inert. Invalid/duplicate/unclosed groups produce diagnostics, not repairs."
  [document-id {:keys [source revision nodes] :as document}]
  (when-not (uuid? document-id)
    (throw (ex-info "Block projection requires document identity" {:type ::invalid})))
  (let [nested-comments (->> nodes (mapcat :children)
                             (mapcat #(tree-seq (comp seq :children) :children %))
                             (filter #(marker source %)))
        initial {:stack [{:children []}] :diagnostics
                 (into (if (ours? document) (vec (:diagnostics document)) [])
                       (map #(hash-map :kind :nested-block-marker :from (:from %) :to (:to %)))
                       nested-comments)}
        {:keys [stack diagnostics]}
        (reduce
         (fn [{:keys [stack] :as state} node]
           (let [{:keys [kind id]} (marker source node)]
             (case kind
               :open (do
                       (when (> (count stack) max-group-depth)
                         (throw (ex-info "Semantic block nesting limit exceeded" {:type ::invalid})))
                       (update state :stack conj {:id id :identity-status :explicit
                                                 :from (:from node)
                                                 :syntax [] :children []}))
               :close (if (= 1 (count stack))
                        (update state :diagnostics conj {:kind :unmatched-block-close
                                                        :from (:from node) :to (:to node)})
                        (let [frame (peek stack)
                              block (assoc frame :to (:to node))]
                          (assoc state :stack (append-block (pop stack) block))))
               :invalid (update state :diagnostics conj {:kind :invalid-block-marker
                                                        :from (:from node) :to (:to node)})
               ;; Inside a group, multiple Markdown nodes belong to that ONE
               ;; semantic block. They do not each create a semantic child.
               (if-let [block (portable source node)]
                 (update state :stack append-block block)
                 (if (> (count stack) 1)
                   (update-in state [:stack (dec (count stack)) :syntax] conj node)
                   (update state :stack append-block (plain-block document-id revision node)))))))
         initial nodes)
        blocks (:children (first stack))
        all-blocks (->> (mapcat #(tree-seq (comp seq :children) :children %) blocks)
                        (mapcat #(cons % (keep (partial item-block source) (mapcat items (:syntax %))))))
        duplicates (->> all-blocks (map :id) frequencies
                        (keep (fn [[id n]] (when (> n 1) id))) set)
        diagnostics (into diagnostics
                          (concat (for [frame (rest stack)]
                                    {:kind :unclosed-block :from (:from frame)})
                                  (for [block all-blocks :when (contains? duplicates (:id block))]
                                    {:kind :duplicate-block-id :from (:from block) :to (:to block)})))]
    {:profile profile :revision revision :blocks blocks
     :groups (filterv #(= :explicit (:identity-status %)) all-blocks)
     :status (if (seq diagnostics) :invalid :ready) :diagnostics diagnostics}))
