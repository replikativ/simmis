(ns is.simm.desktop.grid
  "A workbook as a grid that can be edited. `is.simm.sheet.book` says what an
   edit means. Here the outcome is written into the original file, so
   everything the edits do not touch stays."
  (:require [clojure.string :as str]
            [is.simm.desktop.grid-parts :as grid-parts]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.package :as package]
            [is.simm.sheet.book :as book]
            [is.simm.sheet.simulate :as simulate]
            [rechentafel.cell :as c])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.apache.poi.ss.usermodel BorderStyle Cell CellType DataValidationConstraint$ValidationType FillPatternType FormulaError HorizontalAlignment Row]
           [org.apache.poi.ss.util CellRangeAddress CellReference WorkbookUtil]
           [org.apache.poi.xddf.usermodel.chart AxisPosition BarDirection BarGrouping ChartTypes LegendPosition XDDFBarChartData XDDFCategoryDataSource XDDFChartData$Series XDDFDataSourcesFactory XDDFNumericalDataSource]
           [org.apache.poi.xssf.usermodel DefaultIndexedColorMap XSSFCell XSSFCellStyle XSSFChart XSSFClientAnchor XSSFColor XSSFDataValidation XSSFDrawing XSSFFont XSSFGraphicFrame
            XSSFHyperlink XSSFPicture XSSFRow XSSFShape XSSFSheet XSSFTable XSSFWorkbook]
           [org.openxmlformats.schemas.spreadsheetml.x2006.main CTAutoFilter CTCfRule CTCfvo CTColor CTConditionalFormatting CTDxf CTFilter CTFilterColumn CTTableColumn]))

(def max-edits 10000)
(def ^:private max-filled "Cells with content that a grid can show." 100000)
(def ^:private max-pictures (* 2 1024 1024))
(def ^:private max-blank 20000)

(defn- check [ok reason message]
  (when-not ok (throw (ex-info message {:reason reason}))))

(defn- open ^XSSFWorkbook [raw]
  (XSSFWorkbook. (ByteArrayInputStream. (office/validate! "workbook.xlsx" raw))))

(def ^:private error-names
  {FormulaError/NULL :null FormulaError/DIV0 :div0 FormulaError/VALUE :value FormulaError/REF :ref
   FormulaError/NAME :name FormulaError/NUM :num FormulaError/NA :na})
(def ^:private error-codes (into {} (map (fn [[k v]] [v (.getCode ^FormulaError k)])) error-names))

(defn- plain [^Cell cell type]
  (condp = type
    CellType/NUMERIC (.getNumericCellValue cell)
    CellType/STRING (.getStringCellValue cell)
    CellType/BOOLEAN (.getBooleanCellValue cell)
    CellType/ERROR {:error (get error-names (FormulaError/forInt (.getErrorCellValue cell)) :value)}
    nil))

