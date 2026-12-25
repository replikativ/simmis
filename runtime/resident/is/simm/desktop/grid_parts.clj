(ns is.simm.desktop.grid-parts
  "Inserting and deleting rows and columns, and renaming and removing sheets,
   in the parts of a workbook file. Everything that names cells follows:
   formulas, tables, names, charts, comments, formatting rules and the rest.
   POI does this for formulas it knows only, and not for charts and tables."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [is.simm.desktop.package :as package]
            [is.simm.sheet.book :as book]
            [rechentafel.adjust :as adjust]
            [rechentafel.cell :as c]))

;; ------------------------------------------------- how files spell formulas

;; Excel stores functions added after 2007 with a prefix nobody types.
(def ^:private newer
  #{"XLOOKUP" "XMATCH" "LET" "LAMBDA" "MAP" "REDUCE" "SCAN" "BYROW" "BYCOL" "MAKEARRAY" "ISOMITTED"
    "SEQUENCE" "RANDARRAY" "UNIQUE" "SORTBY" "CHOOSEROWS" "CHOOSECOLS" "DROP" "TAKE" "EXPAND" "HSTACK" "VSTACK"
    "TOROW" "TOCOL" "WRAPROWS" "WRAPCOLS" "TEXTJOIN" "TEXTSPLIT" "TEXTBEFORE" "TEXTAFTER" "CONCAT" "IFS" "SWITCH"
    "MAXIFS" "MINIFS" "IFNA" "XOR" "DAYS" "ISOWEEKNUM" "FORMULATEXT" "NUMBERVALUE" "ARRAYTOTEXT" "VALUETOTEXT"
    "STDEV.S" "STDEV.P" "VAR.S" "VAR.P" "MODE.SNGL" "PERCENTILE.INC" "PERCENTILE.EXC" "QUARTILE.INC" "QUARTILE.EXC"
    "RANK.EQ" "RANK.AVG" "NORM.DIST" "NORM.INV" "NORM.S.DIST" "NORM.S.INV" "COVARIANCE.S" "COVARIANCE.P"})
