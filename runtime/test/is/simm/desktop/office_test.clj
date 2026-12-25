(ns is.simm.desktop.office-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [datahike.api :as d]
            [geschichte.code :as code]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.package :as package]
            [is.simm.desktop.sheet :as sheet]
            [is.simm.desktop.memory-query :as memory-query]
            [sci.core :as sci]
            [is.simm.desktop.office :as office])
  (:import [java.io ByteArrayOutputStream]
           [org.apache.poi.xssf.usermodel XSSFWorkbook]
           [org.apache.poi.xwpf.usermodel XWPFDocument]))

(defn workbook []
  (with-open [book (XSSFWorkbook.)]
    (let [sheet (.createSheet book "Budget")
          out (ByteArrayOutputStream.)]
      (.setCellValue (.createCell (.createRow sheet 0) 1) 0.19)
      (.setCellFormula (.createCell (.createRow sheet 4) 1) "B1*100")
      (.write book out)
      (.toByteArray out))))

(defn document []
  (with-open [doc (XWPFDocument.)]
    (let [out (ByteArrayOutputStream.)]
      (.setText (.createRun (.createParagraph doc)) "Old plan")
      (.write doc out)
      (.toByteArray out))))

(defn upload [conn path raw]
  {:command (str (random-uuid)) :basis (files/head conn) :path path
   :base64 (.encodeToString (java.util.Base64/getEncoder) raw)})

(defn dependencies [db]
  (d/q '[:find ?input ?value ?formula
         :where [?file :code.file/path "Budget.xlsx"]
                [?file :code.file/forms ?cell]
                [?cell :code.form/name ?input]
                [?cell :code.form/text ?value]
                [?cell :code.form/defines ?key]
                [?file :code.file/forms ?other]
                [?other :code.form/uses ?key]
                [?other :code.form/name ?formula]] db))

