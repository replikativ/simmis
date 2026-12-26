(ns is.simm.schema.value
  "The kinds of plain values a property can have. A schema names a kind as the
   codomain of an attribute. This is the one place that says what it means.

   A decimal is written as text wherever numbers could lose digits. A date is
   a calendar day without a time zone, so it stays text and sorts as such."
  (:require [clojure.string :as str]))

(def kinds
  "What people and tools call a kind, and the katzen type of its column."
  {:String {:kind "text" :column :String}
   :Long {:kind "integer" :column :Long}
   :Decimal {:kind "decimal" :column :BigDec}
   :Date {:kind "date" :column :String}
   :Boolean {:kind "boolean" :column :Boolean}
   ;; The path of any file in the Memory, as a receipt. Pages have ids, files
   ;; do not. `managed/changes` sees to it that the file is there.
   :File {:kind "file" :column :String}})

(def by-kind (into {} (map (fn [[codom {:keys [kind]}]] [kind codom])) kinds))

(defn kind
  "The kind of a field, as in forms and tables. Everything else is a reference."
  [{:keys [codom choices]}]
  (cond choices "choice" (kinds codom) (:kind (kinds codom)) :else "ref"))

(defn- decimal [s]
  (when (re-matches #"-?\d{1,20}(\.\d{1,10})?" s) (BigDecimal. ^String s)))

(defn- file [s]
  (when (and (<= 1 (count s) 512) (not (str/blank? s)) (not (re-find #"\p{Cntrl}" s))) s))

(defn- date [s]
  (when (re-matches #"\d{4}-\d{2}-\d{2}" s)
    (try (java.time.LocalDate/parse s) s
         (catch java.time.DateTimeException _ nil))))

(defn valid? [{:keys [codom choices]} x]
  (case codom
    :String (and (string? x) (not (str/blank? x)) (or (nil? choices) (some? (some #{x} choices))))
    :Long (int? x)
    :Decimal (and (decimal? x) (<= 0 (.scale ^BigDecimal x)) (some? (decimal (.toPlainString ^BigDecimal x))))
    :Date (and (string? x) (some? (date x)))
    :Boolean (boolean? x)
    :File (and (string? x) (some? (file x)))
    false))

(defn text
  "The value as people and tools see it."
  [x]
  (if (decimal? x) (.toPlainString ^BigDecimal x) (str x)))

(defn parse
  "The value that a text stands for, or nil."
  [codom s]
  (when (string? s)
    (case codom
      :String s
      :Long (parse-long s)
      :Decimal (decimal s)
      :Date (date s)
      :Boolean (parse-boolean s)
      :File (file s)
      nil)))

(defn to-page
  "The value for the header of a page."
  [x]
  (if (decimal? x) (text x) x))

(defn from-page
  "The value from the header of a page, or nil."
  [codom x]
  (case codom
    :Long (when (int? x) (long x))
    :Boolean (when (boolean? x) x)
    (parse codom x)))

(defn choices? [xs]
  (and (vector? xs) (<= 1 (count xs) 32) (apply distinct? xs)
       (every? #(and (string? %) (not (str/blank? %)) (<= (count %) 100)
                     (not (re-find #"[\r\n]" %))) xs)))