(def ^:private newest #{"FILTER" "SORT"})

(defn- outside-text
  "Apply `f` to the parts of a formula that are neither text nor a quoted sheet name."
  [f formula]
  (str/join (map #(if (#{\" \'} (first %)) % (f %)) (re-seq #"\"(?:[^\"]|\"\")*\"|'(?:[^']|'')*'|[^\"']+|[\"']" formula))))

(defn stored-formula [formula]
  (outside-text (fn [s]
                  (str/replace s #"(?i)(?<![A-Z0-9_.])([A-Z][A-Z0-9.]*)(?=\()"
                               (fn [[_ n]] (let [u (str/upper-case n)]
                                             (cond (newest u) (str "_xlfn._xlws." u) (newer u) (str "_xlfn." u) :else n)))))
                formula))

(defn shown-formula [formula]
  (outside-text #(str/replace % #"(?i)_xlfn\.(?:_xlws\.)?|_xlpm\." "") formula))

(defn- tell "A stored formula after a change. What cannot be read stays." [text own change]
  (let [one (fn [text] (let [shown (shown-formula text) told (adjust/formula shown own change)] (if (= shown told) text (stored-formula told))))]
    (try (one text)
         ;; Print titles list several ranges without parentheses.
         (catch Exception _ (try (str/join "," (map one (re-seq #"(?:'(?:[^']|'')*'|[^,'])+" text))) (catch Exception _ text))))))

;; --------------------------------------------------------------------- parts

(defn- local [node] (let [n (name (:tag node))] (subs n (str/last-index-of (str ":" n) ":"))))
(defn- tagged [node like] (keyword (str (when-let [[_ p] (re-matches #"(.*:)[^:]*" (name (:tag node)))] p) like)))
(defn- children [node tag] (filter #(and (map? %) (= tag (local %))) (:content node)))
(defn- child [node tag] (first (children node tag)))
(defn- text [node] (apply str (filter string? (:content node))))
(defn- parse [parts path] (some-> (get parts path) (package/parse-xml :max-nodes 1500000)))

(defn- rewrite "The tree with `f` applied to every element, inner ones first. Nil removes one." [f node]
  (if (map? node) (f (assoc node :content (into [] (keep #(rewrite f %)) (:content node)))) node))

(defn- change-part [parts path f]
  (if-let [tree (parse parts path)]
    (let [after (f tree)] (if (= tree after) parts (assoc parts path (package/emit-xml after :trusted? true))))
    parts))

(defn- target [from to]
  (if (str/starts-with? to "/") (subs to 1)
      (loop [[s & more] (str/split to #"/") at (vec (butlast (str/split from #"/")))]
        (cond (nil? s) (str/join "/" at) (= ".." s) (recur more (pop at)) (= "." s) (recur more at) :else (recur more (conj at s))))))

(defn- rels-path [path] (str/replace path #"([^/]+)$" "_rels/$1.rels"))
(defn- relations "The parts a part refers to, {id [kind path]}." [parts path]
  (into {} (for [r (children (parse parts (rels-path path)) "Relationship") :let [{:keys [Id Type Target TargetMode]} (:attrs r)] :when (not= "External" TargetMode)]
             [Id [(peek (str/split Type #"/")) (target path Target)]])))

(def ^:private workbook "xl/workbook.xml")
(defn- sheet-parts "[name path] of every sheet." [parts]
  (let [rels (relations parts workbook)]
    (for [s (children (child (parse parts workbook) "sheets") "sheet") :let [id (some (fn [[k v]] (when (str/ends-with? (name k) ":id") v)) (:attrs s))]]
      [(:name (:attrs s)) (second (rels id))])))

(defn- drop-parts "Without some parts and everything that names them." [parts paths]
  (let [gone? (set paths) related (into {} (for [p (keys parts) :let [[_ d f] (re-matches #"(?:(.*)/)?_rels/([^/]+)\.rels" p)] :when f] [p (str (when d (str d "/")) f)]))
        parts (reduce (fn [parts [rels owner]] (change-part parts rels (partial rewrite #(when-not (and (= "Relationship" (local %)) (not= "External" (:TargetMode (:attrs %))) (gone? (target owner (:Target (:attrs %))))) %)))) parts related)
        parts (change-part parts "[Content_Types].xml" (partial rewrite #(when-not (and (= "Override" (local %)) (gone? (subs (:PartName (:attrs %)) 1))) %)))]
    (apply dissoc parts (concat paths (map rels-path paths)))))

;; ------------------------------------------------------- changing one sheet

(defn- whole-area "Also \"A:C\" and \"2:4\", which rules can cover." [ref]
  (let [ref (str/replace ref "$" "")]
    (cond (re-matches #"[A-Z]+:[A-Z]+" ref) (let [[_ a z] (book/span ref)] [0 a book/max-row z])
          (re-matches #"\d+:\d+" ref) (let [[_ a z] (book/span ref)] [a 0 z book/max-col])
          :else (book/area ref))))

(defn- shift-ref "\"A1:B2 D4\" after rows or columns moved, or nil." [ref change]
  (not-empty (str/join " " (keep #(some-> (adjust/area (whole-area %) change) (update 2 min book/max-row) (update 3 min book/max-col) book/area-text) (str/split (str/trim ref) #"\s+")))))

(defn- shift-attr [node k change] (when-let [ref (shift-ref (get-in node [:attrs k]) change)] (assoc-in node [:attrs k] ref)))

(defn- addressed "Rows and cells with their addresses, which files may leave out." [data]
  (assoc data :content
         (first (reduce (fn [[rows r] row]
                          (if-not (map? row) [rows r]
                                  (let [r (or (some-> (:r (:attrs row)) parse-long dec) (inc r))
                                        cells (first (reduce (fn [[cells k] cell]
                                                               (if-not (map? cell) [cells k]
                                                                       (let [k (if-let [a (:r (:attrs cell))] (second (book/area a)) (inc k))] [(conj cells [k cell]) k]))) [[] -1] (:content row)))]
                                    [(conj rows [r row cells]) r]))) [[] -1] (:content data)))))

(defn- shift-data [data {:keys [axis] :as change}]
  (let [row? (= :row axis) at (fn [i] (first (adjust/interval [i i] change)))]
    (assoc data :content
           (vec (for [[r row cells] (:content (addressed data)) :let [r (if row? (at r) r)] :when r]
                  (assoc row :attrs (-> (:attrs row) (dissoc :spans) (assoc :r (str (inc r))))
                         :content (vec (for [[k cell] cells :let [k (if row? k (at k))] :when k] (assoc-in cell [:attrs :r] (book/a1 r k))))))))))

(defn- unshared "Formulas shared by several cells, written out." [tree]
  (let [masters (volatile! {})]
    (rewrite (fn [node]
               (if-not (= "sheetData" (local node)) node
                       (assoc node :content
                              (vec (for [[r row cells] (:content (addressed node))]
                                     (assoc row :content
                                            (vec (for [[k cell] cells]
                                                   (update cell :content
                                                           (partial mapv (fn [f]
                                                                           (if-not (and (map? f) (= "f" (local f)) (= "shared" (:t (:attrs f)))) f
                                                                                   (let [si (:si (:attrs f)) own (not-empty (text f)) id (c/pack 0 r k)]
                                                                                     (when own (vswap! masters assoc si [id own]))
                                                                                     (let [[from master] (get @masters si) {:keys [f' v]} (when-not own (set/rename-keys (book/translate (str "=" (shown-formula master)) from id) {:f :f'}))]
                                                                                       (assoc f :attrs (dissoc (:attrs f) :t :si :ref)
                                                                                              :content [(cond own own v "#REF!" :else (stored-formula (subs f' 1)))])))))))))))))))
             tree)))

(defn- shift-filter [node {:keys [axis] :as change}]
  (when-let [after (shift-attr node :ref change)]
    (if (= :row axis) after
        (let [[_ was] (book/area (:ref (:attrs node))) [_ now] (book/area (:ref (:attrs after)))]
          (update after :content (partial into [] (keep (fn [f] (if-not (and (map? f) (= "filterColumn" (local f))) f
                                                                        (let [k (+ was (parse-long (:colId (:attrs f))))] (when-let [[k] (adjust/interval [k k] change)] (assoc-in f [:attrs :colId] (str (- k now))))))))))))))

(defn- counted [node] (when (some map? (:content node)) (cond-> node (:count (:attrs node)) (assoc-in [:attrs :count] (str (count (filter map? (:content node))))))))

(defn- shift-worksheet [{:keys [axis] :as change}]
  (partial rewrite
           (fn [node]
             (case (local node)
               "sheetData" (shift-data node change)
               ("dimension" "selection" "sortState") nil
               "col" (if (= :row axis) node
                         (let [{from :min to :max} (:attrs node)] (when-let [[a z] (adjust/interval [(dec (parse-long from)) (dec (parse-long to))] change)] (update node :attrs assoc :min (str (inc a)) :max (str (min (inc z) 16384))))))
               "mergeCell" (when-let [n (shift-attr node :ref change)] (when (str/includes? (:ref (:attrs n)) ":") n))
               "hyperlink" (shift-attr node :ref change)
               "autoFilter" (shift-filter node change)
               ("conditionalFormatting" "dataValidation" "protectedRange" "ignoredError")
               (if (:sqref (:attrs node)) (shift-attr node :sqref change)
                   ;; The newer kinds keep the cells in an element.
                   (when (or (child node "sqref") (not (#{"conditionalFormatting" "dataValidation"} (local node)))) node))
               "sqref" (when-let [ref (shift-ref (text node) change)] (assoc node :content [ref]))
               "f" (if-let [ref (:ref (:attrs node))] (assoc-in node [:attrs :ref] (or (shift-ref ref change) ref)) node)
               ("mergeCells" "hyperlinks" "dataValidations" "protectedRanges" "ignoredErrors" "conditionalFormattings" "cols") (counted node)
               ("rowBreaks" "colBreaks") (if (not= (local node) (if (= :row axis) "rowBreaks" "colBreaks")) node
                                             (counted (update node :content (partial into [] (keep (fn [b] (if-not (map? b) b (let [i (parse-long (:id (:attrs b)))] (when-let [[i] (adjust/interval [i i] change)] (assoc-in b [:attrs :id] (str i)))))))))))
               node))))

(defn- shift-table-part [change]
  (fn [tree]
    (let [columns (children (child tree "tableColumns") "tableColumn") names (mapv #(:name (:attrs %)) columns)
          table (book/shift-table {:ref (book/area (:ref (:attrs tree))) :columns names} change)
          known (zipmap names columns) next-id (volatile! (reduce max 0 (map #(parse-long (:id (:attrs %))) columns)))]
      (-> (rewrite #(case (local %) "autoFilter" (shift-filter % change) "sortState" nil
                          "tableColumns" (assoc % :attrs (assoc (:attrs %) :count (str (count (:columns table))))
                                                :content (mapv (fn [n] (or (known n) {:tag (tagged % "tableColumn") :attrs {:id (str (vswap! next-id inc)) :name n} :content []})) (:columns table)))
                          %) tree)
          (assoc-in [:attrs :ref] (book/area-text (:ref table)))))))

(defn- shift-drawing [change]
  (partial rewrite
           (fn [node]
             (if-not (#{"twoCellAnchor" "oneCellAnchor"} (local node)) node
                     (let [at (fn [end k] (some-> (child node end) (child k) text str/trim parse-long)) [r c] [(at "from" "row") (at "from" "col")] [r1 c1] [(or (at "to" "row") r) (or (at "to" "col") c)]
                           [r' _ c' _ r1' _ c1'] (book/shift-anchor [r 0 c 0 r1 0 c1 0] change)
                           put (fn [end r c] (update end :content (partial mapv #(case (when (map? %) (local %)) "row" (assoc % :content [(str r)]) "col" (assoc % :content [(str c)]) %))))]
                       (update node :content (partial mapv #(case (when (map? %) (local %)) "from" (put % r' c') "to" (put % r1' c1') %))))))))

(defn- shift-vml
  "The boxes of comments. Office writes this part in a way XML readers refuse."
  [^bytes raw {:keys [axis] :as change}]
  (let [row? (= :row axis) number (fn [shape tag] (some-> (re-find (re-pattern (str "<x:" tag ">\\s*(\\d+)\\s*</x:" tag ">")) shape) second parse-long))]
    (.getBytes ^String
               (str/replace (String. raw "UTF-8") #"(?s)<v:shape [^>]*>.*?</v:shape>"
                            (fn [shape]
                              (let [tag (if row? "Row" "Column") i (number shape tag)]
                                (if-not i shape
                                        (if-let [[i'] (adjust/interval [i i] change)]
                                          (-> shape
                                              (str/replace (re-pattern (str "<x:" tag ">\\s*\\d+\\s*</x:" tag ">")) (str "<x:" tag ">" i' "</x:" tag ">"))
                                              (str/replace #"<x:Anchor>([^<]*)</x:Anchor>"
                                                           (fn [[all ns]] (let [ns (mapv #(parse-long (str/trim %)) (str/split ns #","))]
                                                                            (if (= 8 (count ns)) (str "<x:Anchor>" (str/join ", " (reduce #(update %1 %2 + (- i' i)) ns (if row? [2 6] [0 4]))) "</x:Anchor>") all)))))
                                          "")))))
               "UTF-8")))

(defn- anchor-rules "Rules are written for the first cell they cover, which may go away." [change]
  (partial rewrite
           (fn [node]
             (if-let [ref (when (#{"conditionalFormatting" "dataValidation"} (local node)) (or (:sqref (:attrs node)) (some-> (child node "sqref") text)))]
               (let [area (whole-area (first (str/split (str/trim ref) #"\s+")))]
                 (rewrite #(if (#{"formula" "formula1" "formula2" "f"} (local %)) (update % :content (partial mapv (fn [t] (if (string? t) (try (stored-formula (book/anchored (shown-formula t) area change)) (catch Exception _ t)) t)))) %) node))
               node))))

(defn- shift-related [parts path change]
  (reduce (fn [parts [kind path]]
            (case kind
              "table" (change-part parts path (shift-table-part change))
              ("comments" "threadedComment") (change-part parts path (partial rewrite #(if (and (#{"comment" "threadedComment"} (local %)) (:ref (:attrs %))) (shift-attr % :ref change) %)))
              "vmlDrawing" (update parts path shift-vml change)
              "drawing" (change-part parts path (shift-drawing change))
              "pivotTable" (book/refuse! "This sheet has a pivot table. Change its rows and columns in Excel.")
              parts))
          parts (vals (relations parts path))))

;; --------------------------------------------------------------- the changes

(defn- tell-part "Every formula in a part after `change`." [own change]
  (partial rewrite (fn [node]
                     (case (local node)
                       ("f" "formula" "formula1" "formula2" "calculatedColumnFormula" "totalsRowFormula" "definedName")
                       (let [t (text node)] (if (str/blank? t) node (let [t' (tell t own change)] (if (= t t') node (assoc node :content [t'])))))
                       "hyperlink" (if-let [to (:location (:attrs node))] (assoc-in node [:attrs :location] (tell to own change)) node)
                       "worksheetSource" (let [{:keys [sheet ref]} (:attrs node)]
                                           (cond (not= sheet (:sheet change)) node
                                                 (= :rename (:op change)) (assoc-in node [:attrs :sheet] (:to change))
                                                 (and ref (#{:insert :delete} (:op change))) (assoc-in node [:attrs :ref] (or (shift-ref ref change) ref))
                                                 :else node))
                       node))))

(defn change
  "The parts of a workbook after a change of `rechentafel.adjust`."
  [parts {:keys [op sheet to axis at] n :count :as change}]
  (let [sheets (sheet-parts parts) path (some (fn [[name path]] (when (= name sheet) path)) sheets) shift? (#{:insert :delete} op)
        dropped (when (and (= :delete op) (= :col axis))
                  (for [[kind path] (vals (relations parts path)) :when (= "table" kind) :let [tree (parse parts path) [_ c0] (book/area (:ref (:attrs tree)))]
                        [k column] (map-indexed vector (children (child tree "tableColumns") "tableColumn")) :when (<= at (+ c0 k) (dec (+ at n)))]
                    {:op :drop-column :table (or (:displayName (:attrs tree)) (:name (:attrs tree))) :column (:name (:attrs column))}))
        tell-all (fn [parts change]
                   (let [parts (reduce (fn [parts [own path]]
                                         (reduce (fn [parts [kind path]] (cond-> parts (= "table" kind) (change-part path (tell-part own change))))
                                                 (change-part parts path (comp (tell-part own change) unshared)) (vals (relations parts path)))) parts sheets)]
                     (reduce #(change-part %1 %2 (tell-part nil change)) parts
                             (filter #(re-matches #"xl/(?:charts/chart[^/]*|charts/chartEx[^/]*|chartsheets/[^/]*|pivotCache/pivotCacheDefinition[^/]*|workbook)\.xml" %) (keys parts)))))
        parts (cond-> parts (= :delete op) (change-part path (anchor-rules change)))
        parts (reduce tell-all (tell-all parts change) dropped)
        parts (cond-> parts shift? (-> (change-part path (shift-worksheet change)) (shift-related path change)))
        parts (cond-> parts (= :rename op) (change-part workbook (partial rewrite #(if (and (= "sheet" (local %)) (= sheet (:name (:attrs %)))) (assoc-in % [:attrs :name] to) %))))]
    ;; Excel makes a new order of calculation. An old one that names missing cells is an error.
    (drop-parts parts (filter #(= "xl/calcChain.xml" %) (keys parts)))))

(defn remove-chart "Without the nth chart of a sheet." [parts sheet n]
  (let [path (some (fn [[name path]] (when (= name sheet) path)) (sheet-parts parts))
        drawing (some (fn [[kind path]] (when (= "drawing" kind) path)) (vals (relations parts path)))
        seen (volatile! -1) gone (volatile! nil)
        parts (change-part parts drawing
                           (partial rewrite (fn [node]
                                              (if-let [chart (when (#{"twoCellAnchor" "oneCellAnchor" "absoluteAnchor"} (local node)) (some #(when (and (map? %) (= "chart" (local %))) %) (tree-seq map? :content node)))]
                                                (if (= n (vswap! seen inc)) (do (vreset! gone (some (fn [[k v]] (when (str/ends-with? (name k) "id") v)) (:attrs chart))) nil) node)
                                                node))))
        chart (second (get (relations parts drawing) @gone))]
    (if chart (drop-parts parts (into [chart] (keep (fn [[kind path]] (when (#{"chartStyle" "chartColorStyle"} kind) path))) (vals (relations parts chart)))) parts)))

;; ----------------------------------------------------------- reading a chart

(def ^:private kinds {"barChart" "column" "bar3DChart" "column" "lineChart" "line" "line3DChart" "line" "pieChart" "pie" "pie3DChart" "pie" "doughnutChart" "pie" "areaChart" "area" "area3DChart" "area" "scatterChart" "scatter"})

(defn chart
  "What a chart part shows, or nil for a kind that cannot be drawn. `accents`
   are the colours of the theme."
  [^bytes raw accents]
  (let [find (fn find [node & path] (if-let [[p & more] (seq path)] (when node (apply find (child node p) more)) node)) val-of (fn [node] (:val (:attrs node)))
        tree (package/parse-xml raw) plot (find tree "chart" "plotArea")
        words (fn [node] (when node (not-empty (str/trim (str/join (map text (filter #(and (map? %) (= "t" (local %))) (tree-seq map? :content node))))))))
        ref (fn [node] (some #(find node % "f") ["strRef" "numRef" "multiLvlStrRef"]))
        color (fn [ser] (let [fill (or (find ser "spPr" "solidFill") (find ser "spPr" "ln" "solidFill"))]
                          (or (some->> (val-of (find fill "srgbClr")) str/lower-case (str "#"))
                              (when-let [[_ n] (re-matches #"accent(\d)" (or (val-of (find fill "schemeClr")) ""))] (get accents (dec (parse-long n)))))))
        groups (for [g (filter map? (:content plot)) :let [kind (kinds (local g))] :when kind
                     :let [kind (if (and (= "column" kind) (= "bar" (val-of (find g "barDir")))) "bar" kind)]]
                 [kind (val-of (find g "grouping"))
                  (for [ser (children g "ser")]
                    (cond-> {:type kind}
                      (ref (find ser "tx")) (assoc :name-ref (text (ref (find ser "tx")))) (find ser "tx" "v") (assoc :name (text (find ser "tx" "v")))
                      (ref (find ser (if (= "scatter" kind) "xVal" "cat"))) (assoc :categories (text (ref (find ser (if (= "scatter" kind) "xVal" "cat")))))
                      (ref (find ser (if (= "scatter" kind) "yVal" "val"))) (assoc :values (text (ref (find ser (if (= "scatter" kind) "yVal" "val")))))
                      (color ser) (assoc :color (color ser))))])
        series (filterv :values (mapcat #(nth % 2) groups))]
    (when (seq series)
      (cond-> {:type (ffirst groups) :series series}
        (#{"stacked" "percentStacked"} (second (first groups))) (assoc :stacked (if (= "stacked" (second (first groups))) true "percent"))
        (some #(= "doughnutChart" (local %)) (filter map? (:content plot))) (assoc :hole true)
        (words (find tree "chart" "title")) (assoc :title (words (find tree "chart" "title")))))))
