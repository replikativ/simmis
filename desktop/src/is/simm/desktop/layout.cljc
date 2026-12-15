(ns is.simm.desktop.layout
  "A perspective is a singleton tab. Split mode shows both tabs side by side.
   Only presentation preferences belong in the actor's saved layout.")

(def perspectives [:intake :history])
(def ^:private known (set perspectives))
(def ^:private themes {:system :light :light :dark :dark :system})

(defn initial []
  {:tabs [:intake] :active :intake :pins #{} :split? false :width 50 :theme :system})

(defn focused [layout] (:active layout))

(defn- bounded-width [width]
  (if (integer? width) (min 75 (max 25 width)) 50))

(defn restore
  "Project even stale browser data onto the current set of supported tabs."
  [{:keys [tabs active pins split? width theme]}]
  (let [tabs (when (vector? tabs) (vec (distinct (filter known tabs))))
        shown (set tabs)]
    (if (empty? tabs)
      (initial)
      {:tabs tabs
       :active (if (shown active) active (first tabs))
       :pins (if (set? pins) (into #{} (filter shown) pins) #{})
       :split? (and (true? split?) (> (count tabs) 1))
       :width (bounded-width width)
       :theme (if (contains? themes theme) theme :system)})))

(defn step
  "Apply a layout event. No tab can be duplicated, closed while pinned,
   or closed if it is the last pane."
  [{:keys [tabs pins split?] :as layout} [op arg]]
  (let [open? (some #{arg} tabs)]
    (case op
      :open (if (known arg)
              (cond-> (assoc layout :active arg)
                (not open?) (update :tabs conj arg))
              layout)
      :close (if (and open? (not (pins arg)) (> (count tabs) 1))
               (restore (update layout :tabs #(into [] (remove #{arg}) %)))
               layout)
      :pin (if open?
             (update layout :pins (if (pins arg) disj conj) arg)
             layout)
      :split (if split?
               (assoc layout :split? false)
               (assoc layout :split? true :tabs (into tabs (remove (set tabs)) perspectives)))
      :swap (if split? (update layout :tabs #(vec (reverse %))) layout)
      :width (assoc layout :width (bounded-width arg))
      :theme (update layout :theme themes)
      layout)))

(defn href [layout]
  (str "?workspace=" (name (focused layout))))

(defn from-url [layout workspace]
  (if-let [perspective (some #(when (= workspace (name %)) %) perspectives)]
    (step layout [:open perspective])
    layout))
