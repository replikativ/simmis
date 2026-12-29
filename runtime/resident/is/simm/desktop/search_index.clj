(ns is.simm.desktop.search-index
  "One Scriptum generation per Datahike snapshot. The file projection is
   rebuildable from published Geschichte content. Its text stays out of AVET."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [datahike.index.secondary :as sec]
            [dvergr.search.secondary :as secondary]
            [is.simm.schema.managed :as managed]
            [lesart.markdown.syntax :as md]
            [scriptum.core :as sc])
  (:import [java.util Locale]))

(def files :finder/fulltext)
(def page-size 12)
(def probe-size (inc page-size))

(defn install! [conn]
  (when-not (d/entity @conn [:db/ident files])
    (d/transact conn
      [{:db/ident :finder/path :db/valueType :db.type/string :db/cardinality :db.cardinality/one
        :db/unique :db.unique/identity}
       {:db/ident :finder/body :db/valueType :db.type/string :db/cardinality :db.cardinality/one
        :db.secondary/only true}
       {:db/ident files :db.secondary/type :scriptum :db.secondary/attrs [:finder/body]
        :db.secondary/config (if-let [path (get-in @conn [:config :store :path])]
                               {:path (str path "-ft")} {})}])))

(defn words [s]
  (distinct (re-seq #"[\p{L}\p{M}\p{N}]+" (.toLowerCase ^String s Locale/ROOT))))

(defn matches? [terms tokens]
  (every? (fn [term] (some #(str/starts-with? % term) tokens)) terms))

(defn changes [db sources]
  (vec (keep (fn [[path text]]
               (if (nil? text)
                 (when-let [old (d/entity db [:finder/path path])]
                   [:db.fn/retractEntity (:db/id old)])
                 ;; Include path components separately (Lucene can keep dots in a token).
                 {:finder/path path :finder/body (str (str/join " " (words path)) "\n" text)}))
             sources)))

(defn ranked [db ident terms opts]
  ;; Literal prefixes for completion, with BM25 boosts for complete words.
  ;; Never interpret a user's text as Lucene query syntax.
  (when (and (secondary/ready? db ident) (get-in db [:secondary-indices ident]))
    (secondary/search db ident
      (sc/bool-query (mapcat (fn [term] [[(sc/prefix-query :value term) :must]
                                          [(sc/term-query :value term) :should]]) terms))
      (assoc opts :limit probe-size))))

(defn- result [db terms [eid score]]
  (let [path (:finder/path (d/entity db eid))
        body (sec/-sec-value (get-in db [:secondary-indices files]) :finder/body eid)
        text (subs body (inc (str/index-of body "\n")))
        ;; Locate a representative match in the original text, never in a
        ;; case-folded copy whose character offsets may differ.
        matcher (re-matcher (re-pattern (str "(?iu)" (java.util.regex.Pattern/quote (first terms)))) text)
        offset (when (.find matcher) (.start matcher))
        start (if (managed/record-id path) (or (:to (md/frontmatter text)) 0) 0)
        excerpt (when offset (max offset start))
        block (when offset
                (->> (d/datoms db :avet :kg/file path)
                     (map #(d/entity db (:e %)))
                     (filter #(and (= :group (:kg/kind %)) (:kg/explicit %)
                                   (<= (:kg/from %) offset) (< offset (:kg/to %))))
                     (sort-by #(- (:kg/to %) (:kg/from %))) first :kg/id))]
    (cond-> {:path path :score (double score)}
      excerpt (assoc :snippet (str/trim (subs text (max start (- excerpt 32)) (min (count text) (+ excerpt 88)))))
      block (assoc :block (str block)))))

(defn find-files [db terms]
  (if-let [hits (ranked db files terms {})]
    {:files (mapv #(result db terms %) (take page-size hits))
     :limited? (> (count hits) page-size)}
    {:unavailable? true}))
