(ns is.simm.desktop.block-editor
  "Structural commands and typed annotations on ordinary Markdown. Sharing
   the managed schema does not turn annotations into trusted business rows."
  (:require [clojure.string :as str]
            [lesart.markdown.syntax :as md]
            [is.simm.documents.blocks :as blocks]
            [clojure.set :as set]
            [datahike.api :as d]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.outline :as outline]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as m]
            [is.simm.schema.value :as value]))

(defn- check [v]
  (when-not v (throw (ex-info "Unsupported block operation" {:reason :invalid})))
  v)

(defn- plain-path! [path]
  (check (and (string? path) (kg/markdown? path)
              (not (re-find #"^(Entities|Collections|Schema|Types|Records)/" path)))))

(defn- ordinary [snapshot basis path]
  (plain-path! path)
  (let [{:keys [form text]} (files/document snapshot {:path path :revision basis})]
    (check (nil? form))
    (outline/parse text)))

(defn- annotation [definition snapshot id text]
  (let [record (coll/parse-record definition text)
        _ (check (empty? (:body record)))
        plan (m/compile-definition definition)
        row (m/describe-record definition plan id record)
        ids (:ids definition)
        aliases (set/map-invert ids)
        targets #(set (map aliases (:simmis.row/type (d/entity @snapshot [:simmis.row/id %]))))
        values (:values record)]
    (crm/validate-row! id row targets)
    [(vec (for [[field value] values
                v (if (vector? value) value [value])]
            {:annotation/block id :annotation/field field
             (cond (uuid? v) :annotation/ref (integer? v) :annotation/integer :else :annotation/text)
             ;; Amounts, days and yes/no are found by their text.
             (if (or (uuid? v) (integer? v)) v (value/text v))}))
     {"types" (sort (map str (:roles record)))
     "properties" (into {} (for [{:keys [name dom]} (:fields row)
                                  :when (contains? values (ids name))]
                              [(str (ids name)) {"id" (str (ids name)) "type" (str (ids dom))}]))
     "values" (into {} (for [[k v] values]
                          [(str k) (let [f #(if (uuid? %) (str %) (value/to-page %))]
                                     (if (vector? v) (mapv f v) (f v)))]))}]))

(defn- editable [definition id scope]
  ;; Imported declarations may use different aliases or carry extra data.
  ;; Do not let a form silently drop or reinterpret those values.
  (let [aliases (set/map-invert (:ids definition))
        allowed (set (map name (get-in definition [:schema :objects])))
        roles (mapv #(some-> % parse-uuid aliases name) (get scope "types"))
        values (get scope "values" {})
        bindings (get scope "properties" {})
        fields (into {} (for [{:keys [name] :as field} (:fields (m/compile-definition definition))]
                          [(str ((:ids definition) name)) field]))
        valid? (fn [[k v]]
                 (let [{:keys [dom codom cardinality]} (fields k)
                       scalar? (if (value/kinds codom)
                                 #(some? (value/from-page codom %))
                                 #(and (string? %) (= % (str (parse-uuid %)))))]
                   (and dom (= {"id" k "type" (str ((:ids definition) dom))} (bindings k))
                        (if (= :many cardinality)
                          (and (sequential? v) (every? scalar? v))
                          (scalar? v)))))]
    (when (and (every? allowed roles) (= (set (keys bindings)) (set (keys values)))
               (every? valid? values))
      {:id id :roles roles :values (into {} (for [[k v] values]
                                              [k (if (sequential? v) (mapv str v) (str v))])) :body ""})))

(defn browse [conn {:keys [block-id] :as cmd}]
  (let [snapshot (atom @conn)
        result (files/browse snapshot cmd)
        {:keys [sections revision path form]} (:document result)
        typed (when (and path (not form)) (coll/page-model snapshot revision path cmd))
        incoming (concat (:incoming typed) (when path (coll/naming-file snapshot revision path)))
        result (cond-> result
                 typed (assoc-in [:document :typed] (dissoc typed :incoming))
                 (seq incoming) (update-in [:document :incoming] (fnil into []) (map #(select-keys % [:field :path])) incoming))]
    (if (and block-id (not (:revision cmd)) (some #(some #{block-id} (:groups %)) sections))
      (if-let [definition (m/read-definition snapshot revision)]
        (let [scope (get (:scopes (ordinary snapshot revision path)) block-id)
              record (editable definition block-id scope)
              model (coll/editor-model definition (m/compile-definition definition) @snapshot @snapshot cmd)]
          (assoc result :block-model (assoc model :record record)))
        result)
      result)))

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

(defn- relocate [snapshot basis path src id destination before rename?]
  (plain-path! destination)
  (check (not (re-find #"[#|\[\]\\\r\n]" destination)))
  (let [same? (= path destination)
        _ (when rename?
            (check (not-any? #(= destination (:path %)) (:files (files/tree snapshot basis))))
            (kg/check-rename! @snapshot path destination))
        subtree (when-not rename? (check (some #(when (= id (:id %)) %) (:groups src))))
        _ (when (and subtree (not same?))
            ;; The base of relative links and the scope of local anchors
            ;; would change. Refuse rather than silently changing meaning.
            (doseq [{:keys [kind from target]} (md/link-references src)
                    :when (<= (:from subtree) from (dec (:to subtree)))]
              (check (and (not= :link kind) (not (str/blank? target)))))
            (doseq [group (tree-seq (comp seq :children) :children subtree)
                    node (:syntax group)]
              (check (not (or (:heading-level node)
                              (blocks/paragraph-anchor (:source src) node))))))
        ids (when subtree (map :id (tree-seq (comp seq :children) :children subtree)))
        inbound (when-not same? (kg/inbound @snapshot path ids))
        load! #(if (= path %) src (ordinary snapshot basis %))
        updates (into {} (for [[p edges] (group-by :kg/file inbound)]
                           [p (rewrite (load! p) edges destination)]))
        doc #(if-let [text (updates %)] (outline/parse text) (load! %))]
    (if rename?
      (let [text (:source (doc path))]
        ;; A changed base directory would reinterpret relative Markdown URLs.
        (check (not-any? #(= :link (:kind %)) (md/link-references (md/parse text))))
        (assoc updates path nil destination text))
      (merge updates (outline/transfer (assoc {path (doc path)} destination (doc destination))
                                       path id destination before)))))

(defn write! [conn actor {:keys [path basis kind position identity destination before text] :as cmd}]
  (files/publish-files!
   conn actor cmd
   (fn [snapshot]
     (let [src (ordinary snapshot basis path)
           id (some-> identity parse-uuid)
           [changes facts]
           (case kind
             "promote" [{path (outline/promote src position (random-uuid))} []]
             ("move" "rename")
             [(relocate snapshot basis path src id destination (some-> before parse-uuid) (= kind "rename")) []]
             "properties"
             (let [definition (check (m/read-definition snapshot basis))
                   _ (check (editable definition identity (get (:scopes src) identity)))
                   [facts scope] (annotation definition snapshot id text)
                   updated (outline/properties src id scope)
                   existing (and (= scope (get (:scopes src) identity))
                                 (seq (d/datoms @snapshot :avet :annotation/block id)))]
               ;; An imported declaration may already have exactly the
               ;; proposed bytes. Never mutate facts behind an existing cut.
               (check (or existing (empty? facts) (not= updated (:source src))))
               [{path updated} (if existing [] facts)]))]
       (doseq [[_ source] changes :when source]
         (check (not (re-find #"^```simmis(?:\r?\n|$)" source))))
       [changes (constantly facts)]))))
