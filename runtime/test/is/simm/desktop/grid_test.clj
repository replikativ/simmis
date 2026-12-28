(ns is.simm.desktop.grid-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.grid :as grid]
            [is.simm.desktop.package :as package]
            [is.simm.sheet.book :as book]
            [rechentafel.cell :as c])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.apache.poi.ss.usermodel ComparisonOperator FillPatternType IndexedColors]
           [org.apache.poi.ss.util CellRangeAddress]
           [org.apache.poi.xddf.usermodel.chart AxisPosition ChartTypes XDDFDataSourcesFactory]
           [org.apache.poi.xssf.usermodel XSSFWorkbook]))

(defn- bytes-of [^XSSFWorkbook book]
  (let [out (ByteArrayOutputStream.)] (.write book out) (.toByteArray out)))

(defn formatted
  "A budget with what people put into real files: colours, widths, a chart,
   conditional formatting, a comment, a name and frozen rows."
  []
  (with-open [book (XSSFWorkbook.)]
    (let [sheet (.createSheet book "Budget") other (.createSheet book "Summary 2027")
          put (fn [s r c v] (let [cell (.createCell (or (.getRow s r) (.createRow s r)) c)]
                              (if (and (string? v) (= \= (first v))) (.setCellFormula cell (subs v 1)) (if (string? v) (.setCellValue cell ^String v) (.setCellValue cell (double v)))) cell))
          money (doto (.createCellStyle book) (.setDataFormat (.getFormat (.createDataFormat book) "#,##0.00"))
                  (.setFillForegroundColor (.getIndex IndexedColors/YELLOW)) (.setFillPattern FillPatternType/SOLID_FOREGROUND))]
      (doseq [[r row] (map-indexed vector [["Item" "Amount"] ["Rent" 1200] ["Power" 80.5] ["Total" "=SUM(B2:B3)"]]) [c v] (map-indexed vector row)]
        (put sheet r c v))
      (.setCellStyle (.getCell (.getRow sheet 1) 1) money)
      (put other 0 0 "=Budget!B4*2")
      (.setColumnWidth sheet 0 (* 30 256)) (.createFreezePane sheet 0 1)
      (.addMergedRegion sheet (CellRangeAddress. 6 6 0 1))
      (doto (.createName book) (.setNameName "Rent") (.setRefersToFormula "Budget!$B$2"))
      (let [cf (.getSheetConditionalFormatting sheet) rule (.createConditionalFormattingRule cf ComparisonOperator/GT "1000" nil)]
        (.setFontStyle (.createFontFormatting rule) false true)
        (.addConditionalFormatting cf (into-array [(CellRangeAddress/valueOf "B2:B4")]) rule))
      (let [helper (.getCreationHelper book) drawing (.createDrawingPatriarch sheet)
            note (.createCellComment drawing (.createClientAnchor helper))
            chart (.createChart drawing (.createAnchor drawing 0 0 0 0 3 0 8 10))
            x (.createCategoryAxis chart AxisPosition/BOTTOM) y (.createValueAxis chart AxisPosition/LEFT)
            data (.createData chart ChartTypes/BAR x y)]
        (.setString note (.createRichTextString helper "Ask the landlord"))
        (.setCellComment (.getCell (.getRow sheet 1) 1) note)
        (.addSeries data (XDDFDataSourcesFactory/fromStringCellRange sheet (CellRangeAddress/valueOf "A2:A3"))
                    (XDDFDataSourcesFactory/fromNumericCellRange sheet (CellRangeAddress/valueOf "B2:B3")))
        (.plot chart data))
      (.evaluateAll (.createFormulaEvaluator (.getCreationHelper book)))
      (bytes-of book))))

