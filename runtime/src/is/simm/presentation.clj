(ns is.simm.presentation
  "Inert descriptions shared by host forms, notebook receipts and public frames."
  (:require [clojure.string :as str]))

(defn field
  "Common display keys. The source owns identity, constraints and submission."
  [id label kind required?]
  {:id id :label label :kind kind :required (boolean required?)})

(defn- check [v reason]
  (when-not v (throw (ex-info (name reason) {:reason reason}))))

(defn- display-number? [n]
  (or (and (int? n) (<= -9007199254740991 n 9007199254740991))
      (and (double? n) (Double/isFinite n))))

(defn report [kind columns rows]
  ;; Bound and copy the data while inside SCI evaluation. No lazy objects,
  ;; handlers, markup or transport capabilities cross into the receipt.
  (let [title? #(and (string? %) (<= 1 (count %) 60) (not (str/blank? %)))
        cell? #(or (nil? %) (boolean? %) (display-number? %) (and (string? %) (<= (count %) 240)))
        bars? (= kind :bars)]
    (when-not (and (#{:table :bars} kind)
                   (vector? columns) (<= 1 (count columns) 10)
                   (every? title? columns) (apply distinct? columns)
                   (vector? rows) (<= 1 (count rows) 50)
                   (every? #(and (vector? %) (= (count %) (count columns)) (every? cell? %)) rows)
                   (or (not bars?)
                       (and (= 2 (count columns))
                            (every? (fn [[label value]]
                                      (and (title? label) (display-number? value) (not (neg? value)))) rows)))
                   (<= (reduce + (map count (filter string? (mapcat identity rows)))) 4000))
      (throw (ex-info "Invalid report. Check column names, scalar cells and row dimensions." {})))
    {:kind kind :columns (mapv identity columns) :rows (mapv #(mapv identity %) rows)}))

(defn card [title rows]
  (let [text? #(and (string? %) (not (str/blank? %)) (<= (count %) 240))]
    (check (and (text? title) (vector? rows) (<= 1 (count rows) 12)
                (every? #(and (vector? %) (= 2 (count %)) (every? text? %)) rows)
                (apply distinct? (map first rows))) :invalid-card)
    {:kind :card :title title :rows (mapv (fn [[label value]] [label value]) rows)}))

(defn- component [spec]
  (check (and (vector? spec) (= 3 (count spec))) :invalid-component)
  (let [[kind header rows] spec]
    (if (= kind :card) (card header rows) (report kind header rows))))

(defn compose
  "Check 1–6 [:card title rows], [:table columns rows] or [:bars columns rows].
   Return inert display data for inspection. Supply the original vectors to
   simmis.ui/show in a notebook or :simmis-report in a model view."
  [specs]
  (check (and (vector? specs) (<= 1 (count specs) 6)) :invalid-view)
  (let [view {:kind :stack :items (mapv component specs)}]
    (check (<= (count (binding [*print-length* nil *print-level* nil] (pr-str view))) 16000) :view-too-large)
    view))
