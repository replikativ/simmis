(ns is.simm.schema.page
  "Managed records use the wiki page profile. The schema determines which
   strings denote references. Only the managed writer can publish row facts."
  (:require [clojure.string :as str]
            [is.simm.documents.identity :as identity]
            [lesart.markdown.syntax :as md]
            [is.simm.documents.metadata :as metadata]
            [is.simm.schema.value :as value]
            [jsonista.core :as json]))

(defn- require! [x]
  (or x (throw (ex-info "Invalid managed page" {:reason :invalid-record}))))

(defn- fields [{:keys [ids schema]}]
  (into {} (for [{k :name :keys [dom codom]} (concat (:attrs schema) (:homs schema))]
             [(ids k) {:alias (str (namespace k) "." (name k))
                       :type (ids dom) :codom codom}])))

(defn- scalar [v]
  ;; JSON flow values are YAML. Keep date-like strings, "yes", multi-line
  ;; text and Unicode line separators literal through the YAML reader.
  (str/escape (json/write-value-as-string v)
              {\u0085 "\\u0085" \u2028 "\\u2028" \u2029 "\\u2029"}))

(defn encode [definition id {:keys [roles values body card]}]
  (let [fs (fields definition)
        props (into (sorted-map)
                    (for [[k v] values :let [{:keys [alias type]} (require! (fs k))]]
                      [alias [(if (vector? v) (mapv value/to-page v) (value/to-page v)) (array-map "id" (str k) "type" (str type))]]))]
    (str "---\nsimmis-id: " id "\n"
         (apply str (for [[alias [v]] props] (str alias ": " (scalar v) "\n")))
         "simmis:\n  version: 1\n  types: " (scalar (mapv str (sort roles))) "\n"
         (when card (str "  card: " (scalar (mapv str card)) "\n"))
         (when (seq props)
           (str "  properties:\n"
                (apply str (for [[alias [_ binding]] props]
                             (str "    " alias ": " (scalar binding) "\n")))))
         "---\n" body)))

(defn- values-of [definition {:keys [bindings values]}]
  (let [fs (fields definition)
        aliases (into {} (map (fn [[k f]] [(:alias f) k])) fs)]
    (into {}
          (for [[alias {:keys [id declaring-type]}] bindings
                :let [{:keys [type codom]} (require! (fs id))
                      ;; A schema rename may leave a historical alias.
                      _ (require! (and (= type declaring-type) (= id (get aliases alias id))))
                      value (values alias)
                      parse (fn [x]
                              (let [v (if (value/kinds codom) (value/from-page codom x) (identity/canonical-uuid x))]
                                (require! (some? v))
                                v))]]
            [id (if (sequential? value) (mapv parse value) (parse value))]))))

(defn decode
  "A record that is nothing but typed: its header has no other properties."
  [definition id text]
  (let [{:keys [properties to]} (md/frontmatter text)
        {:keys [document-id status page]} (metadata/decode properties #{})
        {:keys [bindings values types card]} page]
    (require! (and (= :ready status) (= id document-id)
                   (empty? (get-in properties ["simmis" "blocks"]))
                   (= (set (keys bindings)) (set (keys values)))))
    (cond-> {:roles (set types) :body (subs text to) :values (values-of definition page)}
      card (assoc :card card))))

(defn declared
  "What the header of any page says about its types, or nil. Blocks inside the
   page have their own."
  [text]
  (when (and (str/starts-with? text "---") (str/includes? text "simmis"))
    (let [{:keys [properties to]} (md/frontmatter text)
          reserved (get properties "simmis")
          {:keys [document-id status page]} (metadata/decode (if (map? reserved)
                                                               (assoc properties "simmis" (dissoc reserved "blocks"))
                                                               properties) #{})]
      (when (and (= :ready status) (seq (:types page)))
        (assoc page :id document-id :body (subs text to))))))

(defn record
  "The record of a page whose header may have other properties too."
  [definition {:keys [types card body bindings values] :as page}]
  (require! (every? #(contains? values %) (keys bindings)))
  (cond-> {:roles (set types) :body body :values (values-of definition page)}
    card (assoc :card card)))

(defn- without-keys
  "The lines of a header, without the entries of these top-level keys. Comments
   and everything else stay as they are."
  [header gone]
  (first
   (reduce (fn [[kept dropping?] line]
             (let [key (second (re-find #"^[\"']?([^\s\"'#:][^\"':]*)[\"']?[ \t]*:(?:\s|$)" line))
                   dropping? (cond key (contains? gone key)
                                   (re-find #"^(?:[ \t]|-|\r?\n)" line) dropping?
                                   :else false)]
               [(cond-> kept (not dropping?) (str line)) dropping?]))
           ["" false] (re-seq #"[^\n]*\n|[^\n]+$" header))))

(defn assign
  "The page with this record. `header` is what it had before, or empty: other
   properties and blocks in it stay. Without types it is a plain page."
  [definition header id {:keys [roles values card body] :as record}]
  (let [{:keys [properties raw] :as front} (md/frontmatter header)
        nl (if (str/includes? (str header body) "\r\n") "\r\n" "\n")
        reserved (get properties "simmis")
        _ (require! (and (or (nil? front) (map? properties)) (or (nil? reserved) (map? reserved))))
        bound (set (keys (get reserved "properties")))
        blocks (get reserved "blocks")
        generated (encode definition id (assoc record :body ""))
        lines (subs generated 4 (- (count generated) 4))
        wanted (:properties (md/frontmatter generated))
        others (apply dissoc properties "simmis" "simmis-id" bound)
        _ (require! (not-any? #(contains? others %) (keys (dissoc wanted "simmis" "simmis-id"))))
        added (cond (seq roles) (str lines (when (seq blocks) (str "  blocks: " (scalar blocks) "\n")))
                    :else (str "simmis-id: " id "\n"
                               (when (seq blocks) (str "simmis:\n  version: 1\n  blocks: " (scalar blocks) "\n"))))
        kept (if properties (without-keys raw (into #{"simmis" "simmis-id"} bound)) "")
        kept (cond-> kept (and (seq kept) (not (str/ends-with? kept "\n"))) (str nl))
        result (str "---" nl kept (str/replace added "\n" nl) "---" nl body)
        expected (merge others {"simmis-id" (str id)}
                        (when (seq roles) (cond-> wanted (seq blocks) (assoc-in ["simmis" "blocks"] blocks)))
                        (when (and (empty? roles) (seq blocks)) {"simmis" {"version" 1 "blocks" blocks}}))]
    (require! (or (seq roles) (and (empty? values) (empty? card))))
    ;; Anything that this cannot rewrite exactly is left to its author.
    (require! (= expected (:properties (md/frontmatter result))))
    result))
