(ns is.simm.sheet.session
  "A book being edited: what is selected, undo, copying and filling. Every
   change makes a new book, so undo keeps the earlier ones."
  (:require [clojure.string :as str]
            [is.simm.sheet.book :as b]
            [rechentafel.adjust :as adjust]
            [rechentafel.cell :as c]))

(defn start "A session on what the server described, at one revision of the file." [described revision]
  (let [book (b/book described)]
    {:revision revision :base book :now book :past [] :future []
     :sheet (or (first (keep-indexed (fn [i s] (when-not (:hidden s) i)) (:sheets book))) 0) :cursor [0 0] :anchor [0 0]
     ;; Formulas whose result here is not the one stored in the file.
     :differs (vec (for [[id {:keys [f x]}] (sort-by key (:cells book))
                         :when (and f (some? x) (not (contains? (:volatile (:wb book)) id)) (not (b/same? x (b/value book id))))] id))}))

(defn current [{:keys [sheet now]}] (nth (:sheets now) sheet))
(defn cell [{:keys [now]} id] (get-in now [:cells id]))
(defn edits [session] (b/edits (:now session)))

(defn- settle "Keep the selection on a sheet that is there and not hidden." [{:keys [sheet now] :as session}]
  (let [sheets (:sheets now) i (min sheet (dec (count sheets)))]
    (assoc session :sheet (if (:hidden (nth sheets i)) (or (first (keep-indexed (fn [i s] (when-not (:hidden s) i)) sheets)) i) i))))

(defn act
  "The session after `f` changed its book. What cannot be done leaves it as it
   is, with the reason as :problem."
  [{:keys [now past] :as session} f]
  (try
    (let [book (b/settled (f now))]
      (if (= (dissoc book :wb) (dissoc now :wb)) (dissoc session :problem)
          (settle (assoc (dissoc session :problem) :now book :future [] :past (conj (if (> (count past) 200) (subvec past 1) past) now)))))
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs :default) e
      (if (:shown (ex-data e)) (assoc session :problem (ex-message e)) (throw e)))))

