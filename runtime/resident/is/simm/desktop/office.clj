(ns is.simm.desktop.office
  "Office files use Geschichte's semantic reader and normal Memory commits.
   Editors operate on caller-owned bytes. They never open a path or run formulas."
  (:require [clojure.string :as str]
            [datahike.blob :as blob]
            [geschichte.code :as code]
            [geschichte.code.office :as reader]
            [geschichte.content :as content])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.apache.poi.ss.usermodel CellType]
           [org.apache.poi.ss.util CellReference]
           [org.apache.poi.xssf.usermodel XSSFWorkbook]
           [org.apache.poi.xwpf.usermodel XWPFDocument]))

(def options {:readers [reader/reader]})
(def max-bytes (* 1024 1024))
(defn office? [path] (boolean (and path (re-find #"(?i)\.(xlsx|docx)$" path))))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- read! [path raw]
  (check (bytes? raw) :invalid)
  (check (<= (alength ^bytes raw) max-bytes) :limit)
  (let [{:keys [forms error parts]}
        (try ((:read reader/reader) path raw)
             (catch Exception _ (throw (ex-info "Unreadable Office file" {:reason :invalid}))))]
    (check (contains? parts (if (str/ends-with? (str/lower-case path) ".xlsx")
                              "xl/workbook.xml" "word/document.xml")) :invalid)
    ;; Cap the expanded semantic payload independently of compressed size.
    (check (and (not error) (<= (count forms) 5000)
                (<= (reduce + (map #(+ (count (:name %)) (count (:text %))) forms)) max-bytes)) :limit)
    forms))

(defn validate! [path raw] (read! path raw) raw)

(defn descriptor [raw]
  (when raw {:content (blob/blob-id raw) :size (alength ^bytes raw)}))

(defn retain! [archive path raw]
  (when raw
    (validate! path raw)
    {:content (content/transact-content! archive raw nil (constantly []))
     :size (alength ^bytes raw)}))

(defn load! [archive ref]
  (when ref
    (let [raw (content/read-by-id archive (:content ref))]
      (check (= ref (descriptor raw)) :unavailable)
      raw)))

(defn- excerpt [s]
  (if (and s (> (count s) 240)) (str (subs s 0 240) "…") s))

(defn preview [path raw]
  (let [forms (read! path raw)]
    {:total (count forms) :rows (mapv #(-> (select-keys % [:name :kind :text]) (update :text excerpt))
                                     (take 100 forms))}))

(defn review [archive {:keys [path before after]}]
  (let [report (code/diff path (load! archive before) (load! archive after) options)]
    (check (and report (empty? (:errors report))) :unavailable)
    {:office (-> (select-keys report [:moves :parts])
                 (assoc :changes (mapv #(select-keys % [:kind :name :was :before :after]) (:changes report))
                        :affected (mapv #(select-keys % [:name :text]) (:affected report))))}))

(defn- encode [file path]
  (let [out (ByteArrayOutputStream.)]
    (.write file out)
    (validate! path (.toByteArray out))))

(defn set-number [raw sheet address value]
  (check (and (string? sheet) (string? address) (re-matches #"[A-Z]{1,3}[1-9][0-9]{0,6}" address)
              (number? value) (Double/isFinite (double value))) :invalid)
  (with-open [book (XSSFWorkbook. (ByteArrayInputStream. (validate! "edit.xlsx" raw)))]
    (let [ref (CellReference. ^String address)
          cell (some-> (.getSheet book sheet) (.getRow (.getRow ref)) (.getCell (.getCol ref)))]
      (check (and cell (= CellType/NUMERIC (.getCellType cell))) :invalid)
      (.setCellValue cell (double value))
      (.setForceFormulaRecalculation book true)
      (encode book "edit.xlsx"))))

(defn replace-text [raw old replacement]
  (check (and (string? old) (not (str/blank? old)) (string? replacement)
              (<= (count replacement) 8192)) :invalid)
  (with-open [doc (XWPFDocument. (ByteArrayInputStream. (validate! "edit.docx" raw)))]
    (let [matches (for [p (.getParagraphs doc) run (.getRuns p)
                        :when (= old (.getText run 0))] run)]
      (check (= 1 (count matches)) :invalid)
      (.setText (first matches) replacement 0)
      (encode doc "edit.docx"))))
