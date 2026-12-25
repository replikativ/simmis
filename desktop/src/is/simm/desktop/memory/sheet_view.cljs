(ns is.simm.desktop.memory.sheet-view
  "The grid of a workbook. Like the source editor it is a foreign view: its
   element owns the selection, keyboard, clipboard and dragging, and reports to
   its owner by events. What it shows is in sheet-grid and sheet-bar.
   The session with unsaved edits is an atom the owner may keep, so that it
   survives closing the tab."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.sheet-bar :as bar]
            [is.simm.desktop.memory.sheet-grid :as grid]
            [is.simm.desktop.memory.sheet-paint :as paint :refer [make head side]]
            [is.simm.sheet.book :as b]
            [is.simm.sheet.session :as s]
            [is.simm.sheet.simulate :as sim]
            [rechentafel.cell :as c]
            [rechentafel.functions :as functions]))

(def ^:private max-commands 10000)
(def ^:private runs 5000)

(defn- emit-raw! [^js el request value] (.dispatchEvent el (js/CustomEvent. "input" #js {:bubbles true :composed true :detail #js {:request request :value value}})))

(declare commit! begin! around released save! latest!)

;; ------------------------------------------------------------------- drawing

(defn- fields! "What the two fields show, unless something is being typed there." [^js el]
  (let [{:keys [name formula]} (.-parts el) {:keys [sheet now anchor] :as session} @(.-session el) [r0 c0 r1 c1] (s/rect session) put! (fn [^js i v] (when (not= v (.-value i)) (set! (.-value i) v)))]
    (when-not (.-editing el) (put! formula (b/typed now (c/pack sheet (first anchor) (second anchor)))))
    (when-not (identical? name (.-activeElement js/document))
      (put! name (cond (and (= 0 r0) (= r1 b/max-row)) (b/span-text :col c0 c1) (and (= 0 c0) (= c1 b/max-col)) (b/span-text :row r0 r1) :else (b/area-text [r0 c0 r1 c1]))))))
(defn- frame [^js el] (merge (grid/frame el) (around el)))
(defn- paint! [^js el] ((:show! (.-view el)) (frame el)))
(defn- draw! [^js el]
  (when (and (.-session el) (.-isConnected el))
    (paint! el) (fields! el)
    (let [sheet (:sheet @(.-session el))]
      (when (not= sheet (.-tab el)) (set! (.-tab el) sheet) (some-> (.querySelector el ".sheet-tabs [aria-current]") (.scrollIntoView #js {:block "nearest" :inline "nearest"}))))))
(defn- schedule! [^js el]
  (when-not (.-frame el) (set! (.-frame el) (js/requestAnimationFrame #(do (set! (.-frame el) nil) (draw! el))))))
(defn- focus! [^js el] (.focus (:scroll (.-parts el)) #js {:preventScroll true}))
(defn- say! [^js el problem] (set! (.-problem el) problem) (schedule! el))

(defn- do! "Change the book, after taking what is being typed." [^js el f]
  (when (and (not (.-readonly el)) (not (.-inert el)) (commit! el)) (set! (.-problem el) nil) (swap! (.-session el) f) (focus! el)))
(defn- command! [^js el command] (do! el #(s/command % command)))

(defn- reveal! [^js el]
  (let [{:keys [scroll]} (.-parts el) session @(.-session el) {:keys [fr fc fx fy] :as geo} (paint/geometry el session) [r k] (:cursor session)
        [x y w h] (paint/extent geo [r k r k]) vw (- (.-clientWidth scroll) side) vh (- (.-clientHeight scroll) head)]
    (when (>= k fc) (cond (< x (+ fx (.-scrollLeft scroll))) (set! (.-scrollLeft scroll) (- x fx)) (> (+ x w) (+ (.-scrollLeft scroll) vw)) (set! (.-scrollLeft scroll) (- (+ x w) vw))))
    (when (>= r fr) (cond (< y (+ fy (.-scrollTop scroll))) (set! (.-scrollTop scroll) (- y fy)) (> (+ y h) (+ (.-scrollTop scroll) vh)) (set! (.-scrollTop scroll) (- (+ y h) vh))))))

(defn- select! [^js el [r k] extend?]
  (let [at [(max 0 (min b/max-row r)) (max 0 (min b/max-col k))]]
    (set! (.-problem el) nil) (set! (.-chart el) nil)
    (swap! (.-session el) (fn [s] (cond-> (dissoc (assoc s :cursor at) :problem) (not extend?) (assoc :anchor at))))
    ;; The page is as tall as the last visible row. Grow it before scrolling there.
    (paint! el) (reveal! el)))
(defn- area! [^js el sheet [r0 c0 r1 c1]]
  (set! (.-problem el) nil) (set! (.-chart el) nil) (swap! (.-session el) #(dissoc (assoc % :sheet sheet :anchor [r0 c0] :cursor [r1 c1]) :problem)) (paint! el))

(defn- step [^js el [r k] dr dk]
  ;; Hidden rows and columns are passed over, a merged cell counts as one.
  (let [session @(.-session el) {:keys [rows cols merged]} (paint/geometry el session) [_ _ r1 c1] (paint/merged-at merged r k)
        from [(if (and r1 (pos? dr)) r1 r) (if (and c1 (pos? dk)) c1 k)] shown? (fn [[r k]] (and (pos? ((:size rows) r)) (pos? ((:size cols) k))))]
    (loop [at (mapv + from [dr dk])] (cond (or (neg? (at 0)) (neg? (at 1)) (> (at 0) b/max-row) (> (at 1) b/max-col)) [r k] (shown? at) (let [[a b*] (paint/merged-at merged (at 0) (at 1))] (if a [a b*] at)) :else (recur (mapv + at [dr dk]))))))

;; --------------------------------------------------------------------- menus

(defn- menu! "Show a menu at a point or below an element. In `items`, [label command], nil is a line and false nothing." [^js el at kind more]
  (let [at (if (vector? at) at (let [box (.getBoundingClientRect at)] [(.-left box) (+ 4 (.-bottom box))]))
        items (when (= :menu kind) (reduce (fn [out i] (if (and (nil? i) (or (empty? out) (nil? (peek out)))) out (conj out i))) [] (remove false? more)))]
    (set! (.-menus el) (inc (or (.-menus el) 0)))
    (set! (.-menu el) (merge {:id (.-menus el) :at at :kind kind} (if items {:items items} more))) (draw! el)))

;; ------------------------------------------------------------------- actions

(defn- style! [^js el style] (do! el #(s/restyle % style)))
(defn- active-style [session] (let [[r k] (:anchor session)] (b/style-of (:now session) (s/cell session (c/pack (:sheet session) r k)))))
(defn- toggle! [^js el k] (style! el {k (not (k (active-style @(.-session el))))}))

(defn- borders! [^js el kind]
  (do! el (fn [{:keys [sheet] :as session}]
            (let [[r0 c0 r1 c1 :as at] (s/within session) edges {:top (fn [r _] (= r r0)) :bottom (fn [r _] (= r r1)) :left (fn [_ k] (= k c0)) :right (fn [_ k] (= k c1))}
                  look (fn [r k] (case kind :all (zipmap (keys edges) (repeat true)) :none (zipmap (keys edges) (repeat false)) :outline (into {} (for [[e on?] edges :when (on? r k)] [e true])) {kind (if ((edges kind) r k) true nil)}))
                  changes (for [r (range r0 (inc r1)) k (range c0 (inc c1)) :let [l (into {} (remove (comp nil? val)) (look r k))] :when (seq l)] [[r k] l])
                  ;; An edge belongs to both cells beside it.
                  beside (when (= kind :none) (concat (when (pos? r0) (for [k (range c0 (inc c1))] [[(dec r0) k] {:bottom false}])) (for [k (range c0 (inc c1))] [[(inc r1) k] {:top false}])
                                                      (when (pos? c0) (for [r (range r0 (inc r1))] [[r (dec c0)] {:right false}])) (for [r (range r0 (inc r1))] [[r (inc c1)] {:left false}])))
                  now (fn [[[r k] l]] (let [id (c/pack sheet r k)] [id (assoc (b/content (s/cell session id)) :look l)]))]
              (if (> (* (- (inc r1) r0) (- (inc c1) c0)) b/max-cells) (assoc session :problem "Select fewer cells to format at once.")
                  (s/change session (into {} (map now) (concat (filter (fn [[[r k]]] (s/cell session (c/pack sheet r k))) beside) changes))))))))

(defn- spans [session axis]
  (let [[r0 c0 r1 c1] (s/rect session) [a z] (if (= axis :row) [r0 r1] [c0 c1])] {:text (b/span-text axis a z) :count (- (inc z) a) :after (when (< z (if (= axis :row) b/max-row b/max-col)) (b/span-text axis (inc z) (+ (inc z) (- z a))))}))

(defn- fit! "Columns as wide as their longest text, rows by their content." [^js el axis]
  (let [{:keys [now sheet] :as session} @(.-session el) {:keys [text]} (spans session axis) {:keys [merged filter]} (s/current session) [_ c0 _ c1] (s/rect session)
        heading? #(when filter (and (= (c/row %) (first (:area filter))) (b/inside? (:area filter) (c/row %) (c/col %))))]
    (if (= axis :row) (command! el {:size text})
        (let [widths (reduce-kv (fn [m id cell] (let [k (c/col id) style (b/style-of now cell)] (if (and (= sheet (c/sheet id)) (<= c0 k c1) (not (paint/merged-at merged (c/row id) k)))
                                                                                                    (update m k (fnil max 0) (cond-> (if (:wrap style) 60 (paint/text-width (b/shown now id) style)) (heading? id) (+ 20))) m))) {} (:cells now))]
          (do! el (fn [session] (reduce (fn [s [k w]] (if (pos? w) (s/command s {:size (b/column k) :pixels (js/Math.round (max 24 (min 600 (+ w 14))))}) s)) session widths)))))))

(defn- listing "The rows to sort or filter: the selection, or the filled cells around the active one." [session]
  (let [{:keys [filter]} (s/current session) [r0 c0 r1 c1 :as at] (s/within session) single? (and (= r0 r1)) at (cond (and single? filter (b/inside? (:area filter) r0 c0)) (:area filter) single? (s/block session (:anchor session)) :else at)]
    {:area at :headed? (or (= at (:area filter)) (s/headed? session at))}))
(defn- sort! [^js el descending? column area]
  (do! el (fn [session] (let [{[r0 c0 r1 c1] :area :keys [headed?]} (or area (listing session)) k (max c0 (min c1 (or column (second (:anchor session)))))]
                          (if (= r0 r1) (assoc session :problem "Select the rows to sort.")
                              (s/command session (cond-> {:sort (b/area-text [(if headed? (inc r0) r0) c0 r1 c1]) :by (b/column k)} descending? (assoc :descending true))))))))
(defn- filter! [^js el]
  (do! el (fn [session] (if (:filter (s/current session)) (s/command session {:unfilter true})
                            (let [[r0 _ r1 :as at] (:area (listing session))] (if (= r0 r1) (assoc session :problem "Select a list with headings to filter.") (s/command session {:filter (b/area-text at)})))))))

(defn- filter-menu! [^js el at k]
  (let [{:keys [now sheet] :as session} @(.-session el) {[r0 c0 r1 c1 :as area] :area shown :shown} (:filter (s/current session)) before (get shown k)
        all (->> (range (inc r0) (inc r1)) (map #(c/pack sheet % k)) (sort-by #(let [{:keys [t v]} (b/value now %)] (case t :num [0 v ""] :str [1 0 (str/lower-case v)] :blank [3 0 ""] [2 0 (str v)]))) (map #(b/shown now %)) distinct vec)
        values (vec (take 1000 all))]
    (menu! el at :filter-menu {:column k :area area :values values :search "" :other? (= :other before) :more (when (> (count all) 1000) (count all)) :all (count all)
                               :on (if (set? before) (into #{} (filter before) values) (set values))})))
(defn- filter-by! [^js el k area all on]
  (if (empty? on) (say! el "Choose at least one value.")
      (command! el {:filter (b/area-text area) :column (b/column k) :values (if (= (count on) all) [] on)})))

(defn- choices-menu! [^js el at]
  (let [{:keys [now sheet] :as session} @(.-session el) [r k] (:anchor session) {:keys [values formula]} (some (fn [{:keys [areas] :as c}] (when (some #(b/inside? % r k) areas) c)) (:choices (s/current session)))
        refers (some (fn [[n f]] (when (= (str/lower-case n) (str/lower-case (str formula))) f)) (:names now)) values (or values (map #(b/shown now %) (b/reference now (or refers formula) sheet)))
        items (map (fn [v] [v [:enter v]]) (take 500 (distinct (remove str/blank? values))))]
    (menu! el at :menu (or (seq items) [["The list for this cell cannot be read." [:nothing]]]))))
(defn- enter! [^js el v]
  (do! el (fn [{:keys [now sheet anchor] :as session}] (let [id (c/pack sheet (first anchor) (second anchor))] (s/change session {id (b/entered v (b/format-of now (s/cell session id)))})))))

(defn- freeze! [^js el at] (command! el {:freeze (apply b/a1 at)}))
(defn- chart! [^js el type]
  (do! el (fn [session] (let [[r0 c0 r1 c1 :as at] (s/within session) [_ _ _ right :as at] (if (= [r0 c0] [r1 c1]) (s/block session [r0 c0]) at)] (s/command session {:chart type :data (b/area-text at) :at (b/a1 (first at) (min b/max-col (+ 2 right)))})))))
(defn- merge! [^js el]
  (let [session @(.-session el) [r0 c0 r1 c1 :as at] (s/within session) inside (some (fn [m] (when (or (b/inside? m r0 c0) (b/inside? at (m 0) (m 1))) m)) (:merged (s/current session)))]
    (command! el (if inside {:unmerge (b/area-text at)} {:merge (b/area-text at)}))))

(defn- total! "The sum of the numbers above, or to the left." [^js el]
  (when (commit! el)
    (let [{:keys [now sheet] :as session} @(.-session el) [r0 c0 r1 c1 :as at] (s/within session) num? (fn [r k] (and (<= 0 r) (<= 0 k) (= :num (:t (b/value now (c/pack sheet r k))))))]
      (if (not= [r0 c0] [r1 c1])
        (let [row (if (every? #(= :blank (:t (b/value now (c/pack sheet r1 %)))) (range c0 (inc c1))) r1 (inc r1)) last-row (dec row)]
          (do! el #(s/change % (into {} (for [k (range c0 (inc c1)) :when (some (fn [r] (num? r k)) (range r0 (inc last-row)))] [(c/pack sheet row k) {:f (str "=SUM(" (b/area-text [r0 k last-row k]) ")")}])))))
        (let [up (loop [r (dec r0)] (if (num? r c0) (recur (dec r)) (inc r))) left (loop [k (dec c0)] (if (num? r0 k) (recur (dec k)) (inc k)))]
          (when (begin! el (cond (< up r0) (str "=SUM(" (b/area-text [up c0 (dec r0) c0]) ")") (< left c0) (str "=SUM(" (b/area-text [r0 left r0 (dec c0)]) ")") :else "=SUM(")) (.focus (:editor (.-parts el)))))))))

(defn- find! "Show the row for finding, or look for what is in it." [^js el back?]
  (let [{:keys [find-text]} (.-parts el) text (.-value find-text) found! #(set! (.-finding el) {:open? true :found %})]
    (cond (not (:open? (.-finding el))) (do (found! nil) (draw! el) (.focus find-text) (.select find-text))
          (= "" text) (do (found! nil) (draw! el) (.focus find-text))
          (commit! el) (let [{:keys [count position session]} (s/find-next @(.-session el) text back?)]
                         (found! (if (zero? count) "Not found" (str position " of " count))) (reset! (.-session el) session) (draw! el) (reveal! el)))))
(defn- replace! [^js el all?]
  (let [{:keys [find-text replace-text]} (.-parts el) from (.-value find-text) {:keys [now sheet anchor]} @(.-session el)]
    (when (not= "" from)
      (let [active (c/pack sheet (first anchor) (second anchor)) ids (if all? (vec (keys (:cells now))) [active]) before now]
        (do! el #(s/replace-text % ids from (.-value replace-text)))
        (let [now (:now @(.-session el)) n (count (remove #(= (b/content (get-in now [:cells %])) (b/content (get-in before [:cells %]))) ids))]
          (if all? (do (set! (.-finding el) {:open? true :found (str n " replaced")}) (draw! el)) (find! el false)))
        (.focus find-text)))))

(defn- structure-items [^js el axis]
  (let [session @(.-session el) {:keys [text count after]} (spans session axis) row? (= axis :row) thing (str (if row? "row" "column") (when (> count 1) "s")) n (if (> count 1) (str count " ") "") a (if row? :heights :widths) [r0 c0 r1 c1] (s/rect session)
        hidden (for [[k v] (a (s/current session)) :when (and (zero? v) (<= (dec (if row? r0 c0)) k (inc (if row? r1 c1))))] k)]
    (if (> count (if row? 5000 200)) []
        [[(str "Insert " n thing (if row? " above" " to the left")) [:command {:insert text}]] (if after [(str "Insert " n thing (if row? " below" " to the right")) [:command {:insert after}]] false)
         [(str "Delete " n thing) [:command {:delete text}]] [(str "Hide " thing) [:command {:size text :pixels 0}]]
         (if (seq hidden) [(str "Show hidden " (if row? "rows" "columns")) [:show-hidden axis (vec hidden)]] false)
         [(if row? "Fit height" "Fit width") [:fit axis]]])))
(defn- show-hidden! [^js el axis hidden]
  (do! el (fn [s] (let [{:keys [height width]} (s/current s)] (reduce (fn [s k] (s/command s {:size (b/span-text axis k k) :pixels (if (= :row axis) height width)})) s hidden)))))
(defn- clear! [^js el] (do! el #(s/change % (into {} (map (fn [id] [id {}])) (s/filled %)))))
(defn- plain! [^js el] (do! el (fn [session] (s/change session (into {} (map (fn [id] (let [cell (s/cell session id)] [id (assoc (b/content cell) :look (zipmap (keys (b/style-of (:now session) cell)) (repeat nil)))]))) (s/filled session))))))

(defn- data-items [^js el]
  (let [session @(.-session el) {:keys [filter frozen]} (s/current session)]
    [["Sort first to last" [:sort false nil nil]] ["Sort last to first" [:sort true nil nil]] [(if filter "Remove filter" "Filter") [:filter-list]] nil
     ["Freeze top row" [:freeze [1 0]]] ["Freeze first column" [:freeze [0 1]]] ["Freeze above and left of this cell" [:freeze (:anchor session)]] (if frozen ["Unfreeze" [:freeze [0 0]]] false)]))
(defn- released "Do it when no button is down. A small window closes when one goes up." [^js event f]
  (if (zero? (or (.-buttons event) 0)) (f) (.addEventListener js/window "pointerup" #(js/setTimeout f 0) #js {:once true})))
(defn- context! [^js el ^js event]
  (.preventDefault event)
  (when (commit! el)
    (let [at [(.-clientX event) (.-clientY event)] {:keys [head-row? head-col? chart cell]} (.-hit el) link (:link cell)]
      (when-not (.-readonly el)
        (released event (fn [] (menu! el at :menu (cond chart [["Remove chart" [:command {:remove-chart chart}]]]
                           (and head-row? (not head-col?)) (structure-items el :row)
                           (and head-col? (not head-row?)) (concat (structure-items el :col) [nil] (take 2 (data-items el)))
                           :else (concat [(if link ["Open link" [:open link]] false) nil] (take 3 (structure-items el :row)) [nil] (take 3 (structure-items el :col)) [nil ["Clear content" [:clear]] ["Clear formatting" [:plain]] nil] (data-items el))))))))))

(defn- renamed! [^js el name]
  (when (.-renaming el)
    (set! (.-renaming el) false) (draw! el)
    (let [name (some-> name str/trim)] (if (or (nil? name) (= "" name) (= name (:name (s/current @(.-session el))))) (focus! el) (command! el {:rename name})))))
(defn- show-sheet! [^js el i] (when (commit! el) (area! el i [0 0 0 0]) (.scrollTo (:scroll (.-parts el)) 0 0)))
(defn- sheet-menu! [^js el at i]
  (when-not (.-readonly el)
    (when (not= i (:sheet @(.-session el))) (show-sheet! el i))
    (let [n (count (:sheets (:now @(.-session el))))]
      (menu! el at :menu [["Rename" [:rename]] (if (pos? i) ["Move left" [:command {:position (dec i)}]] false) (if (< i (dec n)) ["Move right" [:command {:position (inc i)}]] false) nil ["Delete" [:remove-sheet]]]))))

;; ------------------------------------------------------------ bar and footer

(defn- commands-of [^js el session]
  (let [now (:now session)] (when-not (identical? now (first (.-counted el))) (set! (.-counted el) [now (s/edits session)])) (second (.-counted el))))

(defn- status "One line about the workbook or the active cell." [^js el session changed stale?]
  (let [{:keys [now sheet differs clashes] [r k] :anchor} session id (c/pack sheet r k) cell (get-in now [:cells id]) problem (or (.-problem el) (:problem session)) several #(if (= 1 %1) %2 %3)]
    (cond problem {:text problem :problem? true}
          (and stale? (pos? changed)) {:text "This Memory has a newer revision."}
          (> changed max-commands) {:text "Too many changes to save at once. Undo some, up to 10,000 fit."}
          (:part cell) {:text "Part of an array formula. It cannot be changed here."}
          (:to cell) {:text "An array formula. It cannot be changed here."}
          (and (pos? changed) (pos? (or clashes 0))) {:text (str clashes (several clashes " of your cells also changed in the newer revision. Yours is shown." " of your cells also changed in the newer revision. Yours are shown."))}
          (pos? changed) {:text (str changed (several changed " change" " changes") " not saved")}
          (some #{id} differs) {:text "Excel stored a different result for this cell." :go? true}
          (seq differs) {:text (str (count differs) (several (count differs) " result differs" " results differ") " from what Excel stored") :go? true}
          (.-readonly el) {:text "View only"}
          :else {:text ""})))

(defn- what-if "What the panel for simulations shows." [^js el {:keys [now sheet] [r k] :anchor}]
  (let [{:keys [open? results wb progress]} (.-sim el)]
    (if-not open? {}
            (let [lines (map #(assoc % :format (when (:id %) (b/format-of now (get-in now [:cells (:id %)])))) (sim/plan now)) of (fn [kind] (filterv #(= kind (:kind %)) lines)) usable (fn [kind] (some #(and (= kind (:kind %)) (not (:problem %))) lines))
                  cell (c/pack sheet r k) shown (fn [line k side] (assoc line k (when-let [id (b/sheet-index now sim/sheet-name)] (b/typed now (c/pack id (:row line) side))))) found (into {} (map (juxt :id identity)) results)]
              {:open? true :editable? (not (.-readonly el)) :inputs (mapv #(-> % (shown :low 3) (shown :high 5)) (of :uncertain))
               :results (mapv #(merge (or (found (:id %)) {:runs 0 :failed 0}) %) (of :result))
               :active {:ref (b/a1 r k) :kind (when (= :num (:t (b/value now cell))) (if (get-in now [:cells cell :f]) :formula :number))}
               :progress progress :ran? (boolean (and results (every? #(found (:id %)) (of :result)))) :stale? (not (identical? wb (:wb now))) :runs runs :ready? (boolean (and (usable :uncertain) (usable :result)))}))))

(defn- around* [^js el]
  (let [session @(.-session el) {:keys [sheet now past future revision] [r k] :anchor} session cell (s/cell session (c/pack sheet r k)) {:keys [format] :as style} (b/style-of now cell) editable? (not (.-readonly el))
        changed (count (commands-of el session)) stale? (not= revision (.getAttribute el "data-head")) {:keys [unseen]} (s/current session)]
    {:bar {:status (status el session changed stale?) :changed? (pos? changed) :save? (not (or stale? (.-inert el) (> changed max-commands))) :newer? (and stale? (pos? changed)) :fixed? (or (not editable?) (b/fixed? cell))}
     :tools {:editable? editable? :undo? (boolean (seq past)) :redo? (boolean (seq future)) :style (select-keys style [:format :size :bold :italic :underline :strike :align :wrap])
             :example (when format (b/shown-value {:t :num :v (if (b/date-format? format) 46380.5 1234.5)} format))}
     :finding (assoc (or (.-finding el) {}) :editable? editable?)
     :foot {:tabs (into [] (keep-indexed (fn [i s] (when-not (:hidden s) {:index i :name (:name s) :on? (= i sheet)}))) (:sheets now)) :renaming (boolean (.-renaming el)) :editable? editable?
            :total (str (when-let [{:keys [sum average count]} (s/summary session)] (str "Sum " (b/general sum) "   Average " (b/general average) "   Count " count))
                        (when (pos? (or unseen 0)) (str "   " unseen (if (= 1 unseen) " drawing not shown" " drawings not shown"))))}
     :menu (.-menu el) :simulation (what-if el session)}))
(defn- around "What the rows around the cells show. Scrolling does not change it." [^js el]
  (let [basis [@(.-session el) (.-problem el) (.-inert el) (.getAttribute el "data-head") (.-finding el) (.-renaming el) (.-menu el) (.-sim el)] ^js seen (.-around el)]
    (if (and seen (every? true? (map #(or (identical? %1 %2) (= %1 %2)) basis (.-basis seen)))) (.-shown seen)
        (let [shown (around* el)] (set! (.-around el) #js {:basis basis :shown shown}) shown))))

;; ------------------------------------------------------------------- editing

(defn- suggest! "Functions that begin with what is being typed." [^js el input]
  (let [before (subs (.-value input) 0 (.-selectionStart input)) [_ part] (when (str/starts-with? before "=") (re-find #"(?:^=|[=(,;:+\-*/^&<> ])([A-Za-z][A-Za-z0-9.]*)$" before))
        names (when part (take 8 (filter #(str/starts-with? % (str/upper-case part)) (functions/registered-names))))]
    (set! (.-suggested el) (when (seq names) {:names (vec names) :at 0 :part part :input input})) (paint! el)))
(defn- move-suggestion! [^js el by]
  (let [{:keys [names at] :as suggested} (.-suggested el)] (set! (.-suggested el) (assoc suggested :at (mod (+ at by) (count names)))) (paint! el)))
(defn- mirror! [^js el input] (let [{:keys [editor formula]} (.-parts el)] (set! (.-value (if (identical? input formula) editor formula)) (.-value input))))
(defn- take-suggestion! [^js el name]
  (let [{:keys [part input]} (.-suggested el) v (.-value input) at (.-selectionStart input) from (- at (count part)) text (str name "(")]
    (set! (.-value input) (str (subs v 0 from) text (subs v at))) (.focus input) (.setSelectionRange input (+ from (count text)) (+ from (count text))) (mirror! el input) (suggest! el input)))

(defn- begin! [^js el text]
  (let [{:keys [sheet] [r k] :anchor :as session} @(.-session el) merged (paint/merged-at (:merged (s/current session)) r k) [r k] (or (when merged (subvec merged 0 2)) [r k]) id (c/pack sheet r k) {:keys [editor formula]} (.-parts el)]
    (when-not (or (.-readonly el) (.-inert el) (.-chart el) (b/fixed? (s/cell session id)))
      (set! (.-editing el) [r k]) (set! (.-pick el) nil) (set! (.-problem el) nil) (set! (.-quick el) (some? text)) (set! (.-cutting el) nil)
      (set! (.-value editor) (or text (b/typed (:now session) id)))
      (set! (.-value formula) (.-value editor)) (draw! el) true)))

(defn- end! [^js el] (doseq [k ["editing" "pick" "suggested"]] (unchecked-set el k nil)) (schedule! el))

(defn- commit! "Take what is being typed. False when it cannot be taken." [^js el]
  (if-let [[r k] (.-editing el)]
    (let [session (.-session el) id (c/pack (:sheet @session) r k) cell (s/cell @session id) text (.-value (:editor (.-parts el)))]
      ;; A formula lacks its last parenthesis more often than not.
      (if (= text (b/typed (:now @session) id)) (do (set! (.-problem el) nil) (end! el) true)
          (let [open (- (count (re-seq #"\(" text)) (count (re-seq #"\)" text))) text (if (and (str/starts-with? text "=") (pos? open) (nil? (b/problem {:f (str text (apply str (repeat open ")")))}))) (str text (apply str (repeat open ")"))) text)
                new (cond-> (b/entered text (b/format-of (:now @session) cell)) (str/includes? text "\n") (assoc-in [:look :wrap] true)) problem (b/problem new) after (when-not problem (s/change @session {id new}))]
            (if-let [problem (or problem (:problem after))] (do (set! (.-problem el) problem) (draw! el) false)
                    (do (set! (.-problem el) nil) (end! el) (reset! session after) true)))))
    true))

(defn- leave! [^js el dr dk]
  (when (commit! el) (focus! el) (select! el (step el (:anchor @(.-session el)) dr dk) false)))

(defn- jump "Ctrl and an arrow: to the edge of the block of filled cells." [{:keys [sheet now cursor] :as session} dr dk]
  (let [full? (fn [[r k]] (not= :blank (:t (b/value now (c/pack sheet r k))))) [ur uc] (s/used session)
        next-to (fn [[r k]] [(+ r dr) (+ k dk)]) ok? (fn [[r k]] (and (<= 0 r (max ur (first cursor))) (<= 0 k (max uc (second cursor)))))
        go (fn [p while?] (loop [p p] (let [n (next-to p)] (if (and (ok? n) (while? n)) (recur n) p)))) n (next-to cursor)]
    (cond (not (ok? n)) cursor
          (and (full? cursor) (full? n)) (go cursor full?)
          :else (let [p (go cursor (complement full?)) n (next-to p)] (if (ok? n) n p)))))

;; ----------------------------------------------------------------- clipboard

(defonce ^:private clip (atom nil)) ; what was last copied here, by its text

(defn- copy! [^js el ^js event cut?]
  (when-not (.-editing el)
    (let [{:keys [sheet now] :as session} @(.-session el) [r0 c0 r1 c1 :as at] (s/within session) text (s/to-text (for [r (range r0 (inc r1))] (for [k (range c0 (inc c1))] (b/shown now (c/pack sheet r k)))))]
      (.preventDefault event) (.setData (.-clipboardData event) "text/plain" text)
      (reset! clip {:text text :session session :rect at :cut (when (and cut? (not (.-readonly el))) (.-session el))})
      ;; What is cut stays until it is pasted.
      (set! (.-cutting el) (when (:cut @clip) {:sheet sheet :rect at})) (schedule! el))))

(defn- paste! [^js el ^js event]
  (when-not (or (.-editing el) (.-readonly el) (.-inert el))
    (.preventDefault event)
    (let [text (.getData (.-clipboardData event) "text/plain") {:keys [sheet now] :as session} @(.-session el) [r0 c0 r1 c1] (s/within session)
          {from :rect source :session cut :cut :as own} (when (= (str/replace text "\r\n" "\n") (:text @clip)) @clip)
          rows (if own (let [[a b* c d] from] (vec (for [r (range a (inc c))] (vec (for [k (range b* (inc d))] (c/pack (:sheet source) r k)))))) (s/from-text text)) h (count rows) w (apply max 1 (map count rows))
          ;; One cell fills the selection, a block repeats when it fits exactly.
          times (fn [size n] (if (and (not cut) (zero? (mod size n))) (quot size n) 1)) down (times (inc (- r1 r0)) h) across (times (inc (- c1 c0)) w)
          move? (and cut (identical? cut (.-session el))) stay {:anchor [r0 c0] :cursor [(min b/max-row (+ r0 (dec (* h down)))) (min b/max-col (+ c0 (dec (* w across))))]}]
      (cond (and (= "" text) (not own)) nil
            (> (* h w down across) b/max-cells) (say! el "This is too much to paste at once.")
            (and move? (= sheet (:sheet source))) (do! el #(s/move-cells % from [r0 c0]))
            :else (do! el (fn [session]
                            (let [pasted (into {} (for [dy (range down) dx (range across) [i row] (map-indexed vector rows) [j x] (map-indexed vector row) :let [r (+ r0 i (* dy h)) k (+ c0 j (* dx w))] :when (and (<= r b/max-row) (<= k b/max-col)) :let [id (c/pack sheet r k) there (s/cell session id)]]
                                                    [id (if own (s/copied source x id (b/style-of now there)) (b/entered x (b/format-of now there)))]))
                                  gone (when move? (into {} (map (fn [id] [id {:look (zipmap (keys (b/style-of now (s/cell session id))) (repeat nil))}])) (flatten rows)))]
                              (merge (s/change session (merge gone pasted)) stay)))))
      (when cut (reset! clip nil) (set! (.-cutting el) nil) (schedule! el)))))

;; ------------------------------------------------------------------- pointer

(defn- insert-reference! "Put a cell into the formula being typed, by pointing at it." [^js el from to]
  (let [{:keys [editor formula]} (.-parts el) v (.-value editor) [start end] (or (.-pick el) [(.-selectionStart editor) (.-selectionEnd editor)]) [r k] (map min from to) [r' k'] (map max from to) ref (b/area-text [r k r' k'])]
    (set! (.-value editor) (str (subs v 0 start) ref (subs v end))) (set! (.-value formula) (.-value editor))
    (set! (.-pick el) [start (+ start (count ref))]) (.setSelectionRange editor (+ start (count ref)) (+ start (count ref)))))
(defn- picking? [^js el]
  (when (.-editing el)
    (let [{:keys [editor]} (.-parts el) v (.-value editor)] (and (str/starts-with? v "=") (or (.-pick el) (re-find #"[=(,;:+\-*/^&<>]\s*$" (subs v 0 (.-selectionStart editor))))))))

(defn- hit [^js el ^js event]
  (let [{:keys [scroll]} (.-parts el) box (.getBoundingClientRect scroll) session @(.-session el) {:keys [rows cols fx fy]} (paint/geometry el session) target (.-target event) chart (when (.-closest target) (.closest target ".sheet-chart"))
        x (- (.-clientX event) (.-left box) side) y (- (.-clientY event) (.-top box) head)
        at [((:at rows) (max 0 (if (< y fy) y (+ y (.-scrollTop scroll))))) (min b/max-col ((:at cols) (max 0 (if (< x fx) x (+ x (.-scrollLeft scroll))))))]]
    {:head-row? (neg? x) :head-col? (neg? y) :at at :chart (when chart (js/parseInt (.getAttribute chart "data-index") 10)) :cell (s/cell session (c/pack (:sheet session) (at 0) (at 1)))}))

(defn- drag! [f done]
  (let [up (volatile! nil)]
    (vreset! up (fn [_] (.removeEventListener js/window "pointermove" f) (.removeEventListener js/window "pointerup" @up) (.removeEventListener js/window "pointercancel" @up) (when done (done))))
    (.addEventListener js/window "pointermove" f) (.addEventListener js/window "pointerup" @up) (.addEventListener js/window "pointercancel" @up)))

(defn- resize! "Drag the edge of a column or row. All selected ones get the same size." [^js el ^js event ^js grip]
  (let [axis (keyword (.getAttribute grip "data-axis")) i (js/parseInt (.getAttribute grip "data-index") 10) col? (= :col axis) session @(.-session el) [r0 c0 r1 c1] (s/rect session)
        [a z] (cond (and col? (= [0 b/max-row] [r0 r1]) (<= c0 i c1)) [c0 c1] (and (not col?) (= [0 b/max-col] [c0 c1]) (<= r0 i r1)) [r0 r1] :else [i i])
        size ((:size ((if col? :cols :rows) (paint/geometry el session))) i) at #(if col? (.-clientX %) (.-clientY %)) from (at event)]
    (drag! (fn [e] (let [px (js/Math.round (max (if col? 8 6) (min 1500 (+ size (- (at e) from)))))] (set! (.-sizing el) {:axis axis :px px :sizes (zipmap (range a (inc (min z (+ a 2000)))) (repeat px))}) (schedule! el)))
           (fn [] (when-let [{:keys [px]} (.-sizing el)] (set! (.-sizing el) nil) (command! el {:size (b/span-text axis a z) :pixels px})) (schedule! el)))))

(defn- pointer! [^js el ^js event]
  (let [{:keys [scroll editor suggest]} (.-parts el) target (.-target event) {:keys [at head-row? head-col? chart cell] :as found} (hit el event) box (.getBoundingClientRect scroll) class? #(.contains (.-classList target) %) right? (= 2 (.-button event)) session (.-session el)
        bar? (or (> (- (.-clientX event) (.-left box)) (.-clientWidth scroll)) (> (- (.-clientY event) (.-top box)) (.-clientHeight scroll)))]
    (set! (.-hit el) found)
    (cond
      (or bar? (identical? editor target) (= 1 (.-button event))) nil
      (.contains suggest target) (do (.preventDefault event) (take-suggestion! el (.getAttribute target "data-name")))
      (and (picking? el) (not head-row?) (not head-col?) (not right?)) (do (.preventDefault event) (insert-reference! el at at) (drag! #(insert-reference! el at (:at (hit el %))) nil))
      (not (commit! el)) (.preventDefault event)
      (class? "sheet-grip") (do (.preventDefault event) (when-not right? (resize! el event target)))
      (class? "sheet-arrow") (do (.preventDefault event) (let [column (js/parseInt (.getAttribute target "data-column") 10)
                                                               ;; The pointer going up would close it at once.
                                                               box (.getBoundingClientRect target) at [(.-left box) (.-bottom box)] open! #(if (class? "filter") (filter-menu! el at column) (choices-menu! el at))]
                                                           (released event open!)))
      chart (do (.preventDefault event) (focus! el) (set! (.-chart el) chart) (schedule! el))
      (class? "sheet-handle") (let [[r0 c0 r1 c1 :as area] (s/within @session)]
                                (.preventDefault event)
                                (drag! (fn [e] (let [[r k] (:at (hit el e)) down (max 0 (- r r1)) across (max 0 (- k c1))] (set! (.-filling el) (cond (= 0 down across) nil (>= down across) [r c1] :else [r1 k])) (schedule! el)))
                                       (fn [] (when-let [[r k] (.-filling el)]
                                                (set! (.-filling el) nil)
                                                (if (<= (* (- (inc (max r r1)) r0) (- (inc (max k c1)) c0)) b/max-cells)
                                                  (do! el #(-> % (s/fill area (> r r1) (if (> r r1) r k)) (assoc :anchor [r0 c0] :cursor [(max r r1) (max k c1)])))
                                                  (say! el "This is too much to fill at once.")))
                                         (schedule! el))))
      (or head-row? head-col?) (let [whole (fn [[r k] [r' k']] [(if head-col? 0 r) (if head-row? 0 k) (if head-col? b/max-row r') (if head-row? b/max-col k')]) [r0 c0 r1 c1] (s/rect @session) [r k] at
                                     inside? (and right? (if head-col? (and (= r1 b/max-row) (<= c0 k c1)) (and (= c1 b/max-col) (<= r0 r r1)))) from (if (.-shiftKey event) (:anchor @session) at)]
                                 (.preventDefault event) (focus! el)
                                 (when-not inside? (area! el (:sheet @session) (whole from at)) (when-not right? (drag! #(area! el (:sheet @session) (whole from (:at (hit el %)))) nil))))
      (and right? (let [[r0 c0 r1 c1] (s/rect @session)] (b/inside? [r0 c0 r1 c1] (at 0) (at 1)))) (do (.preventDefault event) (focus! el))
      (and (:link cell) (or (.-ctrlKey event) (.-metaKey event))) (js/window.open (:link cell) "_blank" "noopener")
      :else (do (.preventDefault event) (focus! el) (select! el at (.-shiftKey event)) (when-not right? (drag! #(select! el (:at (hit el %)) true) nil))))))

(defn- double! [^js el ^js event]
  (let [target (.-target event) {:keys [head-row? head-col? chart at]} (hit el event)]
    (cond (.-editing el) nil
          (.contains (.-classList target) "sheet-grip") (let [axis (keyword (.getAttribute target "data-axis")) i (js/parseInt (.getAttribute target "data-index") 10) [r0 c0 r1 c1] (s/rect @(.-session el))]
                                                          (when-not (if (= :col axis) (and (= r1 b/max-row) (<= c0 i c1)) (and (= c1 b/max-col) (<= r0 i r1))) (area! el (:sheet @(.-session el)) (if (= :col axis) [0 i b/max-row i] [i 0 i b/max-col])))
                                                          (fit! el axis))
          (or head-row? head-col? chart (some #(.contains (.-classList target) %) ["sheet-arrow" "sheet-handle"])) nil
          (and at (begin! el nil)) (.focus (:editor (.-parts el))))))

;; ---------------------------------------------------------------------- keys

(defn- key! [^js el ^js event]
  (let [{:keys [scroll editor]} (.-parts el) k (.-key event) mod? (or (.-ctrlKey event) (.-metaKey event)) shift? (.-shiftKey event) session (.-session el) stop! #(.preventDefault event)
        go (fn [dr dk] (stop!) (select! el (if mod? (jump @session dr dk) (step el (:cursor @session) dr dk)) shift?))
        page (max 1 (- (js/Math.floor (/ (.-clientHeight scroll) (:height (s/current @session)))) 3)) act (fn [f] (stop!) (do! el f))]
    (when (and @session (not (.-isComposing event)))
      (case k
        "ArrowDown" (go 1 0) "ArrowUp" (go -1 0) "ArrowRight" (go 0 1) "ArrowLeft" (go 0 -1)
        "PageDown" (do (stop!) (select! el (update (:cursor @session) 0 + page) shift?)) "PageUp" (do (stop!) (select! el (update (:cursor @session) 0 - page) shift?))
        "Home" (do (stop!) (select! el (if mod? [0 0] [(first (:cursor @session)) 0]) shift?)) "End" (do (stop!) (select! el (if mod? (s/used @session) [(first (:cursor @session)) (second (s/used @session))]) shift?))
        "Tab" (do (stop!) (select! el (step el (:anchor @session) 0 (if shift? -1 1)) false))
        "Enter" (do (stop!) (select! el (step el (:anchor @session) (if shift? -1 1) 0) false))
        "F2" (do (stop!) (when (begin! el nil) (.focus editor)))
        "Escape" (do (set! (.-cutting el) nil) (set! (.-chart el) nil) (reset! clip nil) (say! el nil))
        ("Delete" "Backspace") (do (stop!) (if-let [chart (.-chart el)] (do (set! (.-chart el) nil) (command! el {:remove-chart chart})) (clear! el)))
        (if mod?
          (case (str/lower-case k)
            "z" (act (if shift? s/redo s/undo)) "y" (act s/redo) "s" (do (stop!) (save! el)) "f" (do (stop!) (find! el false))
            "a" (do (stop!) (swap! session #(assoc % :anchor [0 0] :cursor (s/used %))))
            "b" (do (stop!) (toggle! el :bold)) "i" (do (stop!) (toggle! el :italic)) "u" (do (stop!) (toggle! el :underline))
            ("d" "r") (act (fn [s] (let [[r0 c0 r1 c1] (s/within s)] (if (= "d" k) (s/fill s [r0 c0 r0 c1] true r1) (s/fill s [r0 c0 r1 c0] false c1)))))
            nil)
          ;; The key itself goes on into the editor.
          (when (and (= 1 (count k)) (not (.-altKey event))) (when (begin! el "") (.focus editor))))))))

(defn- anchor-reference! "F4 goes through A1, $A$1, A$1, $A1." [^js el ^js input]
  (let [v (.-value input) at (.-selectionStart input)]
    (when-let [m (some (fn [m] (when (<= (.-index m) at (+ (.-index m) (count (aget m 0)))) m)) (es6-iterator-seq (.matchAll v (js/RegExp. "(\\$?)([A-Za-z]{1,3})(\\$?)(\\d+)" "g"))))]
      (let [[c* r*] (get {["" ""] ["$" "$"] ["$" "$"] ["" "$"] ["" "$"] ["$" ""]} [(aget m 1) (aget m 3)] ["" ""]) text (str c* (aget m 2) r* (aget m 4)) end (+ (.-index m) (count text))]
        (set! (.-value input) (str (subs v 0 (.-index m)) text (subs v (+ (.-index m) (count (aget m 0)))))) (.setSelectionRange input end end) (mirror! el input)))))

(defn- editor-key! [^js el ^js event]
  (when-not (.-isComposing event)
    (let [k (.-key event) input (.-target event) stop #(do (.preventDefault event) (.stopPropagation event)) in-cell? (identical? input (:editor (.-parts el))) suggested (.-suggested el)]
      (case k
        "Enter" (do (stop) (if (.-altKey event) (let [v (.-value input) at (.-selectionStart input)] (set! (.-value input) (str (subs v 0 at) "\n" (subs v (.-selectionEnd input)))) (.setSelectionRange input (inc at) (inc at)) (mirror! el input) (schedule! el))
                               (leave! el (if (.-shiftKey event) -1 1) 0)))
        "Tab" (do (stop) (if suggested (take-suggestion! el (nth (:names suggested) (:at suggested))) (leave! el 0 (if (.-shiftKey event) -1 1))))
        "Escape" (do (stop) (set! (.-problem el) nil) (end! el) (focus! el))
        "F4" (do (stop) (anchor-reference! el input))
        ("ArrowDown" "ArrowUp" "ArrowLeft" "ArrowRight")
        (cond (and suggested (#{"ArrowDown" "ArrowUp"} k)) (do (stop) (move-suggestion! el (if (= k "ArrowDown") 1 -1)))
              ;; After typing straight into a cell the arrows go on to the next one.
              (and in-cell? (.-quick el) (not (str/starts-with? (.-value input) "="))) (do (stop) (case k "ArrowDown" (leave! el 1 0) "ArrowUp" (leave! el -1 0) "ArrowLeft" (leave! el 0 -1) (leave! el 0 1))))
        (when (and (= "s" k) (or (.-ctrlKey event) (.-metaKey event))) (stop) (when (commit! el) (focus! el) (save! el)))))))

(defn- go-to! [^js el text]
  (let [text (str/trim text) {:keys [now sheet]} @(.-session el) named (some (fn [[n f]] (when (= (str/lower-case n) (str/lower-case text)) f)) (:names now)) [_ on ref] (re-matches #"=?(?:(.+)!)?([^!]+)" (or named text)) ref (str/upper-case (str/replace (or ref "") "$" ""))
        i (if on (b/sheet-index now (str/replace (str/replace on #"^'|'$" "") "''" "'")) sheet)
        area (try (if (re-matches #"[A-Z]+:[A-Z]+|\d+:\d+" ref) (let [[axis a z] (b/span ref)] (if (= :row axis) [a 0 z b/max-col] [0 a b/max-row z])) (b/area ref)) (catch :default _ nil))]
    (if (and i area (commit! el)) (do (area! el i (vec area)) (swap! (.-session el) (fn [s] (assoc s :anchor (vec (drop 2 area)) :cursor (vec (take 2 area))))) (paint! el) (reveal! el) (swap! (.-session el) (fn [s] (assoc s :anchor (vec (take 2 area)) :cursor (vec (drop 2 area))))) (focus! el))
        (say! el (str "There are no cells named " text ".")))))

;; ----------------------------------------------------------------- the element

(defn- save! [^js el]
  (when (commit! el)
    (let [edits (commands-of el @(.-session el))]
      (when (<= 1 (count edits) max-commands) (set! (.-saving el) true) (set! (.-refocus el) (.contains el (.-activeElement js/document))) (emit-raw! el "save" edits)))))
(defn- next-difference! [^js el]
  (let [{:keys [sheet differs] [r k] :anchor} @(.-session el) id (c/pack sheet r k) d (or (second (drop-while #(not= id %) differs)) (first differs))]
    (when d (area! el (c/sheet d) [(c/row d) (c/col d) (c/row d) (c/col d)]) (reveal! el))))
(defn- toolbar-menu! [^js el kind at]
  (let [edges [["All borders" :all] ["Outline" :outline] ["Top" :top] ["Bottom" :bottom] ["Left" :left] ["Right" :right] nil ["No borders" :none]] charts [["Columns" "column"] ["Bars" "bar"] ["Line" "line"] ["Area" "area"] ["Pie" "pie"] ["Points" "scatter"]]]
    (case kind
      (:ink :fill) (menu! el at :colors {:of kind :color (or (kind (active-style @(.-session el))) "#2563eb")})
      :sheet (sheet-menu! el at (:sheet @(.-session el)))
      (menu! el at :menu (case kind :cells (concat (structure-items el :row) [nil] (structure-items el :col)) :data (data-items el)
                               :borders (map #(when % [(first %) [:borders (second %)]]) edges) :chart (map (fn [[label k]] [label [:chart k]]) charts))))))

(defn- plan! "Change the list of the simulation. The panel keeps the keyboard." [^js el f]
  (when (and (not (.-readonly el)) (not (.-inert el)) (commit! el)) (set! (.-problem el) nil) (swap! (.-session el) s/act f)))
(defn- simulate! "Calculate in small portions, so that the page stays usable." [^js el]
  (let [{:keys [now]} @(.-session el) lines (filterv (complement :problem) (sim/plan now)) mine #js {} calculate (sim/runner now lines 1) show! (fn [more] (set! (.-sim el) (merge (.-sim el) more)) (schedule! el))]
    (set! (.-running el) mine)
    (letfn [(portion [done told]
              (when (identical? mine (.-running el))
                (let [until (+ 14 (js/performance.now))
                      done (loop [done done] (let [n (count done)] (if (or (>= n runs) (> (js/performance.now) until)) done (recur (into done (calculate n (min runs (+ n 10))))))))
                      at (js/performance.now) tell? (> (- at told) 400)]
                  (if (>= (count done) runs) (show! {:results (sim/report lines done) :wb (:wb now) :progress nil})
                      ;; The first runs already say something.
                      (do (when tell? (show! {:progress (/ (count done) runs) :results (sim/report lines done) :wb (:wb now)}))
                          (js/setTimeout #(portion done (if tell? at told)) 0))))))]
      (show! {:progress 0 :results nil})
      (portion [] (js/performance.now)))))
(defn- keep-results! [^js el]
  (let [{:keys [results]} (.-sim el)] (plan! el #(sim/keep-results % results)) (set! (.-sim el) (assoc (.-sim el) :wb (:wb (:now @(.-session el))))) (schedule! el)))

(defn- act! "Everything the rows and menus around the cells can ask for." [^js el [k x y z w] ^js event]
  (case k
    :pick (do (set! (.-menu el) nil) (focus! el) (draw! el) (act! el x event))
    :closed (when (= x (:id (.-menu el))) (set! (.-menu el) nil) (schedule! el))
    :menu (toolbar-menu! el x (.-currentTarget event))
    :command (command! el x) :style (style! el x) :undo (do! el s/undo) :redo (do! el s/redo) :merge (merge! el) :total (total! el) :borders (borders! el x) :chart (chart! el x)
    :decimals (style! el {:format (b/places (:format (active-style @(.-session el))) x)})
    :clear (clear! el) :plain (plain! el) :fit (fit! el x) :show-hidden (show-hidden! el x y) :freeze (freeze! el x) :sort (sort! el x y (when z {:area z :headed? true})) :enter (enter! el x)
    :filter-list (filter! el) :filter (do (set! (.-menu el) (merge (.-menu el) x)) (draw! el))
    :filter-by (let [all (:all (.-menu el))] (set! (.-menu el) nil) (filter-by! el x y all w))
    :find (find! el (boolean x)) :replace (replace! el x) :end-find (do (set! (.-finding el) nil) (draw! el) (focus! el))
    :find-key (case (.-key event) "Enter" (do (.preventDefault event) (if (= "find" (.. event -target -dataset -field)) (find! el (.-shiftKey event)) (replace! el false))) "Escape" (act! el [:end-find] event) nil)
    :sheet (when (not= x (:sheet @(.-session el))) (show-sheet! el x)) :add-sheet (do! el s/add-sheet)
    :sheet-menu (let [at [(.-clientX event) (.-clientY event)]] (.preventDefault event) (released event #(sheet-menu! el at x)))
    :rename (when-not (.-readonly el) (set! (.-renaming el) true) (draw! el)) :renamed (renamed! el x)
    :remove-sheet (when (js/confirm (str "Delete the sheet " (:name (s/current @(.-session el))) "?")) (command! el {:remove true}))
    :simulate (do (set! (.-sim el) (update (or (.-sim el) {}) :open? not)) (draw! el))
    :mark (let [{:keys [sheet] [r k] :anchor} @(.-session el)] (plan! el #(sim/mark % (c/pack sheet r k) x))) :unmark (plan! el #(sim/unmark % x)) :bound (plan! el #(sim/bound % x y z))
    :run (simulate! el) :keep-results (keep-results! el)
    :open (js/window.open x "_blank" "noopener") :next-difference (next-difference! el)
    :save (save! el) :latest (latest! el) :discard (when (js/confirm "Discard all changes to this workbook?") (end! el) (swap! (.-session el) s/discard))
    :go-to (case (.-key event) "Enter" (do (.preventDefault event) (go-to! el (.. event -target -value))) "Escape" (focus! el) nil)
    :shown (schedule! el)
    nil)
  nil)

(defn- typing! [^js el ^js input]
  (.addEventListener input "keydown" #(editor-key! el %))
  (.addEventListener input "input" (fn [_] (set! (.-pick el) nil) (mirror! el input) (suggest! el input))))

(defn- build! [^js el]
  (.replaceChildren el)
  (set! (.-parts el) nil)
  (set! (.-view el) (bar/mount! el (frame el) (fn [command event] (act! el command event))))
  (let [part #(.querySelector el %) scroll (part ".sheet-scroll") formula (part ".sheet-formula") editor (part ".sheet-editor")]
    (set! (.-parts el) {:root (part ".sheet-root") :scroll scroll :name (part ".sheet-name") :formula formula :editor editor :suggest (part ".sheet-suggest")
                        :find-text (part "[data-field=find]") :replace-text (part "[data-field=replace]")})
    (.addEventListener scroll "scroll" #(schedule! el)) (.addEventListener scroll "pointerdown" #(pointer! el %)) (.addEventListener scroll "dblclick" #(double! el %)) (.addEventListener scroll "contextmenu" #(context! el %))
    (.addEventListener scroll "keydown" #(when (identical? scroll (.-target %)) (key! el %)))
    (.addEventListener scroll "copy" #(copy! el % false)) (.addEventListener scroll "cut" #(copy! el % true)) (.addEventListener scroll "paste" #(paste! el %))
    ;; Typing is private to the grid. Its owner hears about finished edits only.
    (doseq [kind ["input" "change"]] (.addEventListener (:root (.-parts el)) kind #(.stopPropagation %)))
    (typing! el formula) (typing! el editor)
    (.addEventListener formula "focus" #(when-not (.-editing el) (let [v (.-value formula)] (when (begin! el nil) (set! (.-value formula) v)))))))

(defn- lock! "Locked while a save runs, and after it until the saved revision opens." [^js el]
  (let [busy? (= "true" (.getAttribute el "data-busy")) held? (= "true" (.getAttribute el "data-held"))]
    (when (and held? (not busy?)) (set! (.-saving el) false))
    (set! (.-inert el) (or busy? (and (true? (.-saving el)) (not held?))))
    (when (and (.-refocus el) (.-session el) (not (.-inert el)) (not (.-saving el)))
      (set! (.-refocus el) false) (when (identical? (.-body js/document) (.-activeElement js/document)) (focus! el)))))

(defn- attach! [^js el session]
  (when (and session (.-isConnected el))
    (set! (.-readonly el) (= "true" (.getAttribute el "data-read-only"))) (set! (.-saving el) false) (set! (.-inert el) (= "true" (.getAttribute el "data-busy")))
    (doseq [k ["editing" "running" "around" "menu" "finding" "renaming" "tab" "geo" "drawn" "chart" "cutting" "problem" "suggested" "sizing" "filling"]] (unchecked-set el k nil))
    (set! (.-session el) session)
    (build! el)
    (set! (.-held el) (boolean (seq (s/edits @session))))
    (when-let [{:keys [path name at]} (.-place el)]
      (when-let [i (when (and (= path (.getAttribute el "aria-label")) (not (.-held el))) (b/sheet-index (:now @session) name))]
        (swap! session merge at {:sheet i})))
    (add-watch session el (fn [_ _ old new]
                            (when-not (identical? (:now old) (:now new))
                              (let [held? (boolean (seq (commands-of el new)))]
                                (when (not= held? (.-held el)) (set! (.-held el) held?) (emit-raw! el (if held? "hold" "release") session))))
                            (schedule! el)))
    (set! (.-observer el) (doto (js/ResizeObserver. #(schedule! el)) (.observe (:scroll (.-parts el)))))
    (set! (.-themes el) (doto (js/MutationObserver. #(schedule! el)) (.observe (.-documentElement js/document) #js {:attributes true :attributeFilter #js ["data-theme" "class" "style"]})))
    (set! (.-scheme el) #(schedule! el)) (.addEventListener (js/matchMedia "(prefers-color-scheme: dark)") "change" (.-scheme el))
    (set! (.-warn el) (fn [event] (when (.-held el) (.preventDefault event))))
    (.addEventListener js/window "beforeunload" (.-warn el))
    (draw! el)
    (when-let [[x y] (:scroll (.-place el))] (let [{:keys [scroll]} (.-parts el)] (set! (.-scrollLeft scroll) x) (set! (.-scrollTop scroll) y)))
    (set! (.-place el) nil)
    (lock! el)))

(defn- detach! [^js el]
  (when-let [session (.-session el)]
    (when (.-editing el) (commit! el))
    (remove-watch session el)
    ;; A saved revision opens where the last one was.
    (let [{:keys [scroll]} (.-parts el)]
      (set! (.-place el) {:path (.getAttribute el "aria-label") :name (:name (s/current @session)) :at (select-keys @session [:cursor :anchor]) :scroll [(.-scrollLeft scroll) (.-scrollTop scroll)]})))
  (when-let [warn (.-warn el)] (.removeEventListener js/window "beforeunload" warn))
  (when-let [f (.-scheme el)] (.removeEventListener (js/matchMedia "(prefers-color-scheme: dark)") "change" f))
  (some-> (.-observer el) .disconnect) (some-> (.-themes el) .disconnect) (when-let [f (.-frame el)] (js/cancelAnimationFrame f))
  (some-> (.-view el) :stop! (apply [])) (doseq [k ["frame" "view" "rows" "running"]] (unchecked-set el k nil)) (set! (.-session el) nil) (set! (.-held el) false))

(defn- request! [^js el]
  (detach! el) (.replaceChildren el (make "p" nil "Opening the workbook…"))
  (let [owner (.getAttribute el "data-owner")]
    ;; The owner may answer at once. Ask when this rendering is finished.
    (js/queueMicrotask #(when (.-isConnected el)
                          (emit-raw! el "open" (fn [{:keys [held described revision]}]
                                                 (when (= owner (.getAttribute el "data-owner"))
                                                   (cond held (attach! el held) described (attach! el (atom (s/start described revision)))
                                                         :else (.replaceChildren el (make "p" nil "This workbook cannot be shown as a grid."))))))))))

(defn- latest! "The same changes on the newer revision. The owner keeps the new session, which opens it." [^js el]
  (when (commit! el)
    (emit-raw! el "latest" (fn [{:keys [described revision]}]
                             (when (and described (.-session el))
                               (let [after (s/rebase @(.-session el) described revision)]
                                 (if (:problem after) (say! el (:problem after)) (do (set! (.-held el) false) (emit-raw! el "hold" (atom after))))))))))

(defn- sync! [^js el attribute old new]
  (when (and (not= old new) (some? old) (.-isConnected el))
    (case attribute
      ("data-owner" "data-read-only") (request! el)
      ;; Both change in one rendering. Look when it is finished.
      ("data-busy" "data-held") (js/queueMicrotask #(when (.-session el) (lock! el) (schedule! el)))
      (schedule! el))))

(when-not (.get js/customElements "simmis-sheet")
  (.define js/customElements "simmis-sheet"
           (js* "(class extends HTMLElement {
             connectedCallback() { (~{})(this); }
             disconnectedCallback() { (~{})(this); }
             attributeChangedCallback(name, oldValue, newValue) { (~{})(this, name, oldValue, newValue); }
             static get observedAttributes() { return ['data-owner', 'data-head', 'data-busy', 'data-held', 'data-read-only']; }
           })" (fn [el] (request! el)) (fn [el] (detach! el)) (fn [el a old new] (sync! el a old new)))))
