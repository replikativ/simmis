(ns is.simm.desktop.outline
  "Source transformations for the Memory editor. All offsets refer to one
   admitted revision. No HTML recognition or UUID inference in the browser."
  (:require [clojure.string :as str]
            [is.simm.documents.blocks :as blocks]
            [lesart.markdown.syntax :as md]))

(defn- require! [x]
  (when-not x (throw (ex-info "Unsafe outline edit" {:reason :invalid})))
  x)

(defn parse [source]
  (let [doc (md/parse source)
        {:keys [blocks groups status]} (blocks/project (:revision doc) doc)]
    (require! (= :ready status))
    (assoc doc :blocks blocks :groups groups)))

(defn- tree [groups]
  (mapv (fn [{:keys [id children]}] [id (tree children)])
        (filter #(= :explicit (:identity-status %)) groups)))

(defn check-inline! [before after]
  (let [a (parse before) b (parse after)]
    (require! (= (tree (:blocks a)) (tree (:blocks b))))
    (require! (= (:frontmatter a) (:frontmatter b)))))

(defn- items [source node]
  (for [item (blocks/items node) :let [text (blocks/own-text item) id (:id (blocks/anchor source item))]
        :when text]
    (cond-> {:from (:from text) :to (:to item)} id (assoc :id (str id)))))

(defn sections
  "The parts in which a page is shown and edited, in order. A list is one part
   and names its `:items`."
  [{:keys [blocks source]}]
  (letfn [(walk [{:keys [syntax children id identity-status]} parents]
            (let [ids (cond-> parents (= :explicit identity-status) (conj (str id)))]
              (concat (for [node syntax]
                        (cond-> (assoc (select-keys node [:from :to :kind]) :groups ids)
                          (blocks/lists (:kind node)) (assoc :items (vec (items source node)))))
                      (mapcat #(walk % ids) children))))]
    (->> blocks (mapcat #(walk % [])) (sort-by :from) vec)))

(defn- newline-of [s] (or (re-find #"\r\n|\r|\n" s) "\n"))
(defn- splice [s i j piece] (str (subs s 0 i) piece (subs s j)))
(defn- ids [doc] (set (map :id (:groups doc))))

(defn- checked [s expected]
  (require! (= expected (ids (parse s))))
  s)

(defn- level-of [{:keys [syntax heading-level]}]
  (or heading-level (:heading-level (first syntax))))

(defn- section-end
  "Where the section of the heading at `offset` ends, inside the innermost block
   around that heading."
  [{:keys [blocks]} offset]
  (letfn [(parts [{:keys [syntax children]}] (sort-by :from (concat syntax children)))
          (look [siblings]
            (let [[heading & after] (drop-while #(<= (:to %) offset) siblings)]
              (if (or (:heading-level heading) (not= :explicit (:identity-status heading)))
                (let [level (level-of heading)]
                  (:to (last (cons heading (take-while #(not (some-> (level-of %) (<= level))) after)))))
                (look (parts heading)))))]
    (look blocks)))

(defn- mark-text
  "Write the identity after the text of a paragraph or list item."
  [source {:keys [from to] :as paragraph} id]
  (require! (not (blocks/paragraph-anchor source paragraph)))
  (let [body (subs source from to)
        prose (str/replace body #"\s+$" "")]
    (splice source from to (str prose " ^" id (subs body (count prose))))))

(defn promote
  "Give the block at `offset` an identity. Where a part of the page begins, that
   is the part, and with a heading its section. Otherwise it is the list item
   around `offset`."
  [{:keys [source] :as doc} offset id]
  (checked
   (if-let [{:keys [from to kind] :as part} (some #(when (= offset (:from %)) %) (sections doc))]
     (if (= kind :Paragraph)
       (mark-text source part id)
       (let [nl (newline-of source)
             to (if (= kind :Heading) (section-end doc from) to)]
         (require! (or (= from (:body-from doc)) (#{\newline \return} (nth source (dec from)))))
         (splice source from to
                 (str "<!-- simmis:block " id " -->" nl nl (str/trimr (subs source from to))
                      nl nl "<!-- /simmis:block -->" nl nl))))
     (let [around (filter #(and (<= (:from %) offset) (< offset (:to %))) (mapcat blocks/items (:nodes doc)))]
       (mark-text source (require! (blocks/own-text (last around))) id)))
   (conj (ids doc) id)))

(defn group [doc id]
  (require! (some #(when (= id (:id %)) %) (:groups doc))))

(defn inside
  "The identities in a block, its own first."
  [doc {:keys [id from to]}]
  (into [id] (comp (filter #(and (<= from (:from %)) (<= (:to %) to))) (map :id) (remove #{id})) (:groups doc)))

(defn- cut-item
  "A list item with everything below it as `[from text]`, moved to the left edge."
  [{:keys [source]} {:keys [from to]}]
  (let [start (loop [i from] (if (and (pos? i) (#{\space \tab} (nth source (dec i)))) (recur (dec i)) i))
        indent (subs source start from)]
    (require! (or (zero? start) (#{\newline \return} (nth source (dec start)))))
    [start (->> (str/split (subs source start to) #"(?<=\n)")
                (map #(cond-> % (str/starts-with? % indent) (subs (count indent))))
                str/join str/trimr)]))

(defn- marker [text] (re-find #"^(?:[-+*]|\d+[.)])" text))
(defn- ordered? [text] (boolean (re-find #"^\d" text)))

(defn- join-item
  "Where and how the item `text` goes before the block `target` or to the end."
  [{:keys [source nodes] :as doc} text target nl]
  (let [last-list (when (blocks/lists (:kind (last nodes))) (last nodes))
        beside (cond target (when (:item? target) target) last-list (last (:children last-list)))
        other (when beside (marker (subs source (:from beside))))
        same? (and other (= (ordered? text) (ordered? other)))]
    (require! (or same? (not (:item? target))))
    (if-not same?
      [(or (:from target) (count source)) (str nl nl text nl nl)]
      (let [text (cond-> text (not (ordered? text)) (str/replace-first #"^[-+*]" other))]
        (if target
          (let [[start] (cut-item doc target)
                indent (subs source start (:from target))]
            [start (str (->> (str/split text #"(?<=\n)") (map #(cond->> % (not (str/blank? %)) (str indent))) str/join) nl)])
          (let [end (count (str/trimr source))] [end (str nl text (when (= end (count source)) nl))]))))))

(defn transfer
  "Move a block with everything in it to the end of another page or before
   another block. All returned sources must be published together."
  [docs path id destination before]
  (let [src (docs path) dest (docs destination)
        {:keys [from to item?] :as moved} (group src id)
        target (when before (group dest before))
        same? (= path destination)
        s (:source src)
        nl (newline-of (:source dest))
        [from piece] (if item? (cut-item src moved) [from (subs s from to)])
        [at piece] (cond
                     item? (join-item dest piece target nl)
                     ;; A paragraph or section does not go into a list.
                     :else (do (require! (not (:item? target)))
                               [(or (:from target) (count (:source dest))) (str nl nl piece nl nl)]))
        _ (require! (not (and same? (<= from at to))))
        rest-text (splice s from to "")
        at (if (and same? (> at to)) (- at (- to from)) at)
        next-text (splice (if same? rest-text (:source dest)) at at piece)
        next-doc (parse next-text)
        ids-moved (inside src moved)]
    ;; Moving a leading block must never promote a thematic break or a
    ;; Markdown example into active page metadata.
    (require! (= (:frontmatter dest) (:frontmatter next-doc)))
    (when-not same?
      (require! (= (:frontmatter src) (:frontmatter (parse rest-text)))))
    (require! (= ids-moved (inside next-doc (group next-doc id))))
    (if same?
      {path (checked next-text (ids src))}
      {path (checked rest-text (reduce disj (ids src) ids-moved))
       destination (checked next-text (into (ids dest) ids-moved))})))