(defn change [session changes] (if (empty? changes) session (act session #(b/change % changes))))
(defn command "Do a command on the sheet in view." [session command]
  (let [sheet (:name (current session)) after (act session #(b/perform % [(assoc command :sheet sheet)]))
        at (first (keep-indexed (fn [i s] (when (= (:name s) (:rename command sheet)) i)) (:sheets (:now after))))]
    (settle (cond-> after (and at (not (:problem after))) (assoc :sheet at)))))

(defn add-sheet [session]
  (let [sheets (:sheets (:now session)) taken (set (map (comp str/lower-case :name) sheets))
        name (first (remove (comp taken str/lower-case) (map #(str "Sheet" %) (iterate inc (inc (count taken))))))]
    (assoc (act session #(b/perform % [{:sheet name :add true}])) :sheet (count sheets) :cursor [0 0] :anchor [0 0])))

(defn undo [{:keys [now past] :as session}]
  (if (empty? past) session (settle (-> (dissoc session :problem) (update :future conj now) (assoc :now (peek past) :past (pop past))))))
(defn redo [{:keys [now future] :as session}]
  (if (empty? future) session (settle (-> (dissoc session :problem) (update :past conj now) (assoc :now (peek future) :future (pop future))))))
(defn discard [{:keys [base] :as session}] (settle (assoc (dissoc session :clashes :problem) :now base :past [] :future [])))

(defn rebase
  "The same edits on a newer revision of the file. :clashes counts the cells
   that changed there as well. A :problem says why they do not fit."
  [{:keys [base cursor anchor] :as session} described revision]
  (let [fresh (start described revision)]
    (loop [runs (partition-by (comp some? :cell) (edits session)) mine base theirs (:now fresh) clashes 0]
      (if-let [run (first runs)]
        (let [content #(b/content (get-in %1 [:cells %2]))
              clash (if (:cell (first run))
                      (count (filter (fn [{:keys [sheet cell]}]
                                       (let [[r k] (b/area cell) at #(some-> (b/sheet-index % sheet) (c/pack r k))] (not= (content mine (at mine)) (content theirs (at theirs))))) run)) 0)
              after (act (assoc fresh :now theirs) #(b/perform % run))]
          (if (:problem after) (assoc session :problem (str "Your changes do not fit the newer revision. " (:problem after)))
              (recur (next runs) (b/perform mine run) (:now after) (+ clashes clash))))
        (settle (assoc fresh :now theirs :past [(:now fresh)] :sheet (or (b/sheet-index theirs (:name (current session))) (:sheet fresh)) :cursor cursor :anchor anchor :clashes clashes))))))

;; ----------------------------------------------------------------- selecting

(defn rect [{[r c] :cursor [r' c'] :anchor}] [(min r r') (min c c') (max r r') (max c c')])

(def ^:private last-used (atom nil)) ; asked for on every frame, the cells rarely changed since
(defn used "The last row and column with content." [{:keys [sheet now]}]
  (let [cells (:cells now) [seen-cells seen-sheet at] @last-used]
    (if (and at (identical? cells seen-cells) (= sheet seen-sheet)) at
        (let [at (reduce-kv (fn [[r k :as at] id cell] (if (and (= sheet (c/sheet id)) (or (b/content cell) (:part cell))) [(max r (c/row id)) (max k (c/col id))] at)) [0 0] cells)]
          (reset! last-used [cells sheet at]) at))))

(defn within "The selection as far as the sheet is used, whole rows and columns are long." [session]
  (let [[r0 c0 r1 c1 :as at] (rect session)]
    (if (and (< r1 b/max-row) (< c1 b/max-col)) at
        (let [[ur uc] (used session)] [r0 c0 (if (>= r1 b/max-row) (max r0 ur) r1) (if (>= c1 b/max-col) (max c0 uc) c1)]))))

(defn ids [{:keys [sheet] :as session}]
  (let [[r0 c0 r1 c1] (within session)] (for [r (range r0 (inc r1)) k (range c0 (inc c1))] (c/pack sheet r k))))

(defn filled "The selected cells that have something in them." [{:keys [sheet now] :as session}]
  (let [[r0 c0 r1 c1 :as at] (within session)]
    (if (> (* (- (inc r1) r0) (- (inc c1) c0)) (count (:cells now)))
      (sort (for [id (keys (:cells now)) :when (and (= sheet (c/sheet id)) (b/inside? at (c/row id) (c/col id)))] id))
      (filter #(contains? (:cells now) %) (ids session)))))

(defn summary "Sum, average and count of the selected numbers." [{:keys [now] :as session}]
  (let [[r0 c0 r1 c1] (within session) ns (when-not (= [r0 c0] [r1 c1]) (keep #(let [v (b/value now %)] (when (= :num (:t v)) (:v v))) (filled session)))]
    (when (next ns) {:sum (reduce + ns) :count (count ns) :average (/ (reduce + ns) (count ns))})))

(defn block "The filled cells around a cell, as when Excel guesses a list." [{:keys [now sheet]} [r k]]
  (let [full? (fn [r k] (and (<= 0 r) (<= 0 k) (not= :blank (:t (b/value now (c/pack sheet r k))))))]
    (loop [[r0 c0 r1 c1 :as at] [r k r k]]
      (let [next [(if (some #(full? (dec r0) %) (range (max 0 (dec c0)) (+ 2 c1))) (dec r0) r0) (if (some #(full? % (dec c0)) (range (max 0 (dec r0)) (+ 2 r1))) (dec c0) c0)
                  (if (some #(full? (inc r1) %) (range (max 0 (dec c0)) (+ 2 c1))) (inc r1) r1) (if (some #(full? % (inc c1)) (range (max 0 (dec r0)) (+ 2 r1))) (inc c1) c1)]]
        (if (= next at) at (recur next))))))

(defn headed? "Whether the first row of an area names its columns." [{:keys [now sheet]} [r0 c0 r1 c1]]
  (let [t #(:t (b/value now (c/pack sheet %1 %2)))]
    (and (< r0 r1) (every? #(= :str (t r0 %)) (range c0 (inc c1)))
         (boolean (some #(or (#{:num :bool} (t (inc r0) %)) (:bold (b/style-of now (get-in now [:cells (c/pack sheet r0 %)])))) (range c0 (inc c1)))))))

(defn find-next "The next cell that shows `text`, after the active one." [{:keys [now anchor sheet] :as session} text back?]
  (let [text (str/lower-case text) at (c/pack sheet (first anchor) (second anchor))
        hits (sort (for [[id cell] (:cells now) :when (and (not (:hidden (nth (:sheets now) (c/sheet id)))) (or (b/content cell) (:part cell))
                                                           (or (str/includes? (str/lower-case (b/shown now id)) text) (str/includes? (str/lower-case (str (:f cell))) text)))] id))
        next (if back? (or (last (filter #(< % at) hits)) (last hits)) (or (first (filter #(> % at) hits)) (first hits)))]
    {:count (count hits) :position (when next (inc (count (filter #(< % next) hits))))
     :session (if next (assoc session :sheet (c/sheet next) :anchor [(c/row next) (c/col next)] :cursor [(c/row next) (c/col next)]) session)}))

(defn replace-text "Replace text in the given cells, in formulas too." [session ids from to]
  (let [pattern (re-pattern (str "(?i)" (str/replace from #"[.*+?^${}()|\[\]\\]" "\\\\$0")))
        #?@(:cljs [pattern (js/RegExp. (str/replace from (js/RegExp. "[.*+?^${}()|[\\]\\\\]" "g") "\\$&") "gi")])
        swap #?(:clj #(str/replace % pattern (java.util.regex.Matcher/quoteReplacement to)) :cljs #(.replace % pattern (fn [] to)))]
    (change session (into {} (keep (fn [id] (let [c (cell session id) old (when-not (b/fixed? c) (b/typed (:now session) id)) new (some-> old swap)]
                                              (when (not= old new) [id (dissoc (let [e (b/entered new (b/format-of (:now session) c))] (if (b/problem e) (b/content c) e)) :look)])))) ids))))

;; ------------------------------------------------------- styles and copying

(defn- restyle-cells [session style] (change session (into {} (map (fn [id] [id (assoc (b/content (cell session id)) :look style)])) (ids session))))
(defn restyle [session style]
  (if (> (let [[r0 c0 r1 c1] (within session)] (* (- (inc r1) r0) (- (inc c1) c0))) b/max-cells) (assoc session :problem "Select fewer cells to format at once.")
      (restyle-cells session style)))

(defn copied "A cell as it is pasted elsewhere, with its look." [{:keys [now]} from to there]
  (let [{:keys [f v] :as source} (get-in now [:cells from]) style (b/style-of now source)]
    (assoc (cond f (b/translate f from to) (some? v) {:v v} (:part source) (let [x (b/value now from)] (if (#{:num :str :bool} (:t x)) {:v (:v x)} {})) :else {})
           :look (merge (zipmap (keys there) (repeat nil)) style))))

(defn move-cells
  "Cut and paste on one sheet. Formulas that read the moved cells follow them."
  [{:keys [sheet now] :as session} [r0 c0 r1 c1 :as from] [r k]]
  (let [name (:name (current session)) rows (- r r0) cols (- k c0) change {:op :move :sheet name :area from :to name :rows rows :cols cols}
        names (mapv :name (:sheets now)) source (for [r (range r0 (inc r1)) k (range c0 (inc c1))] (c/pack sheet r k))
        told (into {} (keep (fn [[id {:keys [f] :as cell}]]
                              (when f (let [f' (try (adjust/formula f (names (c/sheet id)) change) (catch #?(:clj Exception :cljs :default) _ f))] (when (not= f f') [id {:f f'}]))))) (:cells now))
        blank (fn [id] {:look (zipmap (keys (b/style-of now (get-in now [:cells id]))) (repeat nil))})
        to #(c/pack sheet (+ (c/row %) rows) (+ (c/col %) cols))]
    (if (some #(b/fixed? (cell session %)) source) (assoc session :problem "Array formulas cannot be moved.")
        (assoc (is.simm.sheet.session/change session
                       (merge told (into {} (map (juxt identity blank)) source)
                              (into {} (map (fn [id] [(to id) (merge (or (told id) (b/content (cell session id)))
                                                                     {:look (merge (:look (blank (to id))) (b/style-of now (cell session id)))})])) source)))
               :anchor [r k] :cursor [(+ r1 rows) (+ c1 cols)]))))

(defn- step [xs] (when (and (> (count xs) 1) (every? number? xs)) (/ (- (last xs) (first xs)) (dec (count xs)))))

(defn fill
  "Continue the cells from [r0 c0] to [r1 c1] down or to the right, up to
   `end`. Two or more numbers continue as a series, everything else repeats."
  [{:keys [sheet now] :as session} [r0 c0 r1 c1] down? end]
  (let [at #(c/pack sheet %1 %2) size (inc (- (if down? r1 c1) (if down? r0 c0))) date? #(b/date-format? (b/format-of now (cell session %)))]
    (change session
            (into {} (for [line (if down? (range c0 (inc c1)) (range r0 (inc r1)))
                           :let [id #(if down? (at % line) (at line %)) from (if down? r0 c0)
                                 source (mapv #(id (+ from %)) (range size)) vs (mapv #(:v (cell session %)) source)
                                 by (or (step vs) (when (and (= 1 size) (number? (first vs)) (date? (first source))) 1))]
                           to (range (+ from size) (inc end))]
                       [(id to) (cond-> (copied session (nth source (mod (- to from) size)) (id to) (b/style-of now (cell session (id to))))
                                  by (assoc :v #?(:clj (Double/parseDouble (b/general (+ (first vs) (* by (- to from))))) :cljs (js/parseFloat (b/general (+ (first vs) (* by (- to from))))))))])))))

;; ----------------------------------------------------------------- clipboard

(defn to-text [rows]
  (str/join "\n" (map (fn [row] (str/join "\t" (map #(if (re-find #"[\t\n\"]" %) (str "\"" (str/replace % "\"" "\"\"") "\"") %) row))) rows)))

(defn from-text "Rows of tab-separated text, as spreadsheets put it on the clipboard." [text]
  (let [text (str/replace (str/replace text "\r\n" "\n") #"\n$" "") n (count text)]
    (loop [i 0 cell "" row [] rows [] quoted? false]
      (if (= i n) (conj rows (conj row cell))
        (let [ch (subs text i (inc i))]
          (cond
            quoted? (if (= "\"" ch) (if (and (< (inc i) n) (= "\"" (subs text (inc i) (+ i 2)))) (recur (+ i 2) (str cell "\"") row rows true) (recur (inc i) cell row rows false))
                        (recur (inc i) (str cell ch) row rows true))
            (and (= "\"" ch) (= "" cell)) (recur (inc i) cell row rows true)
            (= "\t" ch) (recur (inc i) "" (conj row cell) rows false)
            (= "\n" ch) (recur (inc i) "" [] (conj rows (conj row cell)) false)
            :else (recur (inc i) (str cell ch) row rows false)))))))