(deftest semantic-publication
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "office-test-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [file "Plan.docx"
                original (document)
                edit (office/replace-text original "Old plan" "New plan")
                save #(files/save! conn "owner" %)
                request (upload conn file original)
                receipt (save request)
                revision (get-in receipt [:receipt :revision])
                read-text (fn [r] (get-in (files/browse conn {:path file :revision r})
                                          [:document :office :rows 0 :text]))]
            (is (= "Old plan" (read-text revision)))
            (is (= receipt (save request)))
            (is (thrown? Exception (save (assoc request :base64 "AAAA"))))
            (is (thrown? Exception (save (upload conn file (workbook)))))
            (is (thrown? Exception (save (upload conn file (byte-array (inc office/max-bytes))))))
            (is (thrown? Exception (save (assoc (dissoc request :base64) :command (str (random-uuid)) :text "invalid"))))
            (is (= revision (files/head conn)))
            (is (thrown? Exception (office/set-number (workbook) "Budget" "B5" 1)))
            (is (thrown? Exception (office/replace-text original "Missing" "Other")))
            (save (upload conn file edit))
            (is (= "New plan" (read-text (files/head conn))))
            (is (= "Old plan" (read-text revision)))
            (is (nil? (files/source conn file revision)))
            (is (= (files/head conn)
                   (str (get-in (d/entity @conn [:code.ref/name "refs/heads/main"])
                                [:code.ref/commit :geschichte.commit/id])))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest failed-index-never-publishes
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "office-fault-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [file "Budget.xlsx"
                cmd (upload conn file (workbook))
                save #(files/save! conn "owner" cmd)]
            (with-redefs [code/commit-tx (constantly nil)]
              (is (thrown? clojure.lang.ExceptionInfo (save))))
            (is (= "empty" (files/head conn)))
            (is (empty? (dependencies @conn)))
            (is (not (files/receipt conn "owner" (:command cmd))))
            (is (:receipt (save)))
            (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (dependencies @conn)))
            (let [snapshot @conn
                  head (files/head conn)
                  archive (files/download conn {:path file})]
              (is (= (:base64 cmd) (:base64 archive)))
              (is (not (contains? (files/document conn {:path file}) :base64)))
              (is (thrown? clojure.lang.ExceptionInfo
                           (files/save! conn "owner" (assoc cmd :command (str (random-uuid))))))
              (is (= head (files/head conn)))
              (is (= (d/commit-id snapshot) (d/commit-id @conn)))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest another-reader-version-reads-the-memory-again
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "office-readers-" (make-array java.nio.file.attribute.FileAttribute 0)))
        save! (fn [conn path] (files/save! conn "owner" (upload conn path (workbook))))]
    (try
      (files/with-store root c/memory #(save! % "Budget.xlsx"))
      (with-redefs [office/options (update-in office/options [:readers 0 :version] inc)]
        (files/with-store root c/memory
          (fn [conn]
            (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (dependencies @conn)))
            (is (:receipt (save! conn "Other.xlsx")))
            (is (= ["Budget.xlsx" "Other.xlsx"] (mapv :path (:files (files/tree conn))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest memory-file-transfers
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "transfer-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [save #(files/save! conn "owner" %)
                cmd (assoc (upload conn "Note.md" (.getBytes "# Heading" "UTF-8")) :create-only true)
                result (save cmd)
                revision (get-in result [:receipt :revision])
                reason #(try (save %) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))]
            (is (= result (save cmd)))
            (is (= "# Heading" (:text (files/document conn {:path "Note.md"}))))
            (is (= :conflict (reason (assoc cmd :basis revision :command (str (random-uuid))))))
            (is (= :invalid (reason (upload conn "Bad:name.md" (byte-array [-1])))))
            (is (= :invalid (reason (assoc (upload conn "Bad.txt" (byte-array 1)) :text "also text"))))
            (is (= :limit (reason {:command (str (random-uuid)) :basis revision :path "Big.txt"
                                   :text (apply str (repeat (inc files/max-text-bytes) "a"))})))
            (is (= :limit (reason (upload conn "Big.pdf" (byte-array (inc files/max-bytes))))))
            (is (= :limit (reason (upload conn "Big.docx" (byte-array (inc office/max-bytes))))))
            (is (= revision (files/head conn)))
            (is (:receipt (save (upload conn "Note.md" (.getBytes "Changed" "UTF-8")))))
            (is (= (:base64 cmd) (:base64 (files/download conn {:path "Note.md" :revision revision}))))
            (let [pdf (upload conn "File.pdf" (byte-array [-1 0 5]))]
              (is (:receipt (save pdf)))
              (is (:binary (files/document conn {:path "File.pdf"})))
              (is (= (:base64 pdf) (:base64 (files/download conn {:path "File.pdf"}))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest workbook-study
  (let [raw (workbook)
        result (sheet/analyze raw {:ranges ["Budget!B5"] :inputs {"Budget!B1" 0.21}})]
    (is (= ["Budget"] (:sheets result)) result)
    (is (= ["Budget!B1"] (get-in result [:cells 1 :inputs])))
    (is (= ["Budget!B5"] (get-in result [:cells 0 :dependents])))
    (is (= [19.0 21.0] (mapv #(get-in result [:changes 1 % :v]) [:before :after])))
    (is (= :invalid-request (:error (sheet/analyze raw {:inputs {"B1" "formula"}}))))
    (is (= "0.19" (get-in (office/inspect "Budget.xlsx" raw) [:entries 0 :text])))))

(deftest workbook-forks
  (let [parent (sci/init {})
        raw (workbook)
        scenario (fn [ctx n]
                   (sci/eval-string* ctx
                     (str "(get-in (office/analyze wb {:inputs {\"B1\" " n
                          "} :ranges [\"B5\"]}) [:cells 1 :value :v])")))]
    (try
      (memory-query/inject! parent nil)
      (sci/add-namespace! parent 'fixture {'bytes (fn [] raw)})
      (sci/eval-string* parent "(require '[simmis.office :as office]) (def wb (office/workbook (fixture/bytes)))")
      (let [child (sci/fork parent)]
        (try
          (is (identical? (sci/eval-string* parent "wb") (sci/eval-string* child "wb")))
          (is (= 21.0 (scenario child 0.21)))
          (is (= 32.0 (scenario parent 0.32)))
          (is (= 19.0 (sci/eval-string* child "(get-in (office/analyze wb {:ranges [\"B5\"]}) [:cells 0 :value :v])")))
          (finally (sci/retire! child))))
      (is (= 18.0 (scenario parent 0.18)))
      (finally (sci/retire! parent)))))

(defn- packed [parts]
  (package/write-parts (into {} (map (fn [[k v]] [k (.getBytes ^String v "UTF-8")])) parts)))

(defn- odf [kind body]
  (packed {"mimetype" (str "application/vnd.oasis.opendocument." kind)
           "META-INF/manifest.xml" "<manifest/>"
           "content.xml" (str "<office:document-content xmlns:office='o' xmlns:draw='d' xmlns:table='t' xmlns:text='tx'>"
                              "<office:body>" body "</office:body></office:document-content>")
           "Pictures/source.png" "untouched"}))

(defn- slides []
  (packed {"ppt/presentation.xml" "<p:presentation xmlns:p='p' xmlns:r='http://schemas.openxmlformats.org/officeDocument/2006/relationships'><p:sldIdLst><p:sldId id='256' r:id='rId1'/></p:sldIdLst></p:presentation>"
           "ppt/_rels/presentation.xml.rels" "<Relationships><Relationship Id='rId1' Target='slides/slide1.xml'/></Relationships>"
           "ppt/slides/slide1.xml" "<p:sld xmlns:p='p' xmlns:a='a'><a:p><a:r><a:t>Old plan</a:t></a:r></a:p></p:sld>"}))

(defn documents []
  [["Brief.docx" (document)]
                      ["Slides.pptx" (slides)]
                      ["Brief.odt" (odf "text" "<text:p>Old plan</text:p>")]
                      ["Slides.odp" (odf "presentation" "<draw:page draw:name='One'><text:p>Old plan</text:p></draw:page>")]
                      ["Data.ods" (odf "spreadsheet" "<table:table table:name='Main'><table:table-row><table:table-cell office:value-type='string'><text:p>Old plan</text:p></table:table-cell></table:table-row></table:table>")]])

(deftest structural-edits
  (doseq [[path raw] (documents)]
    (let [row (first (package/runs raw))
          edited (package/correct raw row "New plan")
          parts (package/read-parts edited)]
      (is (= "Old plan" (:text row)) path)
      (is (= "New plan" (:text (first (package/runs edited)))) path)
      (is (= "New plan" (get-in (office/inspect path edited) [:entries 0 :text])) path)
      (is (thrown? Exception (package/correct edited row "stale")))
      (doseq [[part bytes] (dissoc (package/read-parts raw) (:part row))]
        (is (java.util.Arrays/equals ^bytes bytes ^bytes (parts part)) part)))))

(deftest correction-receipts
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "correct-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [save #(files/save! conn "owner" %)
                file "Plan.docx"
                _ (save (upload conn file (document)))
                row (get-in (files/document conn {:path file}) [:office :runs 0])
                cmd {:basis (files/head conn) :command (str (random-uuid)) :path file
                     :correction (assoc row :replacement "Revised")}
                receipt (save cmd)]
            (is (= receipt (save cmd)))
            (is (= "Revised" (get-in (files/document conn {:path file}) [:office :runs 0 :text])))
            (is (thrown? Exception (save (assoc-in cmd [:correction :replacement] "Other"))))
            (is (thrown? Exception (save (assoc cmd :command (str (random-uuid)))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))
