(ns is.simm.desktop.block-editor
  "Give a part of a page an identity, and move it with the links to it."
  (:require [clojure.string :as str]
            [lesart.markdown.syntax :as md]
            [is.simm.documents.blocks :as blocks]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.outline :as outline]
            [is.simm.schema.managed :as m]))

(defn- check [v]
  (when-not v (throw (ex-info "Unsupported block operation" {:reason :invalid})))
  v)

(defn- plain-path! [path]
  (check (and (string? path) (kg/markdown? path)
              (not (m/reserved? path)))))

(defn- ordinary [snapshot basis path]
  (plain-path! path)
  (outline/parse (:text (files/document snapshot {:path path :revision basis}))))

(defn browse [conn cmd]
  (let [snapshot (atom @conn)
        result (files/browse snapshot cmd)
        {:keys [revision path]} (:document result)
        typed (when path (coll/page-model snapshot revision path cmd))
        incoming (concat (:incoming typed) (when path (coll/naming-file snapshot revision path)))]
    (cond-> result
      typed (assoc-in [:document :typed] (dissoc typed :incoming))
      (seq incoming) (update-in [:document :incoming] (fnil into []) (map #(select-keys % [:field :path])) incoming))))

(defn- rewrite [doc edges destination]
  ;; Reparse just the indexed sources. Never replace text in code, a label,
  ;; or an unsupported reference definition.
  (let [source (:source doc)
        tree doc
        refs (into {} (map (juxt :from identity)) (md/link-references tree))
        edits (for [{:kg/keys [file from to kind target href]} edges
                    :let [ref (refs from)]]
                (do
                  (check (and (= kind (:kind ref)) (= to (:to ref))))
                  (if href
                    (let [raw (subs source from to)
                          tail (str "](" href ")")
                          url (first (str/split href #"#" 2))
                          start (- to (count href) 1)]
                      ;; Definitions and escaped/title-bearing URLs need a
                      ;; separate editing contract. Refuse partial repairs.
                      (check (and (#{:Link :Image} (:syntax ref)) (str/ends-with? raw tail)))
                      {:from start :to (+ start (count url)) :text (kg/relative-url file destination)})
                    (let [start (+ from (if (= :embed kind) 3 2))
                          end (+ start (count (:target ref)))]
                      (check (and (= target (str/trim (:target ref)))
                                  (= (:target ref) (subs source start end))))
                      {:from start :to end :text destination}))))]
    (:source (md/patch source (:revision tree) (vec edits)))))

(defn- relocate
  "Move the block `id` to the page `destination`, before another block or to its
   end, with the links to it."
  [snapshot basis path src id destination before]
  (plain-path! destination)
  (let [same? (= path destination)
        subtree (check (some #(when (= id (:id %)) %) (:groups src)))
        _ (when-not same?
            ;; The base of relative links and the scope of local anchors
            ;; would change. Refuse rather than silently changing meaning.
            (doseq [{:keys [kind from target]} (md/link-references src)
                    :when (<= (:from subtree) from (dec (:to subtree)))]
              (check (and (not= :link kind) (not (str/blank? target)))))
            (doseq [group (tree-seq (comp seq :children) :children subtree)
                    node (:syntax group)]
              (check (not (or (:heading-level node)
                              (blocks/paragraph-anchor (:source src) node))))))
        ids (map :id (tree-seq (comp seq :children) :children subtree))
        inbound (when-not same? (kg/inbound @snapshot path ids))
        load! #(if (= path %) src (ordinary snapshot basis %))
        updates (into {} (for [[p edges] (group-by :kg/file inbound)]
                           [p (rewrite (load! p) edges destination)]))
        doc #(if-let [text (updates %)] (outline/parse text) (load! %))]
    (merge updates (outline/transfer (assoc {path (doc path)} destination (doc destination))
                                     path id destination before))))

(defn write! [conn actor {:keys [path basis kind position identity destination before] :as cmd}]
  (files/publish-files!
   conn actor cmd
   (fn [snapshot]
     (let [src (ordinary snapshot basis path)]
       [(case kind
          "promote" {path (outline/promote src position (random-uuid))}
          "move" (relocate snapshot basis path src (some-> identity parse-uuid) destination (some-> before parse-uuid)))
        (constantly [])]))))
