(ns is.simm.desktop.office
  "Office files use Geschichte's semantic reader and normal Memory commits.
   Editors operate on caller-owned bytes. They never open a path or run formulas."
  (:require [clojure.string :as str]
            [is.simm.desktop.legacy :as legacy]
            [is.simm.desktop.package :as package]
            [geschichte.code :as code]
            [lesart.office :as reader]))

(def ^:private options {:readers [(reader/reader)]})
(def max-bytes package/max-bytes)
(defn format-of
  "A workbook with macros is a workbook. Editing it keeps them."
  [path]
  (let [format (some->> path (re-find #"(?i)\.(xlsx|xlsm|docx|pptx|odt|ods|odp)$") second str/lower-case keyword)]
    (if (= :xlsm format) :xlsx format)))
(defn office? [path] (boolean (format-of path)))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- read! [path raw]
  (check (bytes? raw) :invalid)
  (check (<= (alength ^bytes raw) max-bytes) :limit)
  (let [{:keys [forms error parts]}
        (try ((:read (reader/reader)) path raw)
             (catch Exception _ (throw (ex-info "Unreadable Office file" {:reason :invalid}))))]
    (let [format (format-of path)
          root ({:xlsx "xl/workbook.xml" :docx "word/document.xml" :pptx "ppt/presentation.xml"} format)
          odf ({:odt "text" :ods "spreadsheet" :odp "presentation"} format)]
      (check (if root (contains? parts root)
                 (and odf (contains? parts "content.xml")
                      (= (str "application/vnd.oasis.opendocument." odf)
                         (some-> (get (package/read-parts raw) "mimetype") (String. "UTF-8"))))) :invalid))
    ;; Cap the expanded semantic payload independently of compressed size.
    ;; Of a large workbook the reader indexes the formulas and texts it has room for.
    (check (and (or (not error) (and (= :xlsx (format-of path)) (re-find #"^Only \d+ of \d+ cells" error)))
                (<= (count forms) (if (= :xlsx (format-of path)) 10000 5000))
                (<= (reduce + (map #(+ (count (:name %)) (count (:text %))) forms)) (* 1024 1024))) :limit)
    forms))

(defn validate! [path raw] (read! path raw) raw)

(defn- excerpt [s]
  (if (and s (> (count s) 240)) (str (subs s 0 240) "…") s))

(defn- macros
  "Of a file that is shown. One can still open it if they cannot be read."
  [raw]
  (try (legacy/macros raw)
       (catch clojure.lang.ExceptionInfo _ [{:name "unreadable" :text "The macros of this file cannot be read."}])))

(defn- shortened [text]
  (if (< 20000 (count text))
    (str (subs text 0 20000) "\n… " (- (count text) 20000) " more characters. Download the file to read them.")
    text))

(defn- macro-changes
  "Compares whole macros and shows them shortened. Unreadable ones always count as changed."
  [before after]
  (let [by-name #(into {} (map (juxt :name :text)) (some-> % macros))
        was (by-name before) now (by-name after)]
    (vec (for [name (sort (into (set (keys was)) (keys now)))
               :when (or (= "unreadable" name) (not= (was name) (now name)))]
           {:kind :macro :name (str "Macro " name) :before (some-> (was name) shortened) :after (some-> (now name) shortened)}))))

(defn preview [path raw]
  (let [forms (read! path raw)
        format (format-of path)
        runs (when (#{:docx :pptx :odt :odp} format)
               (take 300 (filter #(<= (count (:text %)) 8192) (package/runs raw))))]
    {:format format
     :macros (when (= :xlsx format) (not-empty (mapv #(update % :text shortened) (macros raw))))
     :runs (when runs (->> runs
                      (reductions (fn [[n _] run] [(+ n (count (:text run))) run]) [0 nil])
                      rest (take-while #(<= (first %) 32768)) (mapv second)))
     :total (count forms) :rows (mapv #(-> (select-keys % [:name :kind :text]) (update :text excerpt))
                                     (take 100 forms))}))

(defn compare-files
  "What changed in a document, as its sheets, paragraphs or slides, or nil if
   that cannot be read."
  [path before after]
  (let [report (code/diff path before after options)]
    (when (and report (empty? (:errors report)))
      {:office (-> (select-keys report [:moves :parts])
                   (assoc :changes (into (mapv #(select-keys % [:kind :name :was :before :after]) (:changes report))
                                         (when (= :xlsx (format-of path)) (macro-changes before after)))
                          :affected (mapv #(select-keys % [:name :text]) (:affected report))))})))

(defn inspect
  ([path raw] (inspect path raw 0))
  ([path raw offset]
   (check (and (integer? offset) (<= 0 offset 5000)) :invalid)
   (let [forms (read! path raw)]
     {:parts (vec (sort (keys (package/read-parts raw))))
      :total (count forms)
      :entries (mapv #(select-keys % [:kind :name :text :defines :uses]) (take 100 (drop offset forms)))})))

(defn replace-text [raw old replacement]
  (check (and (string? old) (not (str/blank? old))) :invalid)
  (let [matches (filter #(= old (:text %)) (package/runs raw))]
    (check (= 1 (count matches)) :invalid)
    (package/correct raw (first matches) replacement)))
