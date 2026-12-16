(ns is.simm.desktop.layout
  "A resource and a pane instance have separate identities. Persist only
   validated presentation preferences. Authority comes from the live roster.")

(def perspectives [:inbox :intake :history :campaigns :research])
(defn pane [kind room] [kind room 0])
(defn kind [tab] (if (vector? tab) (first tab) tab))
(defn room [tab] (when (vector? tab) (second tab)))
(defn- known [tab]
  (or (some #{tab} perspectives)
      (and (vector? tab) (= 3 (count tab)) (#{:room :memory} (kind tab))
           (#{"team" "studio"} (room tab)) (nat-int? (last tab)) (<= (last tab) 9999))))

(defn showing [{:keys [split? active tabs]}]
  (if split? (take 2 tabs) [active]))

(defn interests [layout]
  (let [visible (showing layout)]
    {:rooms (->> visible
                 (keep #(or (room %) (when (#{:research :inbox} %) "team")))
                 distinct sort vec)
     :study? (boolean (some #{:campaigns} visible))}))
(def ^:private themes {:system :light :light :dark :dark :system})

(defn initial []
  {:tabs [:intake] :active :intake :pins #{} :split? false :width 50 :theme :system})

(defn focused [layout] (:active layout))

(defn- bounded-width [width]
  (if (integer? width) (min 75 (max 25 width)) 50))

(defn- visible [tabs active]
  (if (some #{active} (take 2 tabs)) tabs
      (into [(first tabs) active] (remove #{active}) (rest tabs))))

(defn restore
  "Project even stale browser data onto the current set of supported tabs."
  [{:keys [tabs active pins split? width theme]}]
  (let [tabs (when (vector? tabs) (vec (distinct (filter known tabs))))
        shown (set tabs)]
    (if (empty? tabs)
      (initial)
      {:tabs (if (and split? (shown active)) (visible tabs active) tabs)
       :active (if (shown active) active (first tabs))
       :pins (if (set? pins) (into #{} (filter shown) pins) #{})
       :split? (and (true? split?) (> (count tabs) 1))
       :width (bounded-width width)
       :theme (if (contains? themes theme) theme :system)})))

(defn reconcile [layout roster]
  (let [allowed? (set roster)]
    (restore (update layout :tabs
                     #(filterv (fn [tab] (or (nil? (room tab)) (allowed? (room tab)))) %)))))

(defn step
  "Apply a layout event. A tab cannot be closed while pinned,
   or closed if it is the last pane."
  [{:keys [tabs pins split?] :as layout} [op arg target]]
  (let [open? (some #{arg} tabs)]
    (case op
      :exchange
      (let [movable (set (if split? (showing layout) tabs))]
        (if (and (movable arg) (movable target) (not= arg target))
          (let [swap-pair {arg target target arg}]
            (update layout :tabs #(mapv (fn [k] (get swap-pair k k)) %)))
          layout))
      :duplicate
      (if (and open? (room arg))
        (let [copy (some (fn [i] (let [k (assoc arg 2 i)] (when-not (some #{k} tabs) k)))
                         (range 1 10000))]
          (if copy
            (assoc layout :tabs (into [arg copy] (remove #{arg}) tabs) :split? true :active copy)
            layout))
        layout)
      :open (if (known arg)
              (cond-> (assoc layout :active arg)
                (not open?) (update :tabs conj arg)
                split? (update :tabs visible arg))
              layout)
      :close (if (and open? (not (pins arg)) (> (count tabs) 1))
               (restore (update layout :tabs #(into [] (remove #{arg}) %)))
               layout)
      :pin (if open?
             (update layout :pins (if (pins arg) disj conj) arg)
             layout)
      :split (if split?
               (assoc layout :split? false)
               (assoc layout :split? true :tabs (if (= 1 (count tabs))
                                                 (conj tabs (if (= [:history] tabs) :intake :history))
                                                 (visible tabs (:active layout)))))
      :swap (if split? (update layout :tabs #(assoc % 0 (second %) 1 (first %))) layout)
      :width (assoc layout :width (bounded-width arg))
      :theme (update layout :theme themes)
      layout)))

(defn route [tab]
  (if (room tab)
    (str (name (kind tab)) (when-not (= "team" (room tab)) (str "." (room tab)))
         (when (pos? (last tab)) (str "~" (last tab))))
    (name tab)))

(defn href [layout] (str "?workspace=" (route (focused layout))))

(defn from-url [layout workspace]
  (let [[_ dest copy] (re-matches #"([a-z.]+)(?:~([1-9][0-9]{0,3}))?" (or workspace ""))
        choices (for [k [:room :memory] r ["team" "studio"]] (pane k r))
        found (some #(when (= dest (route %)) %) (concat choices perspectives))]
    (cond
      (room found) (step layout [:open (assoc found 2 (if copy (parse-long copy) 0))])
      (and found (nil? copy)) (step layout [:open found])
      :else layout)))