(defn- cell-at [raw sheet r c]
  (some (fn [[r' c' m]] (when (= [r c] [r' c']) m)) (:cells (some #(when (= sheet (:name %)) %) (:sheets (grid/describe raw))))))

(deftest a-workbook-is-described
  (let [{:keys [sheets styles names]} (grid/describe (formatted)) budget (first sheets)]
    (is (= ["Budget" "Summary 2027"] (map :name sheets)))
    (is (= {:f "=SUM(B2:B3)" :x 1280.5} (cell-at (formatted) "Budget" 3 1)))
    (is (= {:format "#,##0.00" :fill "#ffff00"} (styles (:s (cell-at (formatted) "Budget" 1 1)))))
    (is (= [1 0] (:frozen budget)))
    (is (= [[6 0 6 1]] (:merged budget)))
    (is (= [["Rent" "Budget!$B$2"]] names))
    (is (= ["bar"] (map :type (:charts budget))))
    (is (= {:values "Budget!$B$2:$B$3" :categories "Budget!$A$2:$A$3"} (select-keys (first (:series (first (:charts budget)))) [:values :categories])))
    (is (= [{:areas [[1 1 3 1]] :formula "B2>1000"}] (map #(dissoc % :look) (:rules budget))))))

(deftest an-edit-changes-only-what-it-names
  (let [raw (formatted)
        edited (grid/edit raw [{:sheet "Budget" :cell "B2" :number 1300}])
        [old new] (map package/read-parts [raw edited])
        changed (set (keep (fn [[k v]] (when-not (java.util.Arrays/equals ^bytes v ^bytes (get new k (byte-array 0))) k)) old))]
    (testing "results that depend on it are stored, on other sheets too"
      (is (= 1380.5 (:x (cell-at edited "Budget" 3 1))))
      (is (= 2761.0 (:x (cell-at edited "Summary 2027" 0 0)))))
    (testing "no part of the file is lost, and the chart, comment and styles are the same bytes"
      (is (= (set (keys old)) (set (keys new))))
      (is (empty? (filter #(re-find #"chart|drawing|comment|theme" %) changed)) (pr-str changed)))
    (testing "formats, widths, frozen rows and conditional formatting stay"
      (let [part #(package/xml % "xl/worksheets/sheet1.xml")
            keep-tags (fn [raw] (filter #(#{:cols :sheetViews :conditionalFormatting :mergeCells :legacyDrawing :drawing} (:tag %)) (:content (part raw))))]
        (is (= (keep-tags raw) (keep-tags edited)))
        (is (= (map :s [(cell-at raw "Budget" 1 1)]) (map :s [(cell-at edited "Budget" 1 1)])))))))

(deftest every-kind-of-edit
  (let [edited (grid/edit (formatted)
                          [{:sheet "Plan" :add true}
                           {:sheet "Plan" :cell "A1" :text "=not a formula"}
                           {:sheet "Plan" :cell "A2" :number 0.25 :style {:format "0.0%"}}
                           {:sheet "Plan" :cell "A3" :logical true}
                           {:sheet "Plan" :cell "AA40" :formula "=XLOOKUP(\"Power\",Budget!A2:A3,Budget!B2:B3)"}
                           {:sheet "Budget" :cell "A2" :clear true}
                           {:sheet "Budget" :cell "B3" :formula "=Rent/0"}])
        at (partial cell-at edited "Plan")]
    (is (= {:v "=not a formula"} (at 0 0)))
    (is (= 0.25 (:v (at 1 0))))
    (is (= "0.0%" (:format ((:styles (grid/describe edited)) (:s (at 1 0))))))
    (is (= {:v true} (at 2 0)))
    (is (= "=XLOOKUP(\"Power\",Budget!A2:A3,Budget!B2:B3)" (:f (at 39 26))))
    (is (re-find #"_xlfn\.XLOOKUP" (String. ^bytes (get (package/read-parts edited) "xl/worksheets/sheet3.xml") "UTF-8")))
    (is (nil? (cell-at edited "Budget" 1 0)))
    (is (= {:error :div0} (:x (cell-at edited "Budget" 2 1)) (:x (cell-at edited "Budget" 3 1)) (:x (at 39 26))))))

(deftest edits-that-are-refused
  (doseq [edit [{:sheet "Missing" :cell "A1" :number 1} {:sheet "Budget" :cell "A0" :number 1} {:sheet "Budget" :cell "XFE1" :number 1}
                {:sheet "Budget" :cell "A1" :formula "=SUM("} {:sheet "Budget" :cell "A1" :number 1 :text "x"}
                {:sheet "Budget" :add true} {:sheet "a/b" :add true} {:sheet "Budget" :cell "A1" :number ##Inf}]]
    (is (thrown? clojure.lang.ExceptionInfo (grid/edit (formatted) [edit])) (pr-str edit)))
  (is (thrown? clojure.lang.ExceptionInfo (grid/edit (formatted) []))))

(defn- minimal
  "The least a program has to write: no styles, no default sizes, text in the cells."
  []
  (let [head "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" pkg "http://schemas.openxmlformats.org/package/2006/" office "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        main "application/vnd.openxmlformats-officedocument.spreadsheetml." out (ByteArrayOutputStream.)]
    (with-open [zip (java.util.zip.ZipOutputStream. out)]
      (doseq [[path text] [["[Content_Types].xml" (str "<Types xmlns=\"" pkg "content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"" main "sheet.main+xml\"/><Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"" main "worksheet+xml\"/></Types>")]
                           ["_rels/.rels" (str "<Relationships xmlns=\"" pkg "relationships\"><Relationship Id=\"rId1\" Type=\"" office "/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>")]
                           ["xl/workbook.xml" (str "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"" office "\"><sheets><sheet name=\"Fees\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>")]
                           ["xl/_rels/workbook.xml.rels" (str "<Relationships xmlns=\"" pkg "relationships\"><Relationship Id=\"rId1\" Type=\"" office "/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>")]
                           ["xl/worksheets/sheet1.xml" "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData><row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>Hours</t></is></c><c r=\"B1\"><v>2.5</v></c><c r=\"C1\"><f>B1*320</f><v>800</v></c></row></sheetData></worksheet>"]]]
        (.putNextEntry zip (java.util.zip.ZipEntry. ^String path)) (.write zip (.getBytes (str head text) "UTF-8")) (.closeEntry zip)))
    (.toByteArray out)))

(deftest a-minimal-file-can-be-shown-and-edited
  (let [raw (minimal) {[{:keys [height width]}] :sheets} (grid/describe raw)
        edited (grid/edit raw [{:sheet "Fees" :cell "B1" :number 3 :style {:format "0.00"}}])]
    (is (= 20 height)) (is (pos? width))
    (is (= {:v "Hours"} (cell-at raw "Fees" 0 0) (cell-at edited "Fees" 0 0)))
    (is (= 960.0 (:x (cell-at edited "Fees" 0 2))))))

(deftest a-new-workbook
  (let [raw (grid/edit (grid/create ["Invoices"]) [{:sheet "Invoices" :cell "A1" :number 2} {:sheet "Invoices" :cell "A2" :formula "=A1*21"}])]
    (is (= 42.0 (:x (cell-at raw "Invoices" 1 0))))))

(deftest an-array-formula-stays-whole
  (let [raw (with-open [book (XSSFWorkbook.)]
              (let [sheet (.createSheet book "S")]
                (doseq [r (range 3)] (.setCellValue (.createCell (.createRow sheet r) 0) (double (inc r))))
                (.setArrayFormula sheet "A1:A3*10" (CellRangeAddress/valueOf "B1:B3"))
                (bytes-of book)))
        edited (grid/edit raw [{:sheet "S" :cell "A2" :number 7}])]
    (is (= {:f "=A1:A3*10" :to [2 1] :spill false} (dissoc (cell-at raw "S" 0 1) :x)))
    (is (:part (cell-at raw "S" 1 1)))
    (is (thrown? clojure.lang.ExceptionInfo (grid/edit raw [{:sheet "S" :cell "B2" :number 1}])))
    (with-open [book (XSSFWorkbook. (ByteArrayInputStream. edited))]
      (is (= 70.0 (.getNumericCellValue (.getCell (.getRow (.getSheetAt book 0) 1) 1)))))))

(defn everything
  "The budget again, with a table, a list to choose from, a link, a filter and
   names of cells, on several sheets."
  []
  (with-open [book (XSSFWorkbook. (ByteArrayInputStream. (formatted)))]
    (let [budget (.getSheet book "Budget") sales (.createSheet book "Sales data") helper (.getCreationHelper book)
          put (fn [s r c v] (let [cell (.createCell (or (.getRow s r) (.createRow s r)) c)] (if (string? v) (.setCellValue cell ^String v) (.setCellValue cell (double v))) cell))]
      (doseq [[r row] (map-indexed vector [["Region" "Amount" "Rate"] ["North" 10 0.1] ["South" 20 0.2] ["West" 30 0.3]]) [c v] (map-indexed vector row)] (put sales r c v))
      (doto (.createTable sales (org.apache.poi.ss.util.AreaReference. "A1:C4" org.apache.poi.ss.SpreadsheetVersion/EXCEL2007)) (.setName "Sales") (.setDisplayName "Sales"))
      (let [v (.getDataValidationHelper budget)]
        (.addValidationData budget (.createValidation v (.createExplicitListConstraint v (into-array ["Rent" "Power"])) (org.apache.poi.ss.util.CellRangeAddressList. 1 2 0 0))))
      (let [link (.createHyperlink helper org.apache.poi.common.usermodel.HyperlinkType/URL)] (.setAddress link "https://example.org/") (.setHyperlink (put budget 5 3 "Terms") link))
      (.setPrintArea book 0 "$A$1:$D$6") (.setRepeatingRows budget (CellRangeAddress/valueOf "1:1"))
      (put budget 0 2 "Total sales")
      (bytes-of book))))

(defn- with-formulas [raw] (grid/edit raw [{:sheet "Budget" :cell "C2" :formula "=SUM(Sales[Amount])"} {:sheet "Budget" :cell "C3" :formula "='Sales data'!B3*Rent"} {:sheet "Summary 2027" :cell "A2" :formula "=XLOOKUP(\"West\",'Sales data'!A2:A4,'Sales data'!B2:B4)"}]))

(defn- same-book?
  "The file has what the commands made of the book, the way the browser sees it."
  [raw commands]
  (let [now (book/perform (book/book (grid/describe raw)) commands) file (book/book (grid/describe (grid/edit raw commands)))
        cells (fn [b] (into {} (for [[id cell] (:cells b) :let [m (merge (select-keys cell [:f :v :to :part :note :link]) {:shown (book/shown b id)} (when-let [s (not-empty (book/style-of b cell))] {:style s}))] :when (not= m {:shown ""})] [(str (:name (nth (:sheets b) (c/sheet id))) "!" (c/->a1 id)) m])))
        sheets (fn [b] (mapv (fn [s] (-> (select-keys s [:name :merged :tables :frozen :filter :filtered :rules :choices :heights])
                                         (update :filter identity) (update :frozen identity) (update :filtered set) (update :merged set)
                                         (assoc :charts (mapv (fn [c] {:type (:type c) :at (take-nth 2 (:at c)) :series (mapv #(select-keys % [:name-ref :categories :values]) (:series c))}) (:charts s))))) (:sheets b)))]
    (is (= (cells now) (cells file)) (pr-str commands))
    (is (= (sheets now) (sheets file)) (pr-str commands))
    (is (= (:names now) (:names file)))
    file))

(defn- text-of [raw part] (String. ^bytes (get (package/read-parts raw) part) "UTF-8"))

(deftest the-file-and-the-browser-agree
  (let [raw (with-formulas (everything))]
    (doseq [commands [[{:sheet "Budget" :insert "3:4"}] [{:sheet "Budget" :insert "1:1"}] [{:sheet "Budget" :insert "B:C"}] [{:sheet "Budget" :delete "2:2"}] [{:sheet "Budget" :delete "A:A"}]
                      [{:sheet "Sales data" :insert "B:B"}] [{:sheet "Sales data" :delete "B:B"}] [{:sheet "Sales data" :insert "3:3"} {:sheet "Sales data" :cell "A3" :text "East"} {:sheet "Sales data" :cell "B3" :number 5}]
                      [{:sheet "Sales data" :rename "All sales"}] [{:sheet "Sales data" :remove true}] [{:sheet "Budget" :position 2}] [{:sheet "Sales data" :cell "B1" :text "Euro"}]
                      [{:sheet "Budget" :cell "A1:B1" :style {:bold true :fill "#ffeecc" :ink "#aa0000" :align "center" :valign "top" :bottom true :size 14}} {:sheet "Budget" :cell "B2" :style {:fill "" :format "0%"}}]
                      [{:sheet "Budget" :merge "A9:C10"} {:sheet "Budget" :unmerge "A7"} {:sheet "Budget" :freeze "B3"} {:sheet "Budget" :size "2:3" :pixels 40} {:sheet "Budget" :size "5:5" :pixels 0}]
                      [{:sheet "Budget" :freeze "A1"} {:sheet "Budget" :remove-chart 0}]
                      [{:sheet "Summary 2027" :chart "line" :data "A1:A2"} {:sheet "Summary 2027" :insert "1:2"} {:sheet "Budget" :chart "pie" :data "A1:B3" :title "Costs" :at "F2"} {:sheet "Budget" :remove-chart 0}]
                      [{:sheet "Budget" :filter "A1:B4" :column "A" :values ["Rent" "Total"]}] [{:sheet "Budget" :filter "A1:B4" :column "A" :values ["Rent"]} {:sheet "Budget" :insert "2:2"} {:sheet "Budget" :unfilter true}]
                      [{:sheet "Sales data" :sort "A2:C4" :by "B" :descending true}]
                      [{:sheet "New" :add true} {:sheet "New" :cell "A1:A5" :formula "=ROW()*2"} {:sheet "New" :insert "2:3"} {:sheet "New" :rename "Newer"} {:sheet "Newer" :position 0} {:sheet "Newer" :delete "1:1"} {:sheet "Summary 2027" :remove true}]]]
      (same-book? raw commands))))

(deftest inserting-moves-everything-in-the-file
  (let [raw (with-formulas (everything)) edited (grid/edit raw [{:sheet "Budget" :insert "2:3"}]) sheet (text-of edited "xl/worksheets/sheet1.xml")
        part (fn [re] (text-of edited (first (filter #(re-find re %) (keys (package/read-parts edited))))))]
    (is (re-find #"conditionalFormatting sqref=\"B4:B6\"" sheet))
    (is (re-find #"sqref=\"A4:A5\"" sheet) "the list to choose from")
    (is (re-find #"hyperlink ref=\"D8\"" sheet))
    (is (re-find #"ref=\"B4\"" (part #"comments")))
    (is (re-find #"Budget!\$B\$4:\$B\$5" (part #"charts/chart")))
    (is (re-find #"Row>3</" (part #"vmlDrawing")) "the box of the comment")
    (is (re-find #"Budget!\$A\$1:\$D\$8" (text-of edited "xl/workbook.xml")) "the print area")
    (is (re-find #"Budget!\$1:\$1" (text-of edited "xl/workbook.xml")) "the repeated heading")
    (is (= 1380.5 (:x (cell-at (grid/edit edited [{:sheet "Budget" :cell "B4" :number 1300}]) "Budget" 5 1))))))

(deftest a-table-keeps-its-columns
  (let [edited (grid/edit (with-formulas (everything)) [{:sheet "Sales data" :insert "B:B"} {:sheet "Sales data" :cell "B1" :text "City"}])
        table (package/xml edited "xl/tables/table1.xml")]
    (is (= "A1:D4" (:ref (:attrs table))))
    (is (= ["Region" "City" "Amount" "Rate"] (map (comp :name :attrs) (:content (some #(when (= :tableColumns (:tag %)) %) (:content table))))))
    (is (= 60.0 (:x (cell-at edited "Budget" 1 2))))))

(deftest changes-that-would-break-something
  (doseq [raw [(everything)]
          command [{:sheet "Sales data" :delete "1:1"} {:sheet "Sales data" :delete "2:4"} {:sheet "Sales data" :cell "A1" :clear true} {:sheet "Sales data" :cell "A1" :text "Amount"}
                   {:sheet "Sales data" :merge "A1:B2"} {:sheet "Budget" :rename "Sales data"} {:sheet "Budget" :rename "a/b"} {:sheet "Budget" :chart "radar" :data "A1:B3"} {:sheet "Budget" :insert "0:3"} {:sheet "Budget" :nonsense 1}]]
    (is (thrown? clojure.lang.ExceptionInfo (grid/edit raw [command])) (pr-str command))))

(deftest a-new-chart-has-its-values
  (let [edited (grid/edit (everything) [{:sheet "Sales data" :chart "column" :data "A1:B4" :title "Sales"}])
        chart (text-of edited (last (sort (filter #(re-find #"charts/chart" %) (keys (package/read-parts edited))))))]
    (is (re-find #"<c:f>'Sales data'!\$B\$2:\$B\$4</c:f>" chart))
    (is (re-find #"<c:v>30(\.0)?</c:v>" chart)) (is (re-find #"West" chart)) (is (re-find #">Sales<" chart))))

(deftest a-large-sheet
  (let [raw (with-open [book (XSSFWorkbook.)]
              (let [sheet (.createSheet book "Data")]
                (doseq [r (range 1000)] (let [row (.createRow sheet r)] (.setCellValue (.createCell row 0) (double r)) (.setCellFormula (.createCell row 1) (str "A" (inc r) "*2"))))
                (bytes-of book)))
        edited (grid/edit raw [{:sheet "Data" :insert "10:12"} {:sheet "Data" :cell "A1" :number 21}])]
    (is (= {:f "=A1003*2" :x 1998.0} (cell-at edited "Data" 1002 1)))
    (is (= 42.0 (:x (cell-at edited "Data" 0 1))))))
