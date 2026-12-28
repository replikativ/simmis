(ns is.simm.desktop.legacy-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.grid :as grid]
            [is.simm.desktop.legacy :as legacy]
            [is.simm.desktop.office :as office])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.nio ByteBuffer ByteOrder]
           [org.apache.poi.poifs.filesystem POIFSFileSystem]
           [org.apache.poi.xssf.usermodel XSSFWorkbook XSSFWorkbookType]))

(defn- joined ^bytes [parts] (let [out (ByteArrayOutputStream.)] (doseq [^bytes p parts] (.write out p 0 (alength p))) (.toByteArray out)))
(defn- little [size n] (let [b (.order (ByteBuffer/allocate 4) ByteOrder/LITTLE_ENDIAN)] (.putInt b (int n)) (byte-array (take size (.array b)))))

(defn- packed
  "The compression of macros, [MS-OVBA] 2.4.1, without any repetition: full chunks as they are,
   and of the last one eight literal bytes after each zero."
  ^bytes [^bytes raw]
  (joined (cons (byte-array [1])
                (for [chunk (partition-all 4096 raw)
                      :let [body (mapcat #(cons 0 %) (partition-all 8 chunk))]]
                  (if (= 4096 (count chunk)) (joined [(little 2 0x3fff) (byte-array chunk)])
                      (joined [(little 2 (bit-or 0xb000 (- (+ 2 (count body)) 3))) (byte-array body)]))))))

(defn- project
  "A project as Office writes it, with what a reader needs."
  [modules & {:keys [at times] :or {at ["VBA"] times 1}}]
  (let [record (fn [id ^bytes data] (joined [(little 2 id) (little 4 (alength data)) data]))
        directory (joined (concat [(record 0x0001 (little 4 1)) (record 0x0003 (little 2 1252))
                                   ;; the size of the version is written as four, and six bytes follow
                                   (little 2 0x0009) (little 4 4) (byte-array 6)]
                                  (mapcat (fn [[name _]] [(record 0x0019 (.getBytes ^String name "windows-1252")) (record 0x0047 (.getBytes ^String name "UTF-16LE"))
                                                          (record 0x0032 (.getBytes ^String name "UTF-16LE")) (record 0x0031 (little 4 5))]) (apply concat (repeat times modules)))
                                  [(record 0x0010 (byte-array 0))]))]
    (with-open [file (POIFSFileSystem.)]
      (let [vba (reduce #(.createDirectory %1 %2) (.getRoot file) at)
            put (fn [name ^bytes raw] (.createDocument vba name (ByteArrayInputStream. raw)))]
        (put "dir" (packed directory)) (put "_VBA_PROJECT" (byte-array 8))
        (doseq [[name ^String text] modules] (put name (joined [(byte-array 5) (packed (.getBytes text "windows-1252"))]))))
      (let [out (ByteArrayOutputStream.)] (.writeFilesystem file out) (.toByteArray out)))))

(def ^:private report "Attribute VB_Name = \"Module1\"\r\nSub Report()\r\n  Range(\"A1\") = \"Übersicht\"\r\nEnd Sub\r\n")
(def ^:private shown "Sub Report()\n  Range(\"A1\") = \"Übersicht\"\nEnd Sub")

(defn- workbook [^bytes macros]
  (with-open [book (XSSFWorkbook. XSSFWorkbookType/XLSM)]
    (.setCellValue (.createCell (.createRow (.createSheet book "Orders") 0) 0) 5.0)
    (.setVBAProject book (ByteArrayInputStream. macros))
    (let [out (ByteArrayOutputStream.)] (.write book out) (.toByteArray out))))

(deftest macros-are-read-and-stay
  (let [raw (workbook (project {"Module1" report "ThisWorkbook" "Attribute VB_Name = \"ThisWorkbook\"\r\n"}))]
    (is (= [{:name "Module1" :text shown}] (legacy/macros raw)) "without modules that say nothing")
    (is (= [{:name "Module1" :text shown}] (legacy/macros (grid/edit raw [{:sheet "Orders" :cell "A1" :number 7}]))) "an edit keeps them")
    (is (= [{:name "Module1" :text shown}] (:macros (office/preview "Orders.xlsm" raw))))
    (testing "what changes in them is part of the review"
      (is (= [{:kind :macro :name "Macro Module1" :before shown :after (str/replace shown "Übersicht" "Orders")}]
             (filter #(= :macro (:kind %)) (get-in (office/compare-files "Orders.xlsm" raw (workbook (project {"Module1" (str/replace report "Übersicht" "Orders")}))) [:office :changes])))))
    (testing "also far down in long code, and in what cannot be read"
      (let [long-one (fn [end] (workbook (project {"M" (str (str/join "\n" (repeat 5000 "x = 1")) "\n" end)})))
            changes (fn [before after] (filter #(= :macro (:kind %)) (get-in (office/compare-files "Orders.xlsm" before after) [:office :changes])))]
        (is (= ["Macro M"] (map :name (changes (long-one "a = 1") (long-one "a = 2")))))
        (is (> 21000 (count (:after (first (changes (long-one "a = 1") (long-one "a = 2")))))))
        (is (empty? (changes (long-one "a = 1") (long-one "a = 1"))))
        (is (= ["Macro unreadable"] (map :name (changes (workbook (byte-array 600)) (workbook (byte-array 601))))))))
    (testing "files of older Office"
      (is (= [{:name "Module1" :text shown}] (legacy/macros (project {"Module1" report} :at ["_VBA_PROJECT_CUR" "VBA"])))))
    (testing "long code, over several chunks"
      (let [long-code (str/join "\n" (map #(str "x = " %) (range 5000)))]
        (is (= long-code (:text (first (legacy/macros (project {"M" long-code}))))))))))

(defn- reason [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest files-that-want-too-much
  (is (= [] (legacy/macros (grid/create ["Sheet1"]))))
  (is (= :invalid (reason #(legacy/macros (.getBytes "no file of Office")))))
  (is (= :invalid (reason #(legacy/macros "text"))))
  (let [raw (project {"Module1" report}) size (alength raw)]
    (testing "a broken file is refused, whatever is wrong with it"
      (doseq [n (range 0 size 97) :let [bad (aclone raw)]]
        (aset-byte bad n (unchecked-byte (bit-xor 0x5a (aget bad n))))
        (is (contains? #{nil :invalid :limit} (reason #(legacy/macros bad))) n))))
  (testing "one module, named very often"
    (is (= :limit (reason #(legacy/macros (project {"M" (str/join "\n" (repeat 9000 "x = 1"))} :times 2000))))))
  (testing "a few bytes that stand for very many"
    ;; One literal, then a copy of 4095 bytes, in each chunk of five bytes.
    (let [chunk (byte-array [0x03 0xb0 0x02 0x41 0xfc 0x0f]) bomb (joined (cons (byte-array [1]) (repeat 20000 chunk)))
          file (with-open [f (POIFSFileSystem.)]
                 (let [vba (.createDirectory (.getRoot f) "VBA")]
                   (.createDocument vba "dir" (ByteArrayInputStream. bomb)) (.createDocument vba "_VBA_PROJECT" (ByteArrayInputStream. (byte-array 8))))
                 (let [out (ByteArrayOutputStream.)] (.writeFilesystem f out) (.toByteArray out)))]
      (is (= :limit (reason #(legacy/macros file)))))))

(deftest text-from-windows
  (is (= {:text "Straße = 5 €\r\n" :encoding "Windows-1252"} (legacy/text (.getBytes "Straße = 5 €\r\n" "windows-1252"))))
  (doseq [[charset mark] {"UTF-16LE" [0xff 0xfe] "UTF-16BE" [0xfe 0xff]}]
    (is (= {:text "Dim größe" :encoding "UTF-16"} (legacy/text (joined [(byte-array (map unchecked-byte mark)) (.getBytes "Dim größe" ^String charset)])))))
  (is (every? nil? (map legacy/text [nil "text" (byte-array 0) (byte-array [127 69 76 70 0 1]) (byte-array [65 -127 66]) (byte-array [-1 -2 65])])))
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "legacy-" (make-array java.nio.file.attribute.FileAttribute 0))) raw (.getBytes "MsgBox \"Grüße\"" "windows-1252")]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (files/save! conn "owner" {:command (str (random-uuid)) :basis (files/head conn) :path "hello.vbs" :base64 (.encodeToString (java.util.Base64/getEncoder) raw)})
          (is (= {:binary true :legacy {:text "MsgBox \"Grüße\"" :encoding "Windows-1252"}} (select-keys (files/document conn {:path "hello.vbs"}) [:binary :text :legacy])))
          (is (= (vec raw) (vec (.decode (java.util.Base64/getDecoder) ^String (:base64 (files/download conn {:path "hello.vbs"}))))) "the file stays as it is")))
      (finally (doseq [file (reverse (file-seq root))] (clojure.java.io/delete-file file true))))))
