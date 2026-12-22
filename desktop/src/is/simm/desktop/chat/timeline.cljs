(ns is.simm.desktop.chat.timeline
  "Each mounted transcript owns a reading position. Expansion state is local
   to its keyed rows. Only admitted public activity labels reach this view."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn room-rows
  "Fold discussion only when its root is here. Keep anchored navigation,
   ordinary assistant exchanges and actionable workflow cards intact."
  [chat root anchor]
  (if (or root anchor)
    chat
    (let [roots (into #{} (keep #(when (:discussion %) (:id %))) chat)]
      (filterv (fn [{:keys [thread reply schedule-ref guide-activity assignment model-run discussion-only?]}]
                 (or (not reply) (not (roots thread)) schedule-ref guide-activity
                     ;; Local SCI assistants have an assignment but no model Run.
                     (and (not discussion-only?)
                          (or model-run (and assignment (= reply thread))))))
               chat))))

(defn measure-body!
  "Let the browser skip offscreen Markdown after the first real layout.
   Preserve intrinsic height, DOM selection, focus and find-in-page. Keep
   controls and expanding activity outside the containment boundary."
  [node]
  (when (and node (exists? js/ResizeObserver)
             (.supports js/CSS "content-visibility" "auto"))
    (let [observer (js/ResizeObserver.
                     (fn [entries obs]
                       (let [height (.. (aget entries 0) -contentRect -height)]
                         (when (pos? height)
                           (.disconnect obs)
                           (set! (.. node -style -containIntrinsicBlockSize) (str "auto " height "px"))
                           (set! (.. node -style -contentVisibility) "auto")))))]
      (.observe observer node)
      #(.disconnect observer))))

(defn- offset [box row]
  (- (.-top (.getBoundingClientRect row)) (.-top (.getBoundingClientRect box))))

(defn- jump! [event index]
  (let [box (.closest (.-currentTarget event) ".conversation-scroll")
        row (aget (.getElementsByClassName box "message-row") index)]
    (when row
      (set! (.-scrollTop box) (+ (.-scrollTop box) (offset box row) -8)))))

(defn- marker [chat index]
  (let [{:keys [id author time text]} (nth chat index)
        snippet (-> (subs (or text "") 0 (min 160 (count text)))
                    (str/replace #"\s+" " ") str/trim)
        label (str author (when time (str " · " (.toLocaleString (js/Date. time)))))]
    (el/button {:key id :class "timeline-mark" :aria-label (str label " — " snippet)
                :on-click #(jump! % index)}
      (el/span {:class "timeline-preview" :aria-hidden "true"}
        (el/strong {} label)
        (el/span {} snippet)))))

(defn navigation [chat newer latest!]
  ;; The rail describes just this pane's loaded page. Sample both ends and
  ;; evenly spaced rows between them, without fetching or summarizing on scroll.
  (let [n (count chat)
        stops (min n 12)]
    (el/div {:class "timeline-overlay"}
      (el/button {:class "jump-live" :title "Jump to latest" :aria-label "Jump to latest"
                  :on-click (fn [event]
                              (let [box (.closest (.-currentTarget event) ".conversation-scroll")]
                                (set! (.-scrollTop box) 0)
                                (latest!)))}
        (icons/icon :down)
        (el/span {:class "arrival-label"} (when newer "Newer messages")))
      (when (> n 2)
        (el/div {:class "timeline-rail" :role "group" :aria-label "Navigate loaded messages"}
          (mapv #(marker chat (js/Math.round (/ (* % (dec n)) (dec stops)))) (range stops)))))))

(defn- indicate! [box rows index]
  (when-let [rail (.querySelector box ".timeline-rail")]
    (let [marks (.-children rail)
          last-mark (dec (.-length marks))
          slot (if index (js/Math.round (/ (* index last-mark) (max 1 (dec (.-length rows))))) last-mark)
          active (aget marks slot)]
      (when (and active (not (.hasAttribute active "aria-current")))
        (some-> (.querySelector rail "[aria-current]") (.removeAttribute "aria-current"))
        (.setAttribute active "aria-current" "location")))))

(defn- capture [box rows]
  ;; Rows are in chronological DOM order, even though the outer flex box
  ;; follows the bottom. Search their actual bounds, including tall Markdown.
  (when (< (.-scrollTop box) -12)
    (let [top (.-top (.getBoundingClientRect box))]
      (loop [lo 0 hi (.-length rows) match nil]
        (if (= lo hi)
          match
          (let [mid (quot (+ lo hi) 2)
                row (aget rows mid)
                rect (.getBoundingClientRect row)]
            (if (> (.-bottom rect) top)
              (recur lo mid [(.getAttribute row "data-message") (- (.-top rect) top) mid])
              (recur (inc mid) hi match))))))))

(defn- arrivals! [box rows seen]
  ;; Count only appends after a known live edge. A historical page has
  ;; a newer cursor but no exact distance to the latest message.
  (when-let [label (.querySelector box ".arrival-label")]
    (let [live? (= "live" (.getAttribute box "data-cursor"))
          i (when (and live? seen) (.call (.-indexOf js/Array.prototype) rows seen))
          n (when (and i (>= i 0)) (- (.-length rows) i 1))
          text (when (pos? (or n 0)) (str n (if (= n 1) " new message" " new messages")))]
      (if text
        (.setAttribute label "data-arrivals" text)
        (.removeAttribute label "data-arrivals")))))

(defn follow! [box]
  ;; The flex column is reversed so zero follows the live edge. Pin the
  ;; first visible message by identity when rows are prepended or expanded.
  (let [anchor (volatile! nil)
        seen (volatile! nil)
        rows (.getElementsByClassName box "message-row")
        loading? #(= "true" (.getAttribute box "data-loading"))
        remember! (fn []
                    (when-not (loading?)
                      (let [next (capture box rows)]
                        (when (not= (boolean @anchor) (boolean next))
                          (.toggle (.-classList box) "reading-history" (boolean next)))
                        (when-not next
                          (vreset! seen (when (= "live" (.getAttribute box "data-cursor"))
                                          (.item rows (dec (.-length rows)))))
                          (when @anchor (arrivals! box rows nil)))
                        (indicate! box rows (nth next 2 nil))
                        (vreset! anchor next))))
        restore! (fn []
                   (when-not (loading?)
                     (.toggle (.-classList box) "scrollable" (> (.-scrollHeight box) (+ 12 (.-clientHeight box))))
                     (let [[id y] @anchor
                           row (when id (.querySelector box (str "[data-message='" id "']")))]
                       (if row
                         (let [delta (- (offset box row) y)]
                           (when (>= (js/Math.abs delta) 0.5)
                             (set! (.-scrollTop box) (+ (.-scrollTop box) delta))))
                         (when-not (zero? (.-scrollTop box))
                           (set! (.-scrollTop box) 0)))
                       (remember!)
                       (arrivals! box rows (when @anchor @seen)))))
        observer (js/MutationObserver. restore!)
        resize (when (exists? js/ResizeObserver) (js/ResizeObserver. restore!))
        watch-log! (fn []
                     (when resize
                       (.disconnect resize)
                       (.observe resize box)
                       (when-let [log (.querySelector box ".conversation-log")]
                         (.observe resize log))))
        mount (js/MutationObserver. watch-log!)]
    (watch-log!)
    (.observe mount box #js {:childList true})
    (.observe observer box #js {:subtree true :childList true :characterData true
                                :attributes true :attributeFilter #js ["open" "data-loading" "data-cursor"]})
    (.addEventListener box "scroll" remember! #js {:passive true})
    (restore!)
    (fn []
      (.disconnect mount)
      (when resize (.disconnect resize))
      (.disconnect observer)
      (.removeEventListener box "scroll" remember!))))

(defn activity [work]
  (when (seq work)
    (el/div {:class "work-list"}
      (mapv (fn [group]
              (let [failed (count (filter #(#{:failed :cancelled} (:status %)) group))
                    run (:run (first group))]
                (el/details {:class "work-group" :key (:id (first group))}
                  (el/summary {} (str (count group) (if (= 1 (count group)) " action" " actions")
                                      (when (pos? failed) (str " · " failed " failed or cancelled"))))
                  (when run (el/code {} (str "Run " run)))
                  (mapv (fn [{:keys [id tool kind verb status]}]
                          (el/div {:key id :class "work-item"}
                            (el/span {} (or tool (str (name kind) " · " (name verb))))
                            (when status (el/span {} (name status))))) group))))
            (partition-by :run work)))))

(defn reference [text dispatch!]
  (when-let [[_ id] (re-find #"^Synthetic campaign screening · Scorecard ([a-f0-9-]{36})(?:\n|$)" text)]
    (el/button {:class "thread-action"
                :on-click (fn [_] (dispatch! [:scorecard id]) (dispatch! [:layout :open :campaigns]))}
      "Inspect comparison")))

(defn suggestions [workspace text]
  (when (re-matches #"/[a-z]*" text)
    (filterv #(str/starts-with? (:name %) text)
             (cond-> [{:name "/quote" :label "Quote the last message"
                       :value (when-let [msg (last (:chat workspace))]
                                (str "> " (str/replace (:text msg) "\n" "\n> ") "\n\n"))}]
               (:guide-enabled workspace)
               (into [{:name "/intake" :label "Check intake fields" :value "@guide intake "}
                      {:name "/research" :label "Draft a research plan" :value "@guide research "}])
               (and (:guide-enabled workspace) (:checklist workspace))
               (conj {:name "/check" :label "Check the room’s required keys" :value "@guide check "})))))
