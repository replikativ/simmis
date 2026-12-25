(ns is.simm.desktop.sheet-session-test
  "The editor's own calculation against what the server writes and Apache POI reads."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.grid :as grid]
            [is.simm.sheet.book :as b]
            [is.simm.sheet.session :as m]
            [rechentafel.address :as addr]
            [rechentafel.cell :as c])
  (:import [java.io ByteArrayInputStream]
           [org.apache.poi.xssf.usermodel XSSFWorkbook]))

(defn- formatted []
  (grid/edit (grid/create ["Budget" "Summary 2027"])
             [{:sheet "Budget" :cell "A1" :text "Item"} {:sheet "Budget" :cell "A2" :text "Rent"} {:sheet "Budget" :cell "B2" :number 1200 :style {:format "#,##0.00"}}
              {:sheet "Budget" :cell "A3" :text "Power"} {:sheet "Budget" :cell "B3" :number 80.5} {:sheet "Budget" :cell "B4" :formula "=SUM(B2:B3)"}
              {:sheet "Summary 2027" :cell "A1" :formula "=Budget!B4*2"}]))

(defn- id [ref] (let [{:keys [row col]} (addr/parse-a1 ref)] (c/pack 0 row col)))
(defn- typing [session & more]
  (reduce (fn [s [ref text]] (m/change s {(id ref) (b/entered text (b/format-of (:now s) (get-in s [:now :cells (id ref)])))})) session (partition 2 more)))
