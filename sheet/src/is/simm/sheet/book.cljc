(ns is.simm.sheet.book
  "A workbook as a value, and the commands that change it. The browser applies
   them while somebody types, the server applies the same ones to the file, so
   both agree on what a command means. Calculation is Rechentafel's.

   A book is {:cells {id cell} :sheets […] :names […] :styles […] :wb …}. A cell
   has {:f \"=A1*2\"} or {:v 5}, its style in the file as :s and changes to that
   as :look. A command names a sheet and is one of
     {:cell \"B2\" :number 5}, or :text, :logical, :formula, :clear, and :style {:bold true}
     {:add true} {:rename \"Plan\"} {:remove true} {:position 0}
     {:insert \"3:4\"} {:delete \"B:C\"} {:size \"B:C\" :pixels 120}
     {:merge \"A1:C1\"} {:unmerge \"A1:C1\"} {:freeze \"B2\"}
     {:filter \"A1:D20\" :column \"B\" :values [\"Open\"]} {:unfilter true}
     {:sort \"A2:D20\" :by \"B\" :descending true}
     {:chart \"column\" :data \"A1:C7\" :title \"Sales\" :at \"E2\"} {:remove-chart 0}"
  (:require [clojure.string :as str]
            [rechentafel.address :as addr]
            [rechentafel.adjust :as adjust]
            [rechentafel.cell :as c]
            [rechentafel.datetext]
            [rechentafel.eval :as e]
            [rechentafel.functions :as functions]
            [rechentafel.functions.all]
            [rechentafel.parser :as parser]
            [rechentafel.rc :as rc]
            [rechentafel.unparse :as unparse]))

(def max-row 1048575)
(def max-col 16383)
(def max-cells "Cells one command can change." 20000)

(defn refuse! [message] (throw (ex-info message {:reason :invalid :shown true})))
(defn- require! [ok message] (when-not ok (refuse! message)))
(defn- number [s] #?(:clj (Double/parseDouble s) :cljs (js/parseFloat s)))
(defn- attempt "What `f` returns, or nil when it throws." [f] (try (f) (catch #?(:clj Exception :cljs :default) _ nil)))

;; ----------------------------------------------------------------- addresses

(defn a1 [r k] (addr/format-a1 r k))
(defn column [k] (addr/col-idx->letters k))

(defn area "\"A1:C3\" as [r0 c0 r1 c1]." [text]
  (let [[_ a z] (re-matches #"([A-Z]{1,3}[1-9]\d{0,6})(?::([A-Z]{1,3}[1-9]\d{0,6}))?" (str/replace (str text) "$" ""))]
    (require! a (str "Not a cell or range: " text))
    (let [{r0 :row c0 :col} (addr/parse-a1 a) {r1 :row c1 :col} (addr/parse-a1 (or z a)) [r0 r1] (sort [r0 r1]) [c0 c1] (sort [c0 c1])]
      (require! (and (<= r1 max-row) (<= c1 max-col)) (str "Outside the sheet: " text))
      [r0 c0 r1 c1])))

(defn span "\"3:4\" or \"B:C\" as [:row 2 3] or [:col 1 2]." [text]
  (let [[_ a z] (re-matches #"([A-Z]{1,3})(?::([A-Z]{1,3}))?" (str text)) [_ r s] (re-matches #"([1-9]\d{0,6})(?::([1-9]\d{0,6}))?" (str text))]
    (cond a (let [[_ c0 _ c1] (area (str a "1:" (or z a) "1"))] [:col c0 c1])
          r (let [[r0 _ r1 _] (area (str "A" r ":A" (or s r)))] [:row r0 r1])
          :else (refuse! (str "Not rows or columns: " text)))))

(defn area-text [[r0 c0 r1 c1]] (str (a1 r0 c0) (when (not= [r0 c0] [r1 c1]) (str ":" (a1 r1 c1)))))
(defn span-text [axis a z] (if (= :row axis) (str (inc a) ":" (inc z)) (str (column a) ":" (column z))))
(defn inside? [[r0 c0 r1 c1] r k] (and (<= r0 r r1) (<= c0 k c1)))
(defn- meets? [[a b c d] [r0 c0 r1 c1]] (and (<= a r1) (<= r0 c) (<= b c1) (<= c0 d)))
(defn- ids-in [sheet [r0 c0 r1 c1]] (for [r (range r0 (inc r1)) k (range c0 (inc c1))] (c/pack sheet r k)))
(defn quoted "A sheet name as formulas write it." [name] (if (re-matches #"[A-Za-z_][A-Za-z0-9_.]*" name) name (str "'" (str/replace name "'" "''") "'")))
(defn sheet-index [book name] (first (keep-indexed (fn [i s] (when (= name (:name s)) i)) (:sheets book))))

;; --------------------------------------------------------------- calculating

(defn- literal [v]
  (cond (nil? v) nil (map? v) {:t :err :v (:error v)} (string? v) {:t :str :v v} :else v))

(defn- enter [wb id {:keys [f v to spill part]}]
  (cond
    part wb
    f (or (attempt #(cond (and to (not spill)) (e/set-array-formula wb id f (first to) (second to))
                          to (e/set-cell wb id f)
                          :else (e/set-legacy-formula wb id f)))
          (e/set-cell wb id {:t :err :v :name}))
    :else (e/set-cell wb id (literal v))))

(defn- calculate [{:keys [sheets cells names]}]
  (let [wb (e/empty-workbook (mapv :name sheets))
        wb (reduce (fn [wb [i t]] (e/define-table wb (:name t) (-> t (dissoc :name) (assoc :sheet i)))) wb
                   (for [[i s] (map-indexed vector sheets) t (:tables s)] [i t]))
        wb (reduce (fn [wb [n f]] (or (attempt #(e/define-name wb n (str "=" f))) wb)) wb names)]
    (e/recalc (reduce-kv enter wb cells))))

(defn settled "The book with everything calculated." [book] (cond-> book (nil? (:wb book)) (assoc :wb (calculate book))))
(defn value [book id] (e/get-cell (:wb book) id))

(defn evaluate "The value of a parsed formula as if it stood in the cell." [book id ast]
  (attempt #(binding [functions/*current-cell* {:sheet (c/sheet id) :row (c/row id) :col (c/col id)}]
             (e/eval-ast (:wb book) ast))))

(defn same? "Whether a result stored in a file is the value calculated here." [stored v]
  (case (:t v)
    :num (and (number? stored) (<= (abs (- stored (:v v))) (* 1e-9 (max 1 (abs stored)))))
    :err (and (map? stored) (= (:error stored) (:v v)))
    :blank (or (contains? #{nil ""} stored) (and (number? stored) (zero? stored)))
    (= stored (:v v))))

(defn book "What the server described, ready to calculate and change." [{:keys [sheets styles names accents]}]
  (let [cells (into {} (for [[i {:keys [cells]}] (map-indexed vector sheets) [r k m] cells] [(c/pack i r k) m]))]
    (settled {:cells cells :mark cells :done [] :sheets (mapv #(dissoc % :cells) sheets) :names names :styles styles :accents accents})))

;; -------------------------------------------------------------------- styles

(def ^:private none? #{nil false "" 0 "General"})

(defn style-of [{:keys [styles]} cell]
  (reduce-kv (fn [m k v] (if (none? v) (dissoc m k) (assoc m k v))) (get styles (or (:s cell) 0) {}) (:look cell)))

(defn styled "The cell with exactly this style." [{:keys [styles]} cell style]
  (let [from (get styles (or (:s cell) 0) {})
        look (into {} (keep (fn [k] (when (not= (get from k) (get style k)) [k (or (get style k) (if (string? (get from k)) "" (if (number? (get from k)) 0 false)))])))
                   (into (set (keys from)) (keys style)))]
    (if (seq look) (assoc cell :look look) (dissoc cell :look))))

(defn format-of [book cell] (:format (style-of book cell)))

;; ------------------------------------------------------------------- showing

(def error-text {:null "#NULL!" :div0 "#DIV/0!" :value "#VALUE!" :ref "#REF!" :name "#NAME?" :num "#NUM!" :na "#N/A" :spill "#SPILL!" :calc "#CALC!"})

(defn general "A number as cells show it without a format." [n]
  (let [n (double n) size (abs n)]
    (cond (zero? n) "0"
          (and (== n (Math/round n)) (< size 1e11)) (str #?(:clj (long n) :cljs n))
          :else #?(:clj (let [s (.toPlainString (.stripTrailingZeros (.round (bigdec n) (java.math.MathContext. 10))))] (if (< (count s) 16) s (str n)))
                   :cljs (str (js/Number (.toPrecision n 10)))))))

(defn rounded "A number without the last digits of a calculation." [x] (number (general x)))

(def ^:private ink-name #"(?i)\[(black|blue|cyan|green|magenta|red|white|yellow|color ?\d+)\]")

(defn ink "The colour a number format asks for, such as red below zero." [format v]
  (when (and format (= :num (:t v)))
    (let [parts (str/split format #";") n (:v v)
          part (cond (and (neg? n) (> (count parts) 1)) (nth parts 1) (and (zero? n) (> (count parts) 2)) (nth parts 2) :else (first parts))]
      (when-let [[_ name] (re-find ink-name (or part ""))]
        (get {"red" "#c62828" "blue" "#1d4ed8" "green" "#15803d" "magenta" "#a21caf" "cyan" "#0e7490" "yellow" "#a16207" "white" "#ffffff"} (str/lower-case name))))))

(defn formatted [v format]
  (let [{:keys [t v]} (attempt #(functions/call "TEXT" [v {:t :str :v format}]))] (when (= :str t) v)))

(defn shown-value [{:keys [t v] :as x} format]
  (case t
    :num (or (when (and format (not= "General" format)) (formatted x format)) (general v))
    :str (or (when (and format (str/includes? format "@") (not= "@" format)) (formatted x format)) v)
    :bool (if v "TRUE" "FALSE")
    :err (error-text v "#VALUE!")
    ""))

(defn shown "What a cell shows." [book id]
  (let [v (value book id)] (if (= :blank (:t v)) "" (shown-value v (format-of book (get-in book [:cells id]))))))

(defn places "A number format with one decimal more or less." [format more?]
  (let [format (if (contains? #{nil "" "General"} format) "0" format)]
    (str/join ";" (map (fn [section]
                         (str/replace section #"([0#])(?:\.([0#?]+))?(?=[^0#?.]*$)"
                                      (fn [[_ digit decimals]] (let [n (max 0 ((if more? inc dec) (count decimals)))] (str digit (when (pos? n) (str "." (apply str (repeat n "0"))))))))) (str/split format #";")))))

(defn date-format? [format]
  (boolean (and format (re-find #"[ymdhs]" (str/replace (str/lower-case format) #"\"[^\"]*\"|\\.|\[(?![hms]+\])[^\]]*\]|general|e[+-]" "")))))

;; ------------------------------------------------------------------ entering

(def ^:private months ["jan" "feb" "mar" "apr" "may" "jun" "jul" "aug" "sep" "oct" "nov" "dec"])
(defn- serial [y m d]
  (let [v (functions/call "DATE" (mapv #(do {:t :num :v (double %)}) [y m d]))]
    ;; DATE rolls over: 31 February would become 3 March.
    (when (and (= :num (:t v)) (<= 1 m 12) (= (double d) (:v (functions/call "DAY" [v])))) (:v v))))

(defn entered
  "What somebody typed, as a cell. Numbers, percentages, amounts, dates and
   times get the format they were typed in, unless the cell has one already."
  [text format]
  (let [s (str/trim text) plain? (contains? #{nil "General"} format)
        as (fn [v f] (cond-> {:v v} plain? (assoc :look {:format f})))]
    (if (= "@" format)
      (if (= "" text) {} {:v text})
      (or (when (= "" s) {})
          (when (str/starts-with? s "'") {:v (subs s 1)})
          (when (and (str/starts-with? s "=") (> (count s) 1)) {:f s})
          (when (re-matches #"(?i)true|false" s) {:v (= "true" (str/lower-case s))})
          (when-let [[_ sign cur n pct] (re-matches #"([-+]?)([$€£]?)((?:\d+|\d{1,3}(?:,\d{3})+)?(?:\.\d*)?(?:[eE][-+]?\d+)?)(%?)" s)]
            (when (re-find #"^\.?\d" n)
              (let [v (* (if (= "-" sign) -1 1) (number (str/replace n "," ""))) places (count (second (re-find #"\.(\d*)" n)))
                    tail (when (pos? places) (str "." (apply str (repeat (min 10 places) "0"))))]
                (cond (= "%" pct) (as (number (general (/ v 100))) (str "0" tail "%"))
                      (seq cur) (as v (str cur "#,##0" (when tail ".00")))
                      (str/includes? n ",") (as v (str "#,##0" tail))
                      :else {:v v}))))
          (when-let [[_ y m d] (re-matches #"(\d{4})-(\d{1,2})-(\d{1,2})" s)]
            (when-let [v (serial (number y) (number m) (number d))] (as v "yyyy-mm-dd")))
          (when-let [[_ d m y] (re-matches #"(\d{1,2})\.? ([A-Za-z]{3})[a-z]* (\d{4})" s)]
            (let [i (first (keep-indexed (fn [i x] (when (= x (str/lower-case m)) i)) months))]
              (when-let [v (when i (serial (number y) (inc i) (number d)))] (as v "d mmm yyyy"))))
          (when-let [[_ h m s] (re-matches #"(\d{1,3}):([0-5]\d)(?::([0-5]\d))?" s)]
            (let [h* (number h)] (as (/ (+ (* 3600 h*) (* 60 (number m)) (if s (number s) 0)) 86400.0) (str (if (>= h* 24) "[h]" "h") ":mm" (when s ":ss")))))
          {:v text}))))

(defn typed "The text to edit a cell with. Entering it again gives the same cell." [book id]
  (let [{:keys [f v] :as cell} (get-in book [:cells id]) format (format-of book cell)]
    (cond f f
          (contains? #{nil ""} v) ""
          (boolean? v) (if v "TRUE" "FALSE")
          (map? v) (error-text (:error v))
          (number? v) (let [exact (str #?(:clj (if (== v (Math/rint v)) (general v) v) :cljs v))]
                        (cond (and (date-format? format) (<= 1 v) (== v (Math/floor v))) (formatted {:t :num :v (double v)} "yyyy-mm-dd")
                              (date-format? format) (let [t (formatted {:t :num :v (double v)} "[h]:mm:ss")
                                                          back (:v (entered (or t "") format))]
                                                      (if (and (number? back) (< (abs (- back v)) 1e-9)) (str/replace t #":00$" "") exact))
                              (and format (str/ends-with? format "%")) (str (general (* 100 v)) "%")
                              :else exact))
          (= "@" format) v
          (= {:v v} (entered v format)) v
          :else (str "'" v))))

(defn problem "Why a formula cannot be entered." [{:keys [f]}]
  (when (and f (not (attempt #(parser/parse (subs f 1))))) "This formula is not complete."))

(defn translate "The formula of one cell as it reads in another." [f from to]
  (or (attempt
       (fn []
        (let [ast (-> (parser/parse (subs f 1)) (rc/normalize (c/row from) (c/col from)) (rc/resolve-at (c/row to) (c/col to)))
             outside? (some #(and (map? %) (= :ref (:op %)) (or (neg? (:row % 0)) (neg? (:col % 0)))) (tree-seq coll? seq ast))]
         (if outside? {:v {:error :ref}} {:f (str "=" (unparse/unparse ast))}))))
      {:f f}))

;; ------------------------------------------------------------ changing cells

(defn content [cell] (not-empty (select-keys cell [:f :v])))
(defn fixed? "Whether a cell belongs to an array formula, which changes as a whole." [cell] (boolean (or (:part cell) (:to cell))))

(defn- retell "Every formula of the book after `change`, a cell keeps its place." [book change]
  (let [names (mapv :name (:sheets book)) tell (fn [f own] (or (attempt #(adjust/formula f own change)) f))
        tell-area (fn [own] (fn [x k] (cond-> x (k x) (update k tell own))))]
    (-> book
        (update :cells (fn [cells] (reduce-kv (fn [m id {:keys [f] :as cell}]
                                                (if f (let [f' (tell f (names (c/sheet id)))] (if (= f f') m (assoc m id (assoc cell :f f')))) m)) cells cells)))
        (update :names (partial mapv (fn [[n f]] [n (tell f nil)])))
        (update :sheets (partial mapv (fn [{own :name :as s}]
                                        (let [t (tell-area own)]
                                          (-> s
                                              (update :rules (partial mapv (fn [r] (cond-> (t r :formula) (:points r) (update :points (partial mapv #(t % :formula)))))))
                                              (update :choices (partial mapv #(t % :formula)))
                                              (update :charts (partial mapv (fn [chart] (update chart :series (partial mapv #(reduce t % [:name-ref :categories :values]))))))))))))))

(defn- headings
  "The table headings among `changes` that get another text, [table position text]."
  [{:keys [sheets]} changes]
  (for [[id new] changes :when (or (contains? new :v) (contains? new :f) (not (:look new)))
        [n t] (map-indexed vector (:tables (nth sheets (c/sheet id)))) :let [[r0 c0 _ c1] (:ref t) k (c/col id)]
        :when (and (pos? (:header-rows t 1)) (= r0 (c/row id)) (<= c0 k c1))]
    [(c/sheet id) n (- k c0) (let [v (:v new)] (cond (string? v) v (number? v) (general v)))]))

(defn- rename-headings [book found]
  (reduce (fn [book [i n at text]]
            (let [{:keys [name columns]} (get-in book [:sheets i :tables n]) was (nth columns at)]
              (if (= text was) book
                  (do (require! (and text (not (str/blank? text)) (not-any? #(= (str/lower-case text) (str/lower-case %)) (assoc columns at "")))
                                "Each heading of a table needs its own text.")
                      (-> book (assoc-in [:sheets i :tables n :columns at] text) (assoc :wb nil)
                          (retell {:op :rename-column :table name :column was :to text}))))))
          book found))

(defn change
  "Set cells, {id cell}. What is given replaces the content, :look adds to the
   style. Parts of array formulas stay as they are."
  [book changes]
  (let [found (headings book changes) book (if (seq found) (rename-headings book found) book) {:keys [cells sheets styles]} book
        changes (into {} (keep (fn [[id new]]
                                 (let [old (or (get cells id) (when-let [s (get-in sheets [(c/sheet id) :column-styles (c/col id)])] {:s s}))
                                       style (cond-> (style-of book old) (:look new) (merge (:look new)))
                                       same? (= (content old) (content new))
                                       cell (styled {:styles styles} (merge (select-keys old (cond-> [:s :look :note :link] same? (conj :x :was))) (content new)) (into {} (remove (comp none? val)) style))]
                                   (when-not (or (fixed? old) (= cell old) (and (empty? (dissoc cell :s)) (nil? (get cells id)))) [id cell])))) changes)]
    (cond-> (assoc book :cells (into cells changes))
      (:wb book) (update :wb #(e/recalc (reduce-kv (fn [wb id cell] (if (= (content cell) (content (get cells id))) wb (enter wb id cell))) % changes))))))

(defn- value-of [{:keys [formula number text logical] :as command}]
  (require! (<= (count (filter #(contains? command %) [:formula :number :text :logical :clear])) 1) "Give a cell one value.")
  (cond (contains? command :formula) (let [f (str "=" (str/replace (str formula) #"^=" ""))] (require! (nil? (problem {:f f})) (str "Cannot read the formula " f)) {:f f})
        (contains? command :number) (do (require! (and (number? number) (#?(:clj Double/isFinite :cljs js/isFinite) (double number))) "Not a number.") {:v (double number)})
        (contains? command :text) (do (require! (<= (count text) 32767) "Text is too long for a cell.") {:v text})
        (contains? command :logical) {:v (boolean logical)}
        (:clear command) {}
        :else (do (require! (:style command) "Say what to change in the cell.") nil)))

(defn- cell-changes "What a command does to cells, on top of `pending` changes." [book pending {:keys [sheet cell style] :as command}]
  (let [i (or (sheet-index book sheet) (refuse! (str "There is no sheet named " sheet "."))) [r0 c0 r1 c1 :as at] (area cell) new (value-of command)
        single? (= [r0 c0] [r1 c1]) from (c/pack i r0 c0)]
    (require! (<= (* (- (inc r1) r0) (- (inc c1) c0)) max-cells) "Too many cells for one change.")
    (into pending
          (for [id (ids-in i at) :let [old (get-in book [:cells id]) was (get pending id)]]
            (do (when new (require! (or (not (fixed? old)) (not single?)) (str cell " is part of an array formula.")))
                [id (merge (cond (nil? new) (content (or was old)) (and (:f new) (not single?)) (translate (:f new) from id) :else new)
                           (when-let [look (not-empty (merge (:look was) style))] {:look look}))])))))

;; -------------------------------------------------------------------- edits

(defn- differences "The changed cells since the last command that was kept, as commands." [{:keys [cells mark sheets] :as book}]
  (if (identical? cells mark) []
      (let [names (mapv :name sheets)]
        (vec (for [[id cell] (sort-by key (remove (fn [[id cell]] (identical? cell (get mark id))) cells)) :let [was (get mark id)] :when (not= cell was)
                   :let [{:keys [f v]} cell moved? (not= (content cell) (content was)) now (style-of book cell) then (style-of book was)
                         style (into {} (keep (fn [k] (when (not= (get now k) (get then k)) [k (or (get now k) (let [old (get then k)] (cond (= :format k) "General" (string? old) "" (number? old) 0 :else false)))])))
                                     (into (set (keys now)) (keys then)))]
                   :when (or moved? (seq style))]
               (cond-> {:sheet (names (c/sheet id)) :cell (c/->a1 id)}
                 (and moved? f) (assoc :formula f)
                 (and moved? (nil? f)) (merge (cond (nil? v) {:clear true} (string? v) {:text v} (boolean? v) {:logical v} (number? v) {:number v} :else {:formula (str "=" (error-text (:error v)))}))
                 (seq style) (assoc :style style)))))))

(defn edits "Everything done to the book since it was opened, in order." [{:keys [done] :as book}] (into done (differences book)))

(defn- keep-command "Note a command that is more than a change of cells." [after before command]
  (let [done (edits before) same? (and (:size command) (= (select-keys command [:sheet :size]) (select-keys (peek done) [:sheet :size])))]
    (assoc after :done (conj (cond-> done same? pop) command) :mark (:cells after))))

;; ------------------------------------------------------- sheets as a whole

(defn- sheet-name! [book name except]
  (require! (and (string? name) (not (str/blank? name)) (<= (count name) 31) (not (re-find #"[\[\]:*?/\\]|^'|'$" name))) (str "This cannot be the name of a sheet: " name))
  (require! (not-any? #(= (str/lower-case name) (str/lower-case %)) (keep-indexed (fn [i s] (when (not= i except) (:name s))) (:sheets book))) (str "There is already a sheet named " name ".")))

(defn- reorder "The sheets in another order, `order` lists the ones that stay." [{:keys [cells sheets] :as book} order]
  (let [to (zipmap order (range))]
    (assoc book :wb nil :sheets (mapv sheets order)
           :cells (into {} (keep (fn [[id cell]] (when-let [i (to (c/sheet id))] [(c/pack i (c/row id) (c/col id)) cell]))) cells))))

(defn- shift-keys [m change] (into {} (keep (fn [[k v]] (when-let [[a] (adjust/interval [k k] change)] [a v]))) m))
(defn- shift-areas [areas change] (into [] (keep #(adjust/area % change)) areas))

(defn shift-table "A table after rows or columns were inserted or deleted." [{:keys [ref columns] :as t} {:keys [op axis at count] :as change}]
  (let [[_ c0 _ c1] ref names (fn [taken] (first (remove (set (map str/lower-case taken)) (map #(str "column" %) (iterate inc 1)))))]
    (assoc t :ref (adjust/area ref change)
           :columns (cond (= :row axis) columns
                          (and (= :insert op) (< c0 at) (<= at c1))
                          (let [n (- at c0)] (reduce (fn [cs i] (into (conj (subvec cs 0 (+ n i)) (str/capitalize (names cs))) (subvec cs (+ n i)))) columns (range count)))
                          (= :delete op) (vec (keep-indexed (fn [i n] (when-not (<= at (+ c0 i) (dec (+ at count))) n)) columns))
                          :else columns))))

(defn shift-anchor "[r0 dy0 c0 dx0 r1 dy1 c1 dx1], a drawing keeps its size." [[r0 dy0 c0 dx0 r1 dy1 c1 dx1] {:keys [axis] :as change}]
  (let [move (fn [a z] (let [a' (first (or (adjust/interval [a a] change) [(:at change)]))] [a' (+ a' (- z a))]))]
    (if (= :row axis) (let [[r0 r1] (move r0 r1)] [r0 dy0 c0 dx0 r1 dy1 c1 dx1]) (let [[c0 c1] (move c0 c1)] [r0 dy0 c0 dx0 r1 dy1 c1 dx1]))))

(defn- shift-sheet [sheet {:keys [op axis at count] :as change}]
  (let [row? (= :row axis) size (if row? :heights :widths)
        frozen (when-let [[r k] (:frozen sheet)] (let [n (if row? r k) n (if (= :insert op) (if (< at n) (+ n count) n) (- n (max 0 (- (min n (+ at count)) at))))
                                                       f (if row? [n k] [r n])] (when (not= [0 0] f) f)))
        inherit (fn [m] (if-let [x (when (and (= :insert op) (pos? at)) (get m (dec at)))] (into m (map #(vector (+ at %) x)) (range count)) m))]
    (cond-> (-> sheet
                (update size shift-keys change)
                (assoc :frozen frozen)
                (update :merged #(into [] (remove (fn [[r0 c0 r1 c1]] (= [r0 c0] [r1 c1]))) (shift-areas % change)))
                (update :tables (partial mapv #(shift-table % change)))
                (update :rules (partial into [] (keep #(let [as (shift-areas (:areas %) change)] (when (seq as) (assoc % :areas as))))))
                (update :choices (partial into [] (keep #(let [as (shift-areas (:areas %) change)] (when (seq as) (assoc % :areas as))))))
                (update :charts (partial mapv #(update % :at shift-anchor change)))
                (update :pictures (partial mapv #(update % :at shift-anchor change))))
      (not row?) (update :widths inherit)
      (not row?) (update :column-styles #(inherit (shift-keys % change)))
      (:filter sheet) (update :filter (fn [f] (when-let [a (adjust/area (:area f) change)] (cond-> (assoc f :area a) (not row?) (update :shown shift-keys change)))))
      row? (update :filtered #(set (keys (shift-keys (zipmap % (repeat true)) change)))))))

(defn anchored
  "A formula written for the first cell of an area, written for the first cell
   that stays when rows or columns are deleted."
  [f [r0 c0 r1 c1] {:keys [op axis at] n :count}]
  (let [row? (= :row axis) from (if row? r0 c0) to (+ at n)]
    (if (and (= :delete op) (<= at from) (< from to) (<= to (if row? r1 c1)))
      (let [text (str/replace f #"^=" "") told (:f (translate (str "=" text) (c/pack 0 r0 c0) (if row? (c/pack 0 to c0) (c/pack 0 r0 to))))]
        (if told (if (= f text) (subs told 1) told) f))
      f)))

(defn- check-shift! [book i {:keys [op axis at count]}]
  (let [end (+ at count) row? (= :row axis)
        split? (fn [a z] (if (= :insert op) (and (< a at) (<= at z)) (and (< at (inc z)) (< a end) (not (and (<= at a) (< z end))))))]
    (require! (<= count (if row? 5000 200)) (if row? "Insert up to 5,000 rows at once." "Insert up to 200 columns at once."))
    (doseq [[id {:keys [to]}] (:cells book) :when (and to (= i (c/sheet id)))]
      (require! (not (if row? (split? (c/row id) (first to)) (split? (c/col id) (second to)))) (str "This would split the array formula in " (c/->a1 id) ".")))
    (when (= :delete op)
      (doseq [{[r0 c0 r1 c1] :ref :keys [name header-rows totals-rows]} (get-in book [:sheets i :tables])]
        (if row?
          (let [first-row (+ r0 (or header-rows 1)) last-row (- r1 (or totals-rows 0))]
            (require! (not (and (= 1 (or header-rows 1)) (<= at r0) (< r0 end))) (str "Row " (inc r0) " holds the headings of the table " name "."))
            (require! (not (and (<= at first-row) (< last-row end))) (str "A table needs a row. Leave one in " name ".")))
          (require! (not (and (<= at c0) (< c1 end))) (str "These columns hold the whole table " name ".")))))))

(defn- shift "Insert or delete rows or columns." [book i {:keys [op axis at count] :as change}]
  (check-shift! book i change)
  (let [tables (get-in book [:sheets i :tables]) row? (= :row axis)
        dropped (for [{[_ c0] :ref :keys [name columns]} tables :when (and (= :delete op) (not row?)) [k n] (map-indexed vector columns) :when (<= at (+ c0 k) (dec (+ at count)))]
                  {:op :drop-column :table name :column n})
        anchor (fn [{:keys [areas] :as rule}]
                 (cond-> rule (:formula rule) (update :formula anchored (first areas) change)
                         (:points rule) (update :points (partial mapv #(update % :formula anchored (first areas) change)))))
        book (update-in book [:sheets i] #(-> % (update :rules (partial mapv anchor)) (update :choices (partial mapv anchor))))
        book (reduce retell (retell book change) dropped)
        new-id (fn [id] (let [r (c/row id) k (c/col id)] (when-let [[a] (adjust/interval (if row? [r r] [k k]) change)] (when (<= a (if row? max-row max-col)) (if row? (c/pack i a k) (c/pack i r a))))))
        cells (into {} (keep (fn [[id {:keys [to] :as cell}]]
                               (if (not= i (c/sheet id)) [id cell]
                                   (when-let [id' (new-id id)]
                                     [id' (if to (let [[_ _ r1 c1] (adjust/area [(c/row id) (c/col id) (first to) (second to)] change)] (assoc cell :to [r1 c1])) cell)]))))
                    (:cells book))
        ;; New rows and columns look like the ones before them.
        looks (when (and (= :insert op) (pos? at))
                (for [[id cell] (:cells book) :when (and (= i (c/sheet id)) (= (dec at) (if row? (c/row id) (c/col id)))) :let [look (not-empty (select-keys cell [:s :look]))] :when look n (range count)]
                  [(if row? (c/pack i (+ at n) (c/col id)) (c/pack i (c/row id) (+ at n))) look]))
        _ (require! (<= (clojure.core/count looks) 100000) "Insert fewer rows at once.")
        book (-> book (assoc :wb nil :cells (into cells looks)) (update-in [:sheets i] shift-sheet change))
        headed (for [[old {[r0 c0] :ref :keys [columns header-rows]}] (map vector tables (get-in book [:sheets i :tables])) :when (and (= :insert op) (not row?) (pos? (or header-rows 1)))
                     [k n] (map-indexed vector columns) :when (and (not= columns (:columns old)) (<= at (+ c0 k) (dec (+ at count))))] [(c/pack i r0 (+ c0 k)) n])]
    (update book :cells #(reduce (fn [m [id n]] (update m id assoc :v n)) % headed))))

;; ----------------------------------------------------- filtering and sorting

(defn- filtered-rows [book i {[r0 _ r1 _] :area :keys [shown]} before]
  (let [books (settled book) tests (for [[k values] shown :when (coll? values)] [k (set values)]) other? (some keyword? (vals shown))]
    (into (if other? (or before #{}) #{})
          (filter (fn [r] (some (fn [[k values]] (not (contains? values (is.simm.sheet.book/shown books (c/pack i r k))))) tests)) (range (inc r0) (inc r1))))))

(defn- order-key [book id]
  (let [{:keys [t v]} (value book id)] (case t :num [0 v] :str [1 (str/lower-case v)] :bool [2 (if v 1 0)] :err [3 0] [4 0])))

(defn- sort-rows [book i [r0 c0 r1 c1 :as at] by descending]
  (let [book (settled book) cells (:cells book) n (- (inc r1) r0)]
    (require! (<= (* n (- (inc c1) c0)) max-cells) "Too many cells to sort at once.")
    (require! (not-any? #(meets? at %) (get-in book [:sheets i :merged])) "Merged cells cannot be sorted. Unmerge them first.")
    (require! (not-any? #(fixed? (get cells %)) (ids-in i at)) "Array formulas cannot be sorted.")
    (let [keyed (map (fn [r] [(order-key book (c/pack i r by)) r]) (range r0 (inc r1)))
          blank? #(= 4 (first (first %))) full (remove blank? keyed)
          sorted (concat (if descending (sort (fn [[a r] [b s]] (let [x (compare b a)] (if (zero? x) (compare r s) x))) full) (sort full)) (filter blank? keyed))]
      (change book (into {} (for [[to [_ from]] (map vector (range r0 (inc r1)) sorted) :when (not= to from) k (range c0 (inc c1))
                                  :let [a (c/pack i from k) z (c/pack i to k) cell (get cells a)]]
                              [z (merge (if (:f cell) (translate (:f cell) a z) (content cell))
                                        {:look (merge (zipmap (keys (style-of book (get cells z))) (repeat nil)) (style-of book cell))})]))))))

;; ------------------------------------------------------------------- charts

(defn reference "The cells a chart or list names, \"'My sheet'!$A$1:$A$9\", row by row. Nil when they are gone." [book ref own]
  (when-let [[_ sheet a z] (re-matches #"=?(?:(.+)!)?\$?([A-Z]{1,3}\$?\d+)(?::\$?([A-Z]{1,3}\$?\d+))?" (str ref))]
    (when-let [i (if sheet (sheet-index book (str/replace (str/replace sheet #"^'|'$" "") "''" "'")) own)]
      (ids-in i (area (str a (when z (str ":" z))))))))

(def chart-types ["column" "bar" "line" "area" "pie" "scatter"])

(defn- chart-series
  "The series in an area: a column each, names above them, categories to their left."
  [book i [r0 c0 r1 c1]]
  (let [book (settled book) t #(:t (value book (c/pack i %1 %2))) name (quoted (get-in book [:sheets i :name]))
        ref (fn [a b c d] (str name "!$" (column b) "$" (inc a) (when (not= [a b] [c d]) (str ":$" (column d) "$" (inc c)))))
        headed? (and (< r0 r1) (every? #(#{:str :blank} (t r0 %)) (range (if (< c0 c1) (inc c0) c0) (inc c1))))
        top (if headed? (inc r0) r0)
        labelled? (and (< c0 c1) (or (#{:str} (t top c0)) (date-format? (format-of book (get-in book [:cells (c/pack i top c0)]))) (and headed? (= :blank (t r0 c0)))))]
    (vec (for [k (range (if labelled? (inc c0) c0) (inc c1))]
           (cond-> {:values (ref top k r1 k)}
             headed? (assoc :name-ref (ref r0 k r0 k)) labelled? (assoc :categories (ref top c0 r1 c0)))))))

(defn- add-chart [book i {:keys [chart data series title at]}]
  (require! (some #{chart} chart-types) (str "A chart is one of " (str/join ", " chart-types) "."))
  (let [data (when data (area data)) series (or (not-empty (vec series)) (chart-series book i (or data (refuse! "Give the cells to show in the chart."))))
        [r k] (if at (area at) (if data [(first data) (+ 1 (peek data))] [0 0]))]
    (require! (<= 1 (count series) 50) "A chart shows 1 to 50 series.")
    (require! (every? #(string? (:values %)) series) "Each series needs its values.")
    (assoc {:type chart :series series :at [r 0 k 0 (+ r 15) 0 (+ k 7) 0]} :title title)))

;; ----------------------------------------------------------------- commands

(defn- step [book {:keys [sheet add rename remove position insert delete size pixels merge unmerge freeze filter column values unfilter sort by descending chart remove-chart] :as command}]
  (let [i (sheet-index book sheet) _ (require! (or add i) (str "There is no sheet named " sheet "."))
        kept #(keep-command % book command)
        structure (fn [op text] (let [[axis a z] (span text)] (kept (shift book i {:op op :axis axis :sheet sheet :at a :count (- (inc z) a)}))))]
    (cond
      add (do (sheet-name! book sheet nil) (require! (< (count (:sheets book)) 250) "A workbook has up to 250 sheets.")
              (kept (-> book (update :sheets conj {:name sheet :widths {} :heights {} :width 64 :height 20 :merged [] :tables []}) (assoc :wb nil))))
      rename (do (sheet-name! book rename i)
                 (if (= sheet rename) book (kept (-> book (retell {:op :rename :sheet sheet :to rename}) (assoc-in [:sheets i :name] rename) (assoc :wb nil)))))
      remove (do (require! (some #(and (not= i (first %)) (not (:hidden (second %)))) (map-indexed vector (:sheets book))) "A workbook needs a sheet that is not hidden.")
                 (kept (-> book (retell {:op :remove :sheet sheet}) (reorder (vec (clojure.core/remove #{i} (range (count (:sheets book)))))))))
      position (let [others (vec (clojure.core/remove #{i} (range (count (:sheets book)))))]
                 (require! (<= 0 position (count others)) "There is no such position.")
                 (if (= i position) book (kept (reorder book (into (conj (subvec others 0 position) i) (subvec others position))))))
      insert (structure :insert insert)
      delete (structure :delete delete)
      size (let [[axis a z] (span size) k (if (= :row axis) :heights :widths)]
             (require! (or (nil? pixels) (<= 0 pixels 2000)) "A size is 0 to 2000 pixels.")
             (require! (<= (- z a) 5000) "Too many rows at once.")
             (kept (update-in book [:sheets i k] #(if pixels (into (or % {}) (map (fn [n] [n pixels])) (range a (inc z))) (apply dissoc % (range a (inc z)))))))
      merge (let [at (area merge) ids (ids-in i at) cells (:cells book) others (get-in book [:sheets i :merged])]
              (require! (and (not= (take 2 at) (drop 2 at)) (<= (* (- (inc (at 2)) (at 0)) (- (inc (at 3)) (at 1))) max-cells)) "Select the cells to merge.")
              (require! (not-any? #(and (meets? at %) (not (and (inside? at (% 0) (% 1)) (inside? at (% 2) (% 3))))) others) "This overlaps other merged cells.")
              (require! (not-any? #(meets? at (:ref %)) (get-in book [:sheets i :tables])) "Cells of a table cannot be merged.")
              (require! (not-any? #(fixed? (get cells %)) ids) "Array formulas cannot be merged.")
              ;; The first content stays, as in Excel.
              (let [from (some #(when (content (get cells %)) %) ids)]
                (kept (-> (change book (into (zipmap ids (repeat {})) (when from [[(first ids) (if (= from (first ids)) (content (get cells from)) (or (when-let [f (:f (get cells from))] {:f f}) (content (get cells from))))]])))
                          (assoc-in [:sheets i :merged] (conj (into [] (clojure.core/remove #(meets? at %)) others) at))))))
      unmerge (let [at (area unmerge)] (kept (update-in book [:sheets i :merged] #(into [] (clojure.core/remove (partial meets? at)) %))))
      freeze (let [[r k] (area freeze)] (require! (and (<= r 200) (<= k 50)) "Freeze up to 200 rows and 50 columns.") (kept (assoc-in book [:sheets i :frozen] (when (not= [0 0] [r k]) [r k]))))
      filter (let [at (area filter) old (get-in book [:sheets i :filter]) f (if (= at (:area old)) old {:area at :shown {}})
                   f (if column (let [[_ k] (span column)] (require! (<= (at 1) k (at 3)) (str "The filter does not cover column " column "."))
                                  (if (seq values) (assoc-in f [:shown k] (set values)) (update f :shown dissoc k))) f)]
               (require! (< (at 0) (at 2)) "A filter needs headings and rows below them.")
               (require! (<= (- (at 2) (at 0)) 100000) "Too many rows to filter.")
               (kept (-> book (assoc-in [:sheets i :filter] f) (assoc-in [:sheets i :filtered] (filtered-rows book i f (get-in book [:sheets i :filtered]))))))
      unfilter (kept (update-in book [:sheets i] #(-> % (dissoc :filter) (assoc :filtered #{}))))
      sort (let [at (area sort) [_ k] (span (or by (column (at 1))))] (require! (<= (at 1) k (at 3)) "Sort by a column of the range.") (sort-rows book i at k descending))
      chart (let [made (add-chart book i command)]
              ;; The kept command says which cells it shows, so the server does not decide again.
              (keep-command (update-in book [:sheets i :charts] (fnil conj []) made) book
                            (cond-> {:sheet sheet :chart chart :series (:series made) :at (let [[r _ k] (:at made)] (a1 r k))} (:title made) (assoc :title (:title made)))))
      remove-chart (do (require! (get-in book [:sheets i :charts remove-chart]) "There is no such chart.")
                       (kept (update-in book [:sheets i :charts] #(into (subvec % 0 remove-chart) (subvec % (inc remove-chart))))))
      :else (refuse! (str "Unknown change to " sheet ".")))))

(defn perform "The book after `commands`. Throws with a message for people when one cannot be done." [book commands]
  (let [flush (fn [[book pending]] (if (seq pending) (change book pending) book))]
    (settled (flush (reduce (fn [[book pending :as state] command]
                              (if (:cell command) [book (cell-changes book pending command)] [(step (flush state) command) {}]))
                            [book {}] commands)))))
