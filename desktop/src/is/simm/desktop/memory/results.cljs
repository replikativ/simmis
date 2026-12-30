(ns is.simm.desktop.memory.results
  "The numeric results belong to the frame on screen. Other copies, even the
   live head of this copy during replay, have their own numbers."
  (:require [clojure.string :as str]))

(defn- element [tag class text]
  (let [node (.createElement js/document tag)]
    (when class (set! (.-className node) class))
    (when text (set! (.-textContent node) text))
    node))

(defn- display [v hints]
  (let [places (get hints "decimals")
        binary? (= "boolean" (get hints "format"))]
    (cond
      (or (true? v) (and binary? (= v 1))) "Yes"
      (or (false? v) (and binary? (= v 0))) "No"
      (string? v) v
      (not (js/Number.isFinite v)) "—"
      :else
      (let [digits (or places 6)
            fixed (.toFixed v digits)
            text (cond
                   (and (not (zero? v)) (zero? (js/Number fixed))) (.toExponential v 2)
                   (some? places) fixed
                   :else (str (js/Number fixed)))]
        (str (str/replace-first text #"^-" "−")
             (when-let [unit (get hints "unit")] (str " " unit)))))))

(defn- write! [node text]
  (when-not (= text (.-textContent node))
    (set! (.-textContent node) text)))

(defn- entry! [parent label]
  (let [item (element "div" "scene-measure" nil)
        value (element "dd" nil nil)]
    (.append item (element "dt" nil label) value)
    (.append parent item)
    value))

(defn- comparison! [parent pair label]
  (let [chart (element "dl" "scene-compare" nil)
        rows (mapv (fn [id]
                     (let [value (entry! chart (label id))
                           bar (element "i" nil nil)
                           track (element "span" nil nil)]
                       (.setAttribute track "aria-hidden" "true")
                       (.append track bar)
                       (.before value track)
                       [id value bar]))
                   pair)]
    (.append parent chart)
    (fn [values formatted]
      (let [xs (map values pair)
            ;; Normalize first so even a pair spanning ±Number.MAX_VALUE fits.
            scale (max js/Number.MIN_VALUE (apply max (map js/Math.abs xs)))
            low (min 0 (/ (apply min xs) scale))
            high (max 0 (/ (apply max xs) scale))
            span (if (= low high) 1 (- high low))]
        (doseq [[id node bar] rows]
          (let [x (/ (values id) scale)]
            (write! node (formatted id))
            (set! (.. bar -style -left) (str (* 100 (/ (- (min x 0) low) span)) "%"))
            (set! (.. bar -style -width) (str (* 100 (/ (js/Math.abs x) span)) "%"))))))))

(defn- layout! [highlights panel ids hints pair]
  (let [metric #(get-in hints ["metrics" %])
        label #(or (get (metric %) "label") %)
        group #(get (metric %) "group")
        ordered (sort-by (juxt label identity) ids)
        summary (if-let [chosen (get hints "summary")]
                  (filter (set ids) chosen)
                  (take 3 ordered))
        nodes (atom [])]
    (.replaceChildren highlights)
    (.replaceChildren panel)
    (doseq [id summary]
      (swap! nodes conj [id (entry! highlights (label id))]))
    (let [draw! (when pair (comparison! panel pair label))]
      (doseq [[title fields] (sort-by first (group-by group (remove (set pair) ordered)))]
        (let [list (element "dl" "scene-values" nil)]
          (when title (.append panel (element "strong" nil title)))
          (doseq [id fields]
            (swap! nodes conj [id (entry! list (label id))]))
          (.append panel list)))
      (fn [values]
        (let [formatted (into {} (for [id ids] [id (display (values id) (metric id))]))]
          (when draw! (draw! values formatted))
          (doseq [[id node] @nodes] (write! node (formatted id))))))))

(defn mount! [root]
  (let [details (element "details" nil nil)
        toggle (element "summary" nil "Results")
        highlights (element "dl" "scene-highlights" nil)
        panel (element "div" "scene-results-panel" nil)
        previous (atom nil)
        render (atom nil)]
    (set! (.-hidden root) true)
    (.append details toggle panel)
    (.append root highlights details)
    (fn [^js frame]
      (let [metrics (some-> frame (aget "state") (aget "metrics"))
            values (when (and metrics (= "object" (goog/typeOf metrics)))
                     (into {} (for [id (js-keys metrics)] [id (aget metrics id)])))
            hints (js->clj (aget frame "interface"))
            ids (set (keys values))
            pair (when-let [names (get hints "compare")]
                   (when (every? #(js/Number.isFinite (get values %)) names) names))
            layout [ids hints pair]]
        (set! (.-hidden root) (empty? ids))
        (when (seq ids)
          ;; Keep the disclosure, selection and scroll position across ticks.
          (when-not (= @previous layout)
            (reset! previous layout)
            (reset! render (layout! highlights panel ids hints pair)))
          (write! toggle (str "Results · " (count ids)))
          (@render values))))))