(defn- see [session ref] (b/shown (:now session) (id ref)))
(defn- open [raw] (m/start (grid/describe raw) "r1"))
(defn- restyle [s refs style] (m/change s (into {} (map #(vector (id %) (assoc (b/content (get-in s [:now :cells (id %)])) :look style))) refs)))
(defn- blank [] (open (grid/create ["Sheet1"])))

(deftest typing-into-cells
  (let [s (typing (blank) "A1" "1,200.50" "A2" "25%" "A3" "2026-12-24" "A4" "$5" "A5" "'007" "A6" "=A1*A2" "A7" "true" "A8" "31 Feb 2026" "A9" "24 Dec 2026" "B1" ".5" "B2" "1-2" "B3" "-3e2")]
    (is (= ["1,200.50" "25%" "2026-12-24" "$5" "007" "300.125" "TRUE" "31 Feb 2026" "24 Dec 2026" "0.5" "1-2" "-300"]
           (map #(see s %) ["A1" "A2" "A3" "A4" "A5" "A6" "A7" "A8" "A9" "B1" "B2" "B3"])))
    (testing "opening a cell and leaving it again changes nothing"
      (is (identical? (:now s) (:now (apply typing s (mapcat (fn [r] [r (b/typed (:now s) (id r))]) ["A1" "A2" "A3" "A4" "A5" "A6" "A7" "A8" "A9" "B1" "B2" "B3" "C9"]))))))))

(deftest undo-and-edits
  (let [s (open (formatted)) t (typing s "B2" "1300" "C9" "note")]
    (is (= ["1,200.00" "1280.5"] (map #(see s %) ["B2" "B4"])))
    (is (= ["1,300.00" "1380.5"] (map #(see t %) ["B2" "B4"])))
    (is (= [{:sheet "Budget" :cell "B2" :number 1300.0} {:sheet "Budget" :cell "C9" :text "note"}] (m/edits t)))
    (is (empty? (m/edits (m/undo (m/undo t)))))
    (is (= (m/edits t) (m/edits (m/redo (m/redo (m/undo (m/undo t)))))))
    (is (empty? (m/edits (typing t "B2" "1200" "C9" ""))) "typing the old values back leaves nothing to save")
    (is (empty? (:differs s)))))

(deftest the-file-has-what-the-editor-showed
  (let [s (-> (open (formatted)) (typing "A6" "Share" "B6" "=B2/B4" "C1" "10" "C2" "20" "B3" "=ROUND(C2*4.1,1)")
              (restyle ["B6"] {:format "0.0%"}) (m/fill [0 2 1 2] true 7) m/add-sheet)
        s (m/change s {(c/pack 2 0 0) {:f "=SUM(Budget!C1:C8)"}})
        again (open (grid/edit (formatted) (m/edits s)))]
    (is (= "80" (see s "C8")))
    (is (empty? (:differs again)) "the stored results are the ones calculated here")
    (is (= "360" (b/shown (:now again) (c/pack 2 0 0))))
    (doseq [at (keys (:cells (:now s)))] (is (= (b/shown (:now s) at) (b/shown (:now again) at)) (c/->a1 at)))
    (testing "and Apache POI calculates the same"
      (with-open [book (XSSFWorkbook. (ByteArrayInputStream. (grid/edit (formatted) (m/edits s))))]
        (let [ev (.createFormulaEvaluator (.getCreationHelper book)) at (fn [sheet r k] (.getNumberValue (.evaluate ev (.getCell (.getRow (.getSheetAt book sheet) r) k))))]
          (is (= 360.0 (at 2 0 0)))
          (is (== (:v (b/value (:now s) (id "B6"))) (at 0 5 1))))))))

(deftest copying-and-filling
  (let [s (typing (blank) "A1" "1" "A2" "2" "A3" "3" "B1" "=A1*$A$3" "C1" "Q")]
    (is (= {:f "=A2*$A$3" :look {}} (m/copied s (id "B1") (id "B2") nil)))
    (is (= {:v {:error :ref} :look {}} (m/copied (typing s "B2" "=A1") (id "B2") (id "B1") nil)))
    (is (= ["3" "6" "9"] (map #(see (m/fill s [0 1 0 1] true 2) %) ["B1" "B2" "B3"])))
    (is (= ["4" "5" "Q" "Q"] (map #(see (m/fill (m/fill s [0 0 2 0] true 4) [0 2 0 2] true 2) %) ["A4" "A5" "C2" "C3"])))
    (is (= [["a" "b\tc"] ["say \"hi\"" ""]] (m/from-text (m/to-text [["a" "b\tc"] ["say \"hi\"" ""]]))))
    (is (= [["1" "2"] ["3" "4"]] (m/from-text "1\t2\r\n3\t4\r\n")))
    (is (= {:sum 6.0 :count 3 :average 2.0} (m/summary (assoc s :anchor [0 0] :cursor [1048575 0]))))))

(deftest continuing-on-a-newer-file
  (let [raw (formatted) mine (m/add-sheet (typing (open raw) "B2" "1300" "D1" "mine"))
        mine (m/change mine {(c/pack 2 0 0) {:v 5.0}})
        other (grid/describe (grid/edit raw [{:sheet "Budget" :cell "B3" :number 90} {:sheet "Budget" :cell "D1" :text "theirs"}]))
        s (m/rebase mine other "r2")]
    (is (= ["r2" 1] ((juxt :revision :clashes) s)))
    (is (= "1390" (see s "B4")))
    (is (= (m/edits mine) (m/edits s)))))

(deftest unfinished-formulas
  (is (b/problem {:f "=SUM("}))
  (is (nil? (b/problem {:f "=SUM(A1)"}))))

(deftest colours-of-number-formats
  (let [f "#,##0;[Red]-#,##0" s (-> (typing (blank) "A1" "-1200" "A2" "5") (restyle ["A1" "A2"] {:format f}))]
    (is (= ["-1,200" "5"] (map #(see s %) ["A1" "A2"])))
    (is (= ["#c62828" nil] (map #(b/ink f (b/value (:now s) (id %))) ["A1" "A2"])))))


(deftest times
  (let [s (typing (blank) "A1" "7:30" "A2" "26:15" "A3" "=A1+A2")]
    (is (= ["7:30" "26:15"] (map #(see s %) ["A1" "A2"]) (map #(b/typed (:now s) (id %)) ["A1" "A2"])))
    (is (= "33:45" (see (restyle s ["A3"] {:format "[h]:mm"}) "A3")))))

(deftest moving-cells
  (let [s (m/move-cells (typing (blank) "A1" "5" "A2" "=A1*2" "B1" "=SUM(A1:A2)" "D1" "x") [0 0 0 0] [0 3])]
    (is (= ["" "10" "5"] (map #(see s %) ["A1" "A2" "D1"])))
    (is (= ["=D1*2" "=SUM(A1:A2)"] (map #(get-in s [:now :cells (id %) :f]) ["A2" "B1"])))))

(deftest changing-the-structure
  (let [s (-> (typing (blank) "A1" "Item" "B1" "Cost" "A2" "Rent" "B2" "5" "A3" "Power" "B3" "9" "B4" "=SUM(B2:B3)")
              (m/command {:insert "3:3"}) (m/command {:rename "Costs"}))]
    (is (= "=SUM(B2:B4)" (get-in s [:now :cells (id "B5") :f])))
    (is (= [{:insert "3:3" :sheet "Sheet1"} {:rename "Costs" :sheet "Sheet1"}] (take-last 2 (m/edits s))))
    (is (= "9" (see (m/undo (m/undo s)) "B3")))
    (is (:problem (m/command s {:rename "a/b"})))
    (is (:problem (m/command s {:remove true})) "the last sheet stays")
    (is (= (:now s) (:now (m/command s {:rename "a/b"}))))
    (is (= [0 0 3 1] (m/block (m/command s {:delete "3:3"}) [1 1])))))

(deftest finding-and-replacing
  (let [s (typing (blank) "A1" "North 1" "B3" "north" "C1" "=\"x\"&A1")]
    (is (= 3 (:count (m/find-next s "NORTH" false))))
    (is (= [0 2] (:anchor (:session (m/find-next s "north" false)))))
    (is (= ["South 1" "South"] (map #(see (m/replace-text s [(id "A1") (id "B3")] "north" "South") %) ["A1" "B3"])))))
