(ns is.simm.desktop.outline
  "Source transformations for the Memory editor. All offsets refer to one
   admitted revision. No HTML recognition or UUID inference in the browser."
  (:require [clojure.string :as str]
            [is.simm.documents.blocks :as blocks]
            [is.simm.documents.markdown :as md]
            [jsonista.core :as json])
  (:import [java.io StringReader]
           [org.yaml.snakeyaml Yaml LoaderOptions]
           [org.yaml.snakeyaml.constructor SafeConstructor]
           [org.yaml.snakeyaml.nodes MappingNode ScalarNode]))

(defn- require! [x]
  (when-not x (throw (ex-info "Unsafe outline edit" {:reason :invalid})))
  x)

(defn- nodes [groups]
  (mapcat #(tree-seq (comp seq :children) :children %) groups))

(defn parse [source]
  (let [doc (md/parse source)
        {:keys [blocks status]} (blocks/project (:revision doc) doc)
        groups (filterv #(= :explicit (:identity-status %)) (nodes blocks))]
    (require! (= :ready status))
    (assoc doc :blocks blocks :groups groups
           :scopes (get-in doc [:frontmatter :properties "simmis" "blocks"] {}))))

(defn- tree [groups]
  (mapv (fn [{:keys [id children]}] [id (tree children)])
        (filter #(= :explicit (:identity-status %)) groups)))

(defn check-inline! [before after]
  (let [a (parse before) b (parse after)]
    (require! (= (tree (:blocks a)) (tree (:blocks b))))
    (require! (= (:frontmatter a) (:frontmatter b)))))

(defn sections [{:keys [blocks]}]
  (letfn [(walk [{:keys [syntax children id identity-status]} parents]
            (let [ids (cond-> parents (= :explicit identity-status) (conj (str id)))]
              (concat (map #(assoc (select-keys % [:from :to :kind]) :groups ids) syntax)
                      (mapcat #(walk % ids) children))))]
    (->> blocks (mapcat #(walk % [])) (sort-by :from) vec)))

(defn- newline-of [s] (or (re-find #"\r\n|\r|\n" s) "\n"))
(defn- splice [s i j piece] (str (subs s 0 i) piece (subs s j)))
(defn- ids [doc] (set (map :id (:groups doc))))

(defn- checked [s expected]
  (require! (= expected (ids (parse s))))
  s)

(defn promote [{:keys [source] :as doc} offset id]
  ;; A list is indivisible here. A heading owns a section, so don't change
  ;; its scope by wrapping just the heading.
  (let [{:keys [from to kind]} (require! (some #(when (= offset (:from %)) %) (sections doc)))
        nl (newline-of source)
        body (subs source from to)
        prose (str/replace body #"\s+$" "")]
    (require! (not (blocks/paragraph-anchor source {:kind kind :from from :to to})))
    (require! (and (not= kind :Heading)
                   (or (= from (:body-from doc)) (#{\newline \return} (nth source (dec from))))))
    (checked (splice source from to
                     (if (= kind :Paragraph)
                       (str prose " ^" id (subs body (count prose)))
                       (str "<!-- simmis:block " id " -->" nl nl body
                            nl nl "<!-- /simmis:block -->" nl nl)))
             (conj (ids doc) id))))

(defn- mapping [^MappingNode node key]
  (require! (instance? MappingNode node))
  (some (fn [entry]
          (let [k (.getKeyNode entry)]
            (when (and (instance? ScalarNode k) (= key (.getValue ^ScalarNode k)))
              (.getValueNode entry))))
        (.getValue node)))

(defn- replace-scopes [source {:keys [raw value-from]} next-value]
  ;; Compose only previously admitted YAML. SnakeYAML marks use Unicode
  ;; code points, while the editor and Markdown parser use UTF-16 offsets.
  (let [policy (md/yaml-options)
        options (doto (LoaderOptions.)
                  (.setAllowDuplicateKeys false)
                  (.setAllowRecursiveKeys false)
                  (.setMaxAliasesForCollections 0)
                  (.setNestingDepthLimit (:nesting-depth-limit policy))
                  (.setCodePointLimit (:code-point-limit policy)))
        root (.compose (Yaml. (SafeConstructor. options)) (StringReader. raw))
        reserved (require! (mapping root "simmis"))
        blocks (mapping reserved "blocks")
        node (or blocks reserved)
        pos #(+ value-from (.offsetByCodePoints ^String raw 0 (.getIndex %)))
        from (pos (.getStartMark node))
        to (pos (.getEndMark node))
        old (subs source from to)
        end (- to (count (re-find #"\s+$" old)))]
    ;; Never silently throw away YAML commentary, anchors or aliases.
    (require! (and (instance? MappingNode node)
                   (not (.getAnchor node))
                   (not (re-find #"(?:^|\s)[#&*]" old))))
    (splice source from end (json/write-value-as-string (if blocks (get next-value "blocks") next-value)))))

(defn- with-scopes
  "Patch only reserved metadata and verify the entire resulting mapping."
  [source scopes]
  (let [{:keys [frontmatter body-from] :as doc} (parse source)
        props (:properties frontmatter {})
        reserved (get props "simmis" {"version" 1})
        next-value (assoc reserved "blocks" scopes)
        nl (newline-of source)
        line (str "simmis: " (json/write-value-as-string next-value))
        page (or (get props "simmis-id") (str (random-uuid)))
        extra (str (when-not (get props "simmis-id") (str "simmis-id: " page nl))
                   (when-not (get props "simmis") (str line nl)))
        result (if frontmatter
                 (let [p (:value-to frontmatter)
                       added (splice source p p extra)]
                   (if (get props "simmis")
                     (replace-scopes added frontmatter next-value)
                     added))
                 (splice source body-from body-from (str "---" nl extra "---" nl)))]
    (require! (= (assoc props "simmis" next-value "simmis-id" page)
                 (get-in (parse result) [:frontmatter :properties])))
    (checked result (ids doc))))

(defn properties [doc id scope]
  (require! ((ids doc) id))
  (with-scopes (:source doc) (assoc (:scopes doc) (str id) scope)))

(defn- group [doc id]
  (require! (some #(when (= id (:id %)) %) (:groups doc))))

(defn transfer
  "Move a delimited subtree to the end of another page or before a group.
   All returned sources must be published together."
  [docs path id destination before]
  (let [src (docs path) dest (docs destination)
        {:keys [from to] :as subtree} (group src id)
        moved (set (map :id (nodes [subtree])))
        keys* (map str moved)
        scopes (select-keys (:scopes src) keys*)
        same? (= path destination)
        s (:source src)
        piece (subs s from to)
        at (if before (:from (group dest before)) (count (:source dest)))
        _ (require! (not (and same? (<= from at to))))
        nl (newline-of (:source dest))
        rest-text (splice s from to "")
        insert-at (if (and same? (> at to)) (- at (- to from)) at)
        next-text (splice (if same? rest-text (:source dest)) insert-at insert-at
                          (str nl nl piece nl nl))
        next-doc (parse next-text)]
    ;; Moving a leading block must never promote a thematic break or a
    ;; Markdown example into active page metadata.
    (require! (= (:frontmatter dest) (:frontmatter next-doc)))
    (when-not same?
      (require! (= (:frontmatter src) (:frontmatter (parse rest-text)))))
    (require! (= (tree [subtree]) (tree [(group next-doc id)])))
    (if same?
      {path (checked next-text (ids src))}
      {path (cond-> (checked rest-text (apply disj (ids src) moved))
              (seq scopes) (with-scopes (apply dissoc (:scopes src) keys*)))
       destination (cond-> (checked next-text (into (ids dest) moved))
                     (seq scopes) (with-scopes (merge (:scopes dest) scopes)))})))