(defn- color [^XSSFColor color]
  (when color
    (when-let [rgb (if (.isIndexed color) (DefaultIndexedColorMap/getDefaultRGB (.getIndexed color)) (.getRGBWithTint color))]
      (apply str "#" (map #(format "%02x" (bit-and 0xff %)) rgb)))))

(defn- style [^XSSFCellStyle s]
  (let [font (.getFont s) format (.getDataFormatString s)
        fill (when (= FillPatternType/SOLID_FOREGROUND (.getFillPattern s)) (color (.getFillForegroundXSSFColor s)))
        ink (color (.getXSSFColor font))
        align (condp = (.getAlignment s) HorizontalAlignment/LEFT "left" HorizontalAlignment/RIGHT "right"
                     HorizontalAlignment/CENTER "center" HorizontalAlignment/CENTER_SELECTION "center" nil)
        line #(not= BorderStyle/NONE %)]
    (cond-> {}
      (not= "General" format) (assoc :format format)
      (.getBold font) (assoc :bold true) (.getItalic font) (assoc :italic true) (.getStrikeout font) (assoc :strike true)
      (pos? (.getUnderline font)) (assoc :underline true)
      (not= 11 (.getFontHeightInPoints font)) (assoc :size (.getFontHeightInPoints font))
      (and ink (not= "#000000" ink)) (assoc :ink ink) fill (assoc :fill fill) align (assoc :align align)
      (.getWrapText s) (assoc :wrap true)
      ;; Excel puts text at the bottom of a cell unless told otherwise.
      (= org.apache.poi.ss.usermodel.VerticalAlignment/TOP (.getVerticalAlignment s)) (assoc :valign "top")
      (= org.apache.poi.ss.usermodel.VerticalAlignment/CENTER (.getVerticalAlignment s)) (assoc :valign "center")
      (line (.getBorderTop s)) (assoc :top true) (line (.getBorderBottom s)) (assoc :bottom true)
      (line (.getBorderLeft s)) (assoc :left true) (line (.getBorderRight s)) (assoc :right true))))

(defn- read-cell [^XSSFCell cell]
  (let [type (.getCellType cell) i (long (.getIndex (.getCellStyle cell)))
        array (when (.isPartOfArrayFormulaGroup cell) (.getArrayFormulaRange cell))
        anchor? (and array (= (.getRowIndex cell) (.getFirstRow array)) (= (.getColumnIndex cell) (.getFirstColumn array)))]
    (cond-> {}
      (pos? i) (assoc :s i)
      (and (= type CellType/FORMULA) (or anchor? (not array)))
      (assoc :f (str "=" (grid-parts/shown-formula (.getCellFormula cell))) :x (when (.isSetV (.getCTCell cell)) (plain cell (.getCachedFormulaResultType cell))))
      (and array (not anchor?)) (assoc :part true)
      anchor? (assoc :to [(.getLastRow array) (.getLastColumn array)] :spill (.isSetCm (.getCTCell cell)))
      (not (#{CellType/FORMULA CellType/BLANK} type)) (assoc :v (plain cell type)))))

(defn- theme-color [^XSSFWorkbook book ^CTColor ct]
  (when ct
    (let [x (XSSFColor/from ct (DefaultIndexedColorMap.))]
      (when-let [theme (.getTheme (.getStylesSource book))] (.inheritFromThemeAsRequired theme x))
      (color x))))

(defn- absolute [[r0 c0 r1 c1]] (str "$" (book/column c0) "$" (inc r0) ":$" (book/column c1) "$" (inc r1)))

(defn- cfvo [ref ^CTCfvo v]
  (let [n (.getVal v)]
    (case (str (.getType v))
      "min" (str "MIN(" ref ")") "max" (str "MAX(" ref ")") "autoMin" (str "MIN(0,MIN(" ref "))") "autoMax" (str "MAX(" ref ")")
      "percent" (str "MIN(" ref ")+(MAX(" ref ")-MIN(" ref "))*" n "/100") "percentile" (str "PERCENTILE(" ref "," n "/100)") n)))

(defn- rule
  "A formatting rule as `is.simm.sheet.rules` reads it, or nil for a kind that is not shown."
  [^XSSFWorkbook book areas ^CTCfRule r]
  (let [[r0 c0] (first areas) at (book/a1 r0 c0) ref (absolute (first areas)) [f g] (map grid-parts/shown-formula (.getFormulaList r)) kind (str (.getType r)) rank (.getRank r)
        ^CTDxf dxf (when (.isSetDxfId r) (.getDxfAt (.getStylesSource book) (int (.getDxfId r))))
        font (some-> dxf .getFont) on? (fn [xs] (and (seq xs) (.getVal ^org.openxmlformats.schemas.spreadsheetml.x2006.main.CTBooleanProperty (first xs))))
        fill (some-> dxf .getFill .getPatternFill)
        look (cond-> {}
               (and font (on? (.getBList font))) (assoc :bold true) (and font (on? (.getIList font))) (assoc :italic true) (and font (on? (.getStrikeList font))) (assoc :strike true)
               (and font (seq (.getColorList font))) (assoc :ink (theme-color book (first (.getColorList font))))
               fill (assoc :fill (theme-color book (or (.getBgColor fill) (.getFgColor fill)))))
        test (case kind
               "cellIs" (let [op (str (.getOperator r))]
                          (case op "between" (str "AND(" at ">=" f "," at "<=" g ")") "notBetween" (str "OR(" at "<" f "," at ">" g ")")
                                (when-let [sign ({"lessThan" "<" "lessThanOrEqual" "<=" "equal" "=" "notEqual" "<>" "greaterThanOrEqual" ">=" "greaterThan" ">"} op)] (str at sign (if (re-matches #"[\w.$]+|\"[^\"]*\"" f) f (str "(" f ")"))))))
               "duplicateValues" (str "AND(" at "<>\"\",COUNTIF(" ref "," at ")>1)") "uniqueValues" (str "AND(" at "<>\"\",COUNTIF(" ref "," at ")=1)")
               "top10" (let [n (if (.getPercent r) (str "MAX(1,INT(COUNT(" ref ")*" rank "/100))") (str "MIN(COUNT(" ref ")," rank ")"))]
                         (str "AND(ISNUMBER(" at ")," at (if (.getBottom r) "<=SMALL(" ">=LARGE(") ref "," n "))"))
               "aboveAverage" (str "AND(ISNUMBER(" at ")," at (if (or (not (.isSetAboveAverage r)) (.getAboveAverage r)) ">" "<") (when (.getEqualAverage r) "=") "AVERAGE(" ref "))")
               ("colorScale" "dataBar" "iconSet") nil
               f)
        base (cond-> {:areas areas} (.getStopIfTrue r) (assoc :stop true))]
    (cond (= "colorScale" kind) (let [s (.getColorScale r) colors (map #(theme-color book %) (.getColorList s))] (when (every? some? colors) (assoc base :points (mapv (fn [v c] {:formula (cfvo ref v) :color c}) (.getCfvoList s) colors))))
          (= "dataBar" kind) (let [b (.getDataBar r)] (when-let [color (theme-color book (.getColor b))] (assoc base :points (mapv (fn [v] {:formula (cfvo ref v)}) (.getCfvoList b)) :bar color)))
          (and test (seq look)) (assoc base :formula test :look (into {} (filter val) look)))))

(defn- sqref [refs] (mapv #(let [a (CellRangeAddress/valueOf (str %))] [(max 0 (.getFirstRow a)) (max 0 (.getFirstColumn a)) (if (neg? (.getLastRow a)) book/max-row (.getLastRow a)) (if (neg? (.getLastColumn a)) book/max-col (.getLastColumn a))]) refs))

(defn- read-rules [^XSSFWorkbook book ^XSSFSheet sheet]
  (->> (for [^CTConditionalFormatting cf (.getConditionalFormattingList (.getCTWorksheet sheet)) :let [areas (sqref (.getSqref cf))] ^CTCfRule r (.getCfRuleList cf)] [(.getPriority r) areas r])
       (sort-by first) (keep (fn [[_ areas r]] (try (rule book areas r) (catch Exception _ nil)))) vec))

(defn- read-choices "Cells that offer a list to choose from." [^XSSFSheet sheet]
  (vec (for [^XSSFDataValidation v (.getDataValidations sheet) :let [k (.getValidationConstraint v)] :when (= DataValidationConstraint$ValidationType/LIST (.getValidationType k))
             :let [values (some->> (.getExplicitListValues k) (mapv str)) areas (mapv (fn [^CellRangeAddress a] [(.getFirstRow a) (.getFirstColumn a) (.getLastRow a) (.getLastColumn a)]) (.getCellRangeAddresses (.getRegions v)))]]
         (if values {:areas areas :values values} {:areas areas :formula (.getFormula1 k)}))))

(defn- accents "The six colours of the theme, which charts use in turn." [^XSSFWorkbook book]
  (if-let [theme (.getTheme (.getStylesSource book))] (mapv #(color (.getThemeColor theme (int %))) (range 4 10))
          ["#4472c4" "#ed7d31" "#a5a5a5" "#ffc000" "#5b9bd5" "#70ad47"]))

(defn- drawings "Charts and pictures of a sheet, and how many drawings cannot be shown." [^XSSFWorkbook book ^XSSFSheet sheet budget]
  (let [^XSSFDrawing drawing (.getDrawingPatriarch sheet) px #(Math/round (/ (double %) 9525))
        at (fn [^XSSFShape s] (let [^XSSFClientAnchor a (.getAnchor s)] [(.getRow1 a) (px (.getDy1 a)) (.getCol1 a) (px (.getDx1 a)) (.getRow2 a) (px (.getDy2 a)) (.getCol2 a) (px (.getDx2 a))]))
        found (when drawing
                (for [^XSSFShape s (.getShapes drawing)]
                  (try
                    (cond
                      (instance? XSSFGraphicFrame s)
                      (let [part (.getRelationById drawing (second (re-find #"r:id=\"([^\"]+)\"" (str (.getCTGraphicalObjectFrame ^XSSFGraphicFrame s)))))]
                        [:chart (when (instance? XSSFChart part)
                                  (with-open [in (.getInputStream (.getPackagePart ^XSSFChart part))]
                                    (assoc (or (grid-parts/chart (.readAllBytes in) (accents book)) {:type "other" :series []}) :at (at s))))])
                      (instance? XSSFPicture s)
                      (let [data (.getPictureData ^XSSFPicture s) raw (.getData data) mime (.getMimeType data)]
                        [:picture (when (and (#{"image/png" "image/jpeg" "image/gif"} mime) (<= (vswap! budget - (alength raw)) max-pictures) (<= 0 @budget))
                                    {:at (at s) :src (str "data:" mime ";base64," (.encodeToString (java.util.Base64/getEncoder) raw))})])
                      :else [:other nil])
                    (catch Exception _ [:other nil]))))]
    ;; A chart keeps its place in the list, commands name it by that.
    {:charts (into [] (keep (fn [[k v]] (when (= :chart k) (or v {:type "other" :series []})))) found)
     :pictures (into [] (keep (fn [[k v]] (when (= :picture k) v))) found)
     :unseen (count (filter (fn [[k v]] (or (nil? v) (= "other" (:type v)))) found))}))

(defn- read-filter [^XSSFSheet sheet]
  (when-let [^CTAutoFilter f (.getAutoFilter (.getCTWorksheet sheet))]
    (when (.isSetRef f)
      (let [[_ c0 :as at] (first (sqref [(.getRef f)]))]
        {:area at
         :shown (into {} (for [^CTFilterColumn k (.getFilterColumnList f)
                               :when (or (.isSetFilters k) (.isSetCustomFilters k) (.isSetTop10 k) (.isSetDynamicFilter k) (.isSetColorFilter k))]
                           [(+ c0 (.getColId k)) (if (and (.isSetFilters k) (empty? (.getDateGroupItemList (.getFilters k))))
                                                   (cond-> (set (map #(.getVal ^CTFilter %) (.getFilterList (.getFilters k)))) (.getBlank (.getFilters k)) (conj ""))
                                                   :other)]))}))))

(defn- read-extras "Comments and links by cell." [^XSSFSheet sheet]
  (let [notes (into {} (for [[^org.apache.poi.ss.util.CellAddress a ^org.apache.poi.xssf.usermodel.XSSFComment n] (.getCellComments sheet)] [[(.getRow a) (.getColumn a)] {:note (str (.getString n))}]))]
    (reduce (fn [m ^XSSFHyperlink h] (if (re-find #"(?i)^(https?://|mailto:)" (str (.getAddress h))) (update m [(.getFirstRow h) (.getFirstColumn h)] assoc :link (.getAddress h)) m)) notes (.getHyperlinkList sheet))))

(defn- read-cells [^XSSFSheet sheet budget]
  (let [cells (for [^Row row sheet ^XSSFCell cell row :let [m (read-cell cell)] :when (seq m)] [(.getRowIndex cell) (.getColumnIndex cell) m])
        filled? (fn [[_ _ m]] (some #(contains? m %) [:f :part :to :v])) filled (filterv filled? cells)]
    (check (<= (count filled) max-filled) :limit "This workbook is too large to show as a grid.")
    (into filled (take budget (remove filled? cells)))))

(defn- read-sheet [^XSSFWorkbook book i budget pictures]
  (let [^XSSFSheet sheet (.getSheetAt book (int i)) extras (read-extras sheet)
        cells (read-cells sheet budget) seen (into #{} (map (juxt first second)) cells)
        last-col (reduce max 0 (map second cells)) own-width? #(some? (.getColumn (.getColumnHelper sheet) (long %) false))
        width (let [f (.getSheetFormatPr (.getCTWorksheet sheet))]
                ;; Excel's 8.43 characters. Apache POI takes 8 without the margin.
                (if (and f (.isSetDefaultColWidth f)) (Math/round (.getColumnWidthInPixels sheet 16383)) 64))
        pane (.getPaneInformation sheet) columns (range (min 400 (+ 2 last-col)))
        filter (read-filter sheet) [r0 _ r1] (:area filter) hidden (set (for [^Row row sheet :when (.getZeroHeight row)] (.getRowNum row)))
        filtered (if (seq (:shown filter)) (into #{} (clojure.core/filter #(< r0 % (inc r1))) hidden) #{})]
    (merge
     {:name (.getSheetName sheet)
      :hidden (or (.isSheetHidden book i) (.isSheetVeryHidden book i))
      :cells (into (mapv (fn [[r k m]] [r k (merge m (extras [r k]))]) cells) (for [[[r k] m] extras :when (not (seen [r k]))] [r k m]))
      :widths (into {} (for [col columns :when (own-width? col)] [col (if (.isColumnHidden sheet col) 0 (Math/round (.getColumnWidthInPixels sheet col)))]))
      :width width
      :column-styles (into {} (for [col columns :let [s (.getColumnStyle sheet (int col)) n (if s (long (.getIndex s)) 0)] :when (pos? n)] [col n]))
      :heights (into {} (for [^XSSFRow row sheet :let [n (.getRowNum row)] :when (and (not (filtered n)) (or (hidden n) (.getCustomHeight (.getCTRow row))))]
                          [n (if (hidden n) 0 (Math/round (* 4/3 (.getHeightInPoints row))))]))
      ;; Files written by programs often leave this out. Excel then uses 15 points.
      :height (let [h (.getDefaultRowHeightInPoints sheet)] (Math/round (* 4/3 (if (pos? h) h 15.0))))
      :merged (vec (for [^CellRangeAddress r (.getMergedRegions sheet)] [(.getFirstRow r) (.getFirstColumn r) (.getLastRow r) (.getLastColumn r)]))
      :frozen (when (and pane (.isFreezePane pane)) [(.getHorizontalSplitTopRow pane) (.getVerticalSplitLeftColumn pane)])
      :filter filter :filtered filtered :plain (not (.isDisplayGridlines sheet))
      :rules (read-rules book sheet) :choices (read-choices sheet)
      :tables (vec (for [^XSSFTable t (.getTables sheet) :when (.getArea t)
                         :let [area (.getArea t) a (.getFirstCell area) z (.getLastCell area) ct (.getCTTable t)]]
                     {:name (or (.getDisplayName ct) (.getName ct)) :ref [(.getRow a) (.getCol a) (.getRow z) (.getCol z)]
                      :columns (mapv #(.getName ^CTTableColumn %) (.getTableColumnList (.getTableColumns ct)))
                      :header-rows (if (.isSetHeaderRowCount ct) (.getHeaderRowCount ct) 1)
                      :totals-rows (if (.isSetTotalsRowCount ct) (.getTotalsRowCount ct) 0)}))}
     (drawings book sheet pictures))))

(defn- described [^XSSFWorkbook book]
  (let [n (.getNumberOfSheets book) pictures (volatile! max-pictures)]
    {:sheets (mapv #(read-sheet book % (quot max-blank n) pictures) (range n))
     :styles (mapv #(style (.getCellStyleAt book (int %))) (range (.getNumCellStyles book)))
     :accents (accents book)
     :names (vec (for [^org.apache.poi.ss.usermodel.Name nm (.getAllNames book)
                       :when (not (or (.isFunctionName nm) (.isHidden nm) (str/starts-with? (.getNameName nm) "_xlnm.")))]
                   [(.getNameName nm) (.getRefersToFormula nm)]))
     :linked (pos? (count (.getExternalLinksTable book)))}))

(defn describe
  "What the editor needs to show a workbook and calculate it."
  [raw]
  (with-open [book (open raw)] (described book)))

(defn- write-bytes [^XSSFWorkbook book]
  (let [out (ByteArrayOutputStream.)] (.write book out) (.toByteArray out)))

(defn- set-formula! [^XSSFCell cell formula]
  ;; Excel's own functions are richer than what POI can parse.
  (.setCellFormula cell "0")
  (.setStringValue (.getF (.getCTCell cell)) (grid-parts/stored-formula (str/replace formula #"^=" ""))))

(defn- rgb ^XSSFColor [hex]
  (check (re-matches #"#[0-9a-fA-F]{6}" (str hex)) :invalid (str "Not a colour: " hex ". Write it as #ffcc00."))
  (XSSFColor. (byte-array (map #(unchecked-byte (Integer/parseInt (subs hex % (+ 2 %)) 16)) [1 3 5])) nil))

(defn- set-style! "Give a cell the parts of a style that `look` names." [^XSSFWorkbook book styles ^XSSFCell cell look]
  (let [from (.getCellStyle cell) k [(.getIndex from) look] on? #(not (contains? #{nil false "" 0} %))
        make (fn []
               (let [s (doto (.createCellStyle book) (.cloneStyleFrom from)) old (.getFont from) line #(if (on? %) BorderStyle/THIN BorderStyle/NONE)]
                 (when (some #(contains? look %) [:bold :italic :underline :strike :size :ink])
                   (let [font (.createFont book)]
                     (.set (.getCTFont font) (.getCTFont old))
                     (doseq [[k v] look]
                       (case k :bold (.setBold font (on? v)) :italic (.setItalic font (on? v)) :strike (.setStrikeout font (on? v))
                             :underline (.setUnderline font (byte (if (on? v) 1 0)))
                             :size (.setFontHeightInPoints font (short (if (on? v) v 11)))
                             :ink (if (on? v) (.setColor font (rgb v)) (do (while (pos? (.sizeOfColorArray (.getCTFont font))) (.removeColor (.getCTFont font) 0))))
                             nil))
                     (.setFont s font)))
                 (doseq [[k v] look]
                   (case k
                     :format (.setDataFormat ^XSSFCellStyle s (.getFormat (.createDataFormat book) (str (if (on? v) v "General"))))
                     :fill (if (on? v) (do (.setFillForegroundColor s (rgb v)) (.setFillPattern s FillPatternType/SOLID_FOREGROUND)) (.setFillPattern s FillPatternType/NO_FILL))
                     :align (.setAlignment s (case v "left" HorizontalAlignment/LEFT "right" HorizontalAlignment/RIGHT "center" HorizontalAlignment/CENTER HorizontalAlignment/GENERAL))
                     :valign (.setVerticalAlignment s (case v "top" org.apache.poi.ss.usermodel.VerticalAlignment/TOP "center" org.apache.poi.ss.usermodel.VerticalAlignment/CENTER org.apache.poi.ss.usermodel.VerticalAlignment/BOTTOM))
                     :wrap (.setWrapText s (on? v))
                     :top (.setBorderTop s (line v)) :bottom (.setBorderBottom s (line v)) :left (.setBorderLeft s (line v)) :right (.setBorderRight s (line v))
                     nil))
                 s))]
    (when-not (@styles k) (swap! styles assoc k (make)))
    (.setCellStyle cell (@styles k))))

(defn- write-cells! "Write the cells that are not in the file as they are in the book." [^XSSFWorkbook file now]
  (let [styles (atom {})
        there (into {} (for [i (range (.getNumberOfSheets file)) :let [sheet (.getSheetAt file (int i))] ^Row row sheet ^XSSFCell cell row] [(c/pack i (.getRowIndex cell) (.getColumnIndex cell)) (read-cell cell)]))]
    (doseq [[id {:keys [f v s look part to] :as cell}] (sort-by key (:cells now)) :when (not (or part to))
            :let [old (there id) moved? (not= (book/content cell) (book/content old)) restyled? (not= (or s 0) (:s old 0))]
            :when (or moved? restyled? look)]
      (let [^XSSFSheet sheet (.getSheetAt file (int (c/sheet id))) r (c/row id) row (or (.getRow sheet r) (.createRow sheet r))
            target (or (.getCell row (c/col id)) (.createCell row (c/col id)))]
        (when moved?
          (.setBlank target)
          (cond f (set-formula! target f) (map? v) (.setCellErrorValue target (byte (get error-codes (:error v) 15)))
                (string? v) (.setCellValue target ^String v) (boolean? v) (.setCellValue target (boolean v)) (number? v) (.setCellValue target (double v))))
        (when restyled? (.setCellStyle target (.getCellStyleAt file (int (or s 0)))))
        (when look (set-style! file styles target look))))))

(defn- write-filter! [^XSSFSheet sheet {:keys [filter filtered]} old]
  (let [ws (.getCTWorksheet sheet)]
    (if-not filter
      (when (.isSetAutoFilter ws)
        (.unsetAutoFilter ws)
        (doseq [n (.getNames (.getWorkbook sheet) "_xlnm._FilterDatabase") :when (= (.getSheetIndex ^org.apache.poi.ss.usermodel.Name n) (.getSheetIndex (.getWorkbook sheet) sheet))] (.removeName (.getWorkbook sheet) n)))
      (let [[r0 c0 r1 c1] (:area filter) _ (when (not= (:area filter) (:area (:filter old))) (when (.isSetAutoFilter ws) (.unsetAutoFilter ws)) (.setAutoFilter sheet (CellRangeAddress. r0 r1 c0 c1)))
            f (.getAutoFilter ws)]
        (doseq [i (reverse (range (.sizeOfFilterColumnArray f))) :let [k (+ c0 (.getColId (.getFilterColumnArray f i)))] :when (not= :other (get (:shown filter) k))] (.removeFilterColumn f i))
        (doseq [[k values] (sort-by key (:shown filter)) :when (coll? values)]
          (let [column (.addNewFilterColumn f) filters (.addNewFilters column)]
            (.setColId column (- k c0))
            (when (values "") (.setBlank filters true))
            (doseq [v (sort (disj values ""))] (.setVal (.addNewFilter filters) v))))))
    (doseq [r (into (set (:filtered old)) filtered) :let [hide? (contains? filtered r) row (or (.getRow sheet (int r)) (when hide? (.createRow sheet (int r))))] :when row]
      (.setZeroHeight ^Row row (boolean hide?)))))

(defn- write-sheet! [^XSSFWorkbook file i {:keys [widths heights merged frozen] :as sheet} old]
  (let [^XSSFSheet s (.getSheetAt file (int i)) spans (fn [now was default] (for [k (into (set (keys now)) (keys was)) :let [n (get now k default)] :when (not= n (get was k default))] [k n]))]
    (doseq [[k px] (spans widths (:widths old) (:width old))]
      (.setColumnHidden s (int k) (zero? px))
      (when (pos? px) (.setColumnWidth s (int k) (int (min 65280 (Math/round (* 256 (/ (double px) org.apache.poi.util.Units/DEFAULT_CHARACTER_WIDTH))))))))
    (doseq [[r px] (spans heights (:heights old) nil) :let [^XSSFRow row (or (.getRow s (int r)) (.createRow s (int r)))]]
      (.setZeroHeight row (= 0 px))
      (cond (nil? px) (.setHeight row (short -1)) (pos? px) (.setHeightInPoints row (float (* 3/4 px)))))
    (when (not= (set merged) (set (:merged old)))
      (.removeMergedRegions s (vec (range (.getNumMergedRegions s))))
      (doseq [[r0 c0 r1 c1] merged] (.addMergedRegionUnsafe s (CellRangeAddress. r0 r1 c0 c1))))
    (when (not= frozen (:frozen old)) (let [[r k] (or frozen [0 0])] (.createFreezePane s (int k) (int r))))
    (when (or (not= (:filter sheet) (:filter old)) (not= (:filtered sheet) (:filtered old))) (write-filter! s sheet old))))

(defn- data-of [now ref numbers?]
  (let [ids (book/reference now ref nil)]
    (check (seq ids) :invalid (str "A chart cannot show " ref ". Name the sheet and the cells."))
    (check (<= 1 (count ids) 10000) :limit "A chart shows up to 10,000 values in a series.")
    (if numbers? (XDDFDataSourcesFactory/fromArray ^"[Ljava.lang.Number;" (into-array Number (map #(let [v (book/value now %)] (when (= :num (:t v)) (double (:v v)))) ids)) ^String ref)
        (XDDFDataSourcesFactory/fromArray ^"[Ljava.lang.String;" (into-array String (map #(book/shown now %) ids)) ^String ref))))

(defn- write-chart! [^XSSFWorkbook file now i {:keys [type series title at]}]
  (let [^XSSFSheet sheet (.getSheetAt file (int i)) [r0 _ c0 _ r1 _ c1] at drawing (.createDrawingPatriarch sheet)
        chart (.createChart drawing (.createAnchor drawing 0 0 0 0 (int c0) (int r0) (int c1) (int r1)))
        scatter? (= "scatter" type) pie? (= "pie" type)
        x (when-not pie? (if scatter? (.createValueAxis chart AxisPosition/BOTTOM) (.createCategoryAxis chart (if (= "bar" type) AxisPosition/LEFT AxisPosition/BOTTOM))))
        y (when-not pie? (.createValueAxis chart (if (= "bar" type) AxisPosition/BOTTOM AxisPosition/LEFT)))
        data (.createData chart (case type ("column" "bar") ChartTypes/BAR "line" ChartTypes/LINE "area" ChartTypes/AREA "pie" ChartTypes/PIE "scatter" ChartTypes/SCATTER) x y)]
    (when (and x y) (.setCrosses ^org.apache.poi.xddf.usermodel.chart.XDDFValueAxis y org.apache.poi.xddf.usermodel.chart.AxisCrosses/AUTO_ZERO)
          (when-not scatter? (.setCrossBetween ^org.apache.poi.xddf.usermodel.chart.XDDFValueAxis y org.apache.poi.xddf.usermodel.chart.AxisCrossBetween/BETWEEN)))
    (when (instance? XDDFBarChartData data)
      (doto ^XDDFBarChartData data (.setBarDirection (if (= "bar" type) BarDirection/BAR BarDirection/COL)) (.setBarGrouping BarGrouping/CLUSTERED) (.setGapWidth (int 80))))
    (when-not pie? (.setVaryColors data false))
    (doseq [[n {:keys [name-ref name categories values]}] (map-indexed vector series)]
      (let [^XDDFNumericalDataSource ys (data-of now values true)
            xs (cond categories (data-of now categories scatter?)
                     scatter? (XDDFDataSourcesFactory/fromArray ^"[Ljava.lang.Number;" (into-array Number (map double (range 1 (inc (.getPointCount ys))))))
                     :else (XDDFDataSourcesFactory/fromArray ^"[Ljava.lang.String;" (into-array String (map str (range 1 (inc (.getPointCount ys)))))))
            ^XDDFChartData$Series s (.addSeries data xs ys)]
        (if name-ref (let [^org.apache.poi.xddf.usermodel.chart.XDDFDataSource d (data-of now name-ref false)] (.setTitle s (str (.getPointAt d 0)) (CellReference. ^String name-ref)))
            (.setTitle s ^String (or name (str "Series " (inc n))) nil))))
    (.plot chart data)
    (if (str/blank? title) (.setAutoTitleDeleted chart true) (doto chart (.setTitleText title) (.setTitleOverlay false)))
    (when (or pie? (< 1 (count series))) (.setPosition (.getOrAddLegend chart) LegendPosition/BOTTOM))))

(defn- close? [a b]
  (or (= a b) (and (= :num (:t a) (:t b)) (let [x (double (:v a)) y (double (:v b))] (<= (abs (- x y)) (* 1e-12 (max (abs x) (abs y))))))))

(defn- store-results!
  "Keep the results of formulas in the file, for programs that only read them.
   Excel calculates again when it opens the file."
  [^XSSFWorkbook file now]
  (doseq [i (range (.getNumberOfSheets file)) ^Row row (.getSheetAt file (int i)) ^XSSFCell cell row
          :when (= CellType/FORMULA (.getCellType cell))
          :let [id (c/pack i (.getRowIndex cell) (.getColumnIndex cell)) v (book/value now id) was (:was (get (:cells now) id))]
          ;; A result that did not change stays as Excel stored it.
          :when (not (and was (close? v was)))]
    (case (:t v)
      :num (.setCellValue cell (double (:v v)))
      :str (.setCellValue cell ^String (:v v))
      :bool (.setCellValue cell (boolean (:v v)))
      :err (.setCellErrorValue cell (byte (get error-codes (:v v) 15)))
      (.setCellValue cell 0.0))))

(defn- in-file [raw f] (with-open [file (XSSFWorkbook. (ByteArrayInputStream. raw))] (f file) (write-bytes file)))
(defn- in-parts [raw f] (package/write-parts (f (package/read-parts raw))))

(defn- structure
  "The file after a command that changes more than the content of a sheet.
   What remains is written at the end from the finished book."
  [raw {:keys [sheet add rename remove position insert delete remove-chart]}]
  (let [index (fn [^XSSFWorkbook file] (.getSheetIndex file ^String sheet))
        moved (fn [op text] (let [[axis a z] (book/span text)] (in-parts raw #(grid-parts/change % {:op op :axis axis :sheet sheet :at a :count (- (inc z) a)}))))]
    (cond
      add (in-file raw (fn [^XSSFWorkbook file]
                         (check (= sheet (WorkbookUtil/createSafeSheetName sheet)) :invalid (str "Cannot add a sheet named " sheet)) (.createSheet file ^String sheet)))
      rename (in-parts raw #(grid-parts/change % {:op :rename :sheet sheet :to rename}))
      remove (in-file (in-parts raw #(grid-parts/change % {:op :remove :sheet sheet}))
                      (fn [^XSSFWorkbook file] (let [i (index file)] (.removeSheetAt file i)
                                                 (when (.isSheetHidden file (.getActiveSheetIndex file)) (.setActiveSheet file (first (clojure.core/remove #(.isSheetHidden file (int %)) (range (.getNumberOfSheets file)))))))))
      position (in-file raw (fn [^XSSFWorkbook file] (.setSheetOrder file ^String sheet (int position))))
      insert (moved :insert insert)
      delete (moved :delete delete)
      remove-chart (in-parts raw #(grid-parts/remove-chart % sheet remove-chart))
      :else raw)))

(defn- restructure "All of these in turn. Charts made in between are not in the file yet." [raw commands sheets]
  (first (reduce (fn [[raw charts] {:keys [sheet add rename remove-chart] :as command}]
                   (cond
                     (and remove-chart (<= (get charts sheet 0) remove-chart)) [raw charts]
                     remove-chart [(structure raw command) (update charts sheet dec)]
                     :else [(structure raw command) (cond-> charts rename (-> (dissoc sheet) (assoc rename (get charts sheet 0))) add (assoc sheet 0))]))
                 [raw (into {} (map (juxt :name (comp count :charts))) sheets)] commands)))

(defn edit
  "The file after `commands`, which `is.simm.sheet.book` lists. Throws with a
   message when one cannot be done, and then nothing changes."
  [raw commands]
  (check (and (sequential? commands) (<= 1 (count commands) max-edits) (every? map? commands)) :limit (str "Give 1 to " max-edits " edits"))
  (let [start (book/book (describe raw))
        start (update start :cells (fn [cells] (reduce-kv (fn [m id cell] (if (or (:part cell) (some? (:x cell))) (assoc m id (assoc cell :was (book/value start id))) m)) cells cells)))
        start (-> (assoc start :mark (:cells start)) (update :sheets (partial mapv (fn [s] (update s :charts (partial mapv #(assoc % :kept true)))))))
        now (book/perform start commands)
        draft (restructure raw (remove :cell (book/edits now)) (:sheets start))
        result (in-file draft
                        (fn [^XSSFWorkbook file]
                          (let [there (described file)]
                            (write-cells! file now)
                            (doseq [[i sheet old] (map vector (range) (:sheets now) (:sheets there))]
                              (write-sheet! file i sheet old)
                              (doseq [chart (:charts sheet) :when (not (:kept chart))] (write-chart! file now i chart))))
                          (store-results! file now)
                          (.setForceFormulaRecalculation file true)))]
    (office/validate! "workbook.xlsx" result)))

(def ^:private max-runs 20000)
(defn- simulated [raw {:keys [runs] :or {runs 5000} :as options}]
  (check (and (int? runs) (<= 1 runs max-runs)) :limit (str "Do 1 to " max-runs " runs"))
  (let [now (simulate/listed (book/book (describe raw)) options) lines (vec (simulate/plan now)) problem (first (filter :problem lines))]
    (check (nil? problem) :invalid (str (:what problem) ": " (:problem problem)))
    (check (= #{:uncertain :result} (set (map :kind lines))) :invalid "Name at least one uncertain cell and one result")
    [now (simulate/report lines (simulate/runs now lines 1 0 runs))]))

(defn simulate
  "What the results of a workbook become when uncertain numbers vary, without
   changing the file. `options` are {:uncertain [{:sheet :cell :low :high}]
   :results [{:sheet :cell}] :runs 5000}, added to what the sheet Simulation lists."
  [raw options]
  (mapv (fn [{:keys [what plan runs failed from to tenth middle ninetieth below causes]}]
          {:result what :plan plan :runs runs :failed failed :lowest from :tenth tenth :middle middle :ninetieth ninetieth :highest to
           :below-zero (some-> below double) :depends-on (mapv (fn [{:keys [what pull]}] {:what what :pull (double pull)}) causes)})
        (second (simulated raw options))))

(defn with-simulation "The file with the list and the spread of its results in the sheet Simulation." [raw options]
  (let [[now results] (simulated raw options)] (edit raw (book/edits (simulate/keep-results now results)))))

(defn create
  "A new workbook with the named sheets, ready for `edit`."
  [sheets]
  (check (and (sequential? sheets) (<= 1 (count sheets) 100) (every? string? sheets) (apply distinct? sheets)) :invalid "Name 1 to 100 different sheets")
  (with-open [book (XSSFWorkbook.)]
    (doseq [sheet sheets]
      (check (= sheet (WorkbookUtil/createSafeSheetName sheet)) :invalid (str "Cannot add a sheet named " sheet))
      (.createSheet book ^String sheet))
    (write-bytes book)))
