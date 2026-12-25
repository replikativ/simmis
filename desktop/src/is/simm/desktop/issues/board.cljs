(ns is.simm.desktop.issues.board
  "What has to be solved, across all rooms and as a card inside one. Both show
   the same stored issue. The server decides who may do what."
  (:require [clojure.string :as str]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(def columns [["todo" "To do"] ["doing" "Working on it"] ["waiting" "Waiting for others"] ["review" "Solved?"] ["done" "Done"]])
(def ^:private stage-name (into {} columns))

(defn- today [] (let [d (js/Date.) two #(.padStart (str %) 2 "0")] (str (.getFullYear d) "-" (two (inc (.getMonth d))) "-" (two (.getDate d)))))
(defn- date [day] (.toLocaleDateString (js/Date. (str day "T12:00:00")) js/undefined #js {:day "numeric" :month "short" :year "numeric"}))
(defn- moment [ms] (.toLocaleString (js/Date. ms) js/undefined #js {:day "numeric" :month "short" :hour "2-digit" :minute "2-digit"}))
(defn- late? [{:keys [due stage]}] (and due (not= "done" stage) (neg? (compare due (today)))))
(defn- called [{:keys [name assistant?]}] (str name (when assistant? " (assistant)")))
(defn- listed [people] (str/join ", " (map :name people)))
(defn- button [label f & [class]] (el/button {:key label :type "button" :class (or class "desk-action") :on-click (fn [_] (f) nil)} label))

(defn- change! [dispatch! {:keys [room id version]} change]
  (dispatch! [:act (merge {:op :change-issue :room room :issue id :basis version} change)]))
(defn- settle! [dispatch! {:keys [room id version]} answer & [note]]
  (dispatch! [:act (cond-> {:op :settle-issue :room room :issue id :basis version :answer answer} note (assoc :note note))]))

(defn- who-options [who selected nobody]
  (mapv (fn [[id text]] (el/element :option {:key id :value id :selected (= id (or selected ""))} text))
        (into [["" nobody]] (map (juxt :id called)) who)))

(defn- people "One is responsible, others can help." [dispatch! who {:keys [owner helpers due] :as i} waiting]
  (let [helping (set (map :id helpers))]
    (el/div {:class "env-who-where"}
      (el/label {} (el/span {} "Responsible")
        (el/element :select {:disabled (boolean waiting) :on-change #(change! dispatch! i {:owner (.. % -target -value)})}
          (who-options who (:id owner) "Nobody yet")))
      (el/label {} (el/span {} "Solve by")
        (el/input {:type "date" :value (or due "") :disabled (boolean waiting) :on-change #(change! dispatch! i {:due (.. % -target -value)})}))
      (el/div {:class "env-helpers"} (el/span {} "Helping")
        (mapv (fn [{:keys [id] :as person}]
                (el/label {:key id}
                  (el/input {:type "checkbox" :checked (contains? helping id) :disabled (boolean waiting)
                             :on-change #(change! dispatch! i {:helpers (vec ((if (contains? helping id) disj conj) helping id))})})
                  (el/span {} (called person))))
              (remove #(= (:id owner) (:id %)) who))))))

(defn- next-step "What can be done about it now, and by whom." [dispatch! {:keys [can owner solved decider stage] :as i} {:keys [reopening set-reopening! waiting]}]
  (let [can (set can)]
    (cond
      (= reopening (:id i))
      (el/form {:class "env-form" :on-submit (fn [^js ev] (.preventDefault ev)
                                               (settle! dispatch! i "reopened" (str/trim (.get (js/FormData. (.-currentTarget ev)) "reason")))
                                               (set-reopening! nil))}
        (el/input {:name "reason" :class "env-title-input" :maxlength 1000 :aria-label "What is missing" :placeholder "What is missing?" :required true})
        (el/button {:type "submit" :class "desk-action"} "Send")
        (button "Cancel" #(set-reopening! nil) "thread-action"))
      (= "done" stage) (when (can "reopened") (el/div {:class "env-actions"} (button "Open it again" #(set-reopening! (:id i)) "thread-action")))
      solved (el/div {:class "env-proposal"}
               (el/p {} (el/strong {} (str (get-in solved [:by :name]) " says it is solved. "))
                 (if (can "agreed") "Do you agree?" (str (:name decider) " has to agree.")))
               (when (can "agreed")
                 (el/div {:class "env-actions"} (button "Yes, solved" #(settle! dispatch! i "agreed"))
                   (button "Not yet" #(set-reopening! (:id i)) "thread-action"))))
      (can "solved") (el/div {:class "env-actions"} (el/button {:type "button" :class "desk-action" :disabled (boolean waiting) :on-click (fn [_] (settle! dispatch! i "solved") nil)} "It is solved"))
      owner (el/p {:class "env-meta"} (str (:name owner) (if (:assistant? owner) " works on it. " " says when it is solved. ") (when (:assistant? owner) (str (:name (:by i)) " decides when it is solved.")))))))

(defn- did [{:keys [op owner helpers due title stage answer note] :as entry}]
  (str/join ", "
    (remove nil?
      (if (= op :settle-issue)
        [(case answer "solved" "said it is solved" "agreed" "agreed that it is solved" (str "opened it again" (when note (str ": " note))))]
        [(when (= op :raise-issue) "raised it")
         (when (contains? entry :owner) (if owner (str "made " (:name owner) " responsible") "made nobody responsible"))
         (when (contains? entry :helpers) (if (seq helpers) (str "asked for help from " (listed helpers)) "removed the helpers"))
         (when (contains? entry :due) (if (str/blank? due) "removed the date" (str "set the date to " (date due))))
         (when stage (str "moved it to " (stage-name stage)))
         (when (and title (= op :change-issue)) "changed the title")]))))

(defn- discuss! [dispatch! {:keys [room message]}] (reviews/open-thread! dispatch! (layout/pane :room room) message :issues))

(defn- summary-line [{:keys [due] :as i}]
  (when due (el/span {:class (when (late? i) "env-bad")} (str (if (late? i) "Was due " "Solve by ") (date due)))))

(defn- page [dispatch! who names {:keys [title stage by at log room] :as i} {:keys [waiting] :as step}]
  (el/section {:key (:id i) :class "env-issue"}
    (el/div {:class "env-line"} (el/h3 {} title) (el/span {:class (str "env-state" (when (= "done" stage) " good"))} (stage-name stage)))
    (el/p {:class "env-meta"} (summary-line i) (el/span {} (str "Raised by " (:name by) " in " (get names (layout/pane :room room) "a room") " · " (moment at))))
    (when-not (= "done" stage) (people dispatch! who i waiting))
    (next-step dispatch! i step)
    (el/div {:class "env-actions"} (button "Discuss it in the room" #(discuss! dispatch! i) "thread-action"))
    (el/h4 {} "What happened")
    (mapv (fn [k {:keys [by at] :as entry}] (el/p {:key k :class "env-meta env-did"} (str (:name by) " " (did entry) " · " (moment at)))) (range) log)))

(defn- card [names open! {:keys [id title stage owner helpers room solved can] :as i}]
  (let [done? (= "done" stage)]
    (el/button {:key id :class "env-card" :draggable (str (not done?)) :data-issue id
                :on-dragstart (fn [^js ev] (.setData (.-dataTransfer ev) "text/plain" id))
                :on-click (fn [_] (open! id) nil)}
      (el/span {:class "env-card-title"} title)
      (when-not done? (when-let [line (summary-line i)] (el/element :small {} line)))
      (el/element :small {}
        (str/join " · " (remove nil? [(get names (layout/pane :room room) "Room")
                                      (if owner (str (called owner) (when (seq helpers) (str " +" (count helpers)))) (when-not done? "Nobody yet"))
                                      (when (and solved (some #{"agreed"} can)) "Please check")]))))))

(defn- add-form [dispatch! names rooms editor put!]
  (let [room (or (:adding-room editor) (:room editor) (:room (first rooms)))
        who (:who (some #(when (= room (:room %)) %) rooms))]
    (el/form {:class "env-actions"
              :on-submit (fn [^js ev]
                           (.preventDefault ev)
                           (let [data (js/FormData. (.-currentTarget ev)) value #(str/trim (or (.get data %) ""))]
                             (when (seq (value "title"))
                               (dispatch! [:act (cond-> {:op :raise-issue :room room :title (value "title")}
                                                  (seq (value "owner")) (assoc :owner (value "owner"))
                                                  (seq (value "due")) (assoc :due (value "due")))])
                               (put! (dissoc editor :adding? :adding-room)))))}
      (el/input {:name "title" :class "env-title-input" :maxlength 200 :aria-label "Issue" :placeholder "What is wrong, or what needs deciding?" :required true})
      (el/element :select {:aria-label "Room" :on-change #(put! (assoc editor :adding-room (.. % -target -value)))}
        (mapv (fn [{id :room}] (el/element :option {:key id :value id :selected (= id room)} (get names (layout/pane :room id) "Room"))) rooms))
      (el/element :select {:key room :name "owner" :aria-label "Responsible"} (who-options who nil "Nobody yet"))
      (el/input {:name "due" :type "date" :aria-label "Solve by" :min (today)})
      (el/button {:type "submit" :class "desk-action"} "Add")
      (button "Cancel" #(put! (dissoc editor :adding? :adding-room)) "thread-action"))))

(defn view [{:keys [issues editor names waiting] :as state} dispatch!]
  (let [{:keys [as who room chosen adding? reopening] :or {as "board"}} editor
        put! #(dispatch! [:editor :issues %])
        rooms (:rooms issues)
        all (into [] (mapcat (fn [{:keys [rows] id :room}] (map #(assoc % :room id) rows))) rooms)
        current (some #(when (= chosen (:id %)) %) all)
        in-room (if room (filterv #(= room (:room %)) all) all)
        shown (case who
                nil in-room
                "mine" (filterv :mine? in-room)
                "nobody" (filterv #(and (nil? (:owner %)) (not= "done" (:stage %))) in-room)
                (filterv #(or (= who (get-in % [:owner :id])) (some (comp #{who} :id) (:helpers %))) in-room))
        by-stage (group-by :stage shown)
        step {:reopening reopening :set-reopening! #(put! (if % (assoc editor :reopening %) (dissoc editor :reopening))) :waiting waiting}
        tab (fn [value label] (el/button {:key label :class (when (= as value) "selected") :aria-pressed (str (= as value)) :on-click (fn [_] (put! (assoc editor :as value)) nil)} label))
        everyone (->> (mapcat :who rooms) (reduce (fn [m p] (assoc m (:id p) p)) {}) vals (sort-by :name))]
    (el/div {:class "tasks-view team-view"}
      (command-status/view state dispatch!)
      (el/div {:class "env"}
        (el/div {:class "env-head"}
          (el/h2 {} "Issues")
          (when-not current
            (el/label {:class "env-view"} (el/span {} "Room")
              (el/element :select {:aria-label "Show room" :on-change #(put! (let [v (.. % -target -value)] (if (seq v) (assoc editor :room v) (dissoc editor :room))))}
                (mapv (fn [[id text]] (el/element :option {:key id :value id :selected (= id (or room ""))} text))
                      (into [["" "All my rooms"]] (map (fn [{id :room}] [id (get names (layout/pane :room id) "Room")])) rooms))))))
        (cond
          (:error issues) (el/p {} "Issues are unavailable.")
          (nil? issues) (el/p {} "Loading…")
          current (el/div {:key "issue" :class "env-body"}
                    (el/button {:class "wiki-link" :on-click (fn [_] (put! (dissoc editor :chosen :reopening)) nil)} "All issues")
                    (page dispatch! (:who (some #(when (= (:room current) (:room %)) %) rooms)) names current step))
          :else
          (el/div {:key "all" :class "env-body"}
            (el/div {:class "activity-tabs"} (tab "board" "Board") (tab "list" "List"))
            (el/div {:class "env-filter"}
              (mapv (fn [[id text]] (el/button {:key (str id) :class "thread-action" :aria-pressed (str (= id who)) :on-click (fn [_] (put! (if id (assoc editor :who id) (dissoc editor :who))) nil)} text))
                    (concat [[nil "Everyone"] ["mine" "Mine"] ["nobody" "Nobody yet"]] (map (juxt :id called) everyone))))
            (if (and (empty? all) (not adding?))
              (el/p {:class "env-meta"} "Nothing to solve. Add an issue here, or make one from a message in a room.")
              (el/div {:class (if (= as "board") "env-board env-wide" "env-list")}
                (mapv (fn [[stage label]]
                        (let [cards (by-stage stage)]
                          (when (or (= as "board") (seq cards))
                            (el/section {:key stage :class "env-column" :aria-label label
                                         :on-dragover (fn [^js ev] (.preventDefault ev))
                                         :on-drop (fn [^js ev]
                                                    (.preventDefault ev)
                                                    (let [id (.getData (.-dataTransfer ev) "text/plain")]
                                                      (when-let [{:keys [can] :as i} (some #(when (= id (:id %)) %) all)]
                                                        (cond (= stage (:stage i)) nil
                                                              (#{"todo" "doing" "waiting"} stage) (change! dispatch! i {:stage stage})
                                                              (some #{"agreed"} can) (when (= stage "done") (settle! dispatch! i "agreed"))
                                                              (some #{"solved"} can) (settle! dispatch! i "solved")
                                                              :else (put! (assoc editor :chosen id))))))}
                              (el/h4 {} (str label " " (count cards)))
                              (mapv #(card names (fn [id] (put! (assoc editor :chosen id))) %) cards)))))
                      columns)))
            (if adding? (add-form dispatch! names rooms editor put!)
              (el/div {:class "env-actions"} (when (seq rooms) (button "Add an issue" #(put! (assoc editor :adding? true))))))))))))

(defn room-card
  "An issue inside its room. It is the issue itself, so it can be worked on here."
  [{:keys [pane editor workspace waiting]} dispatch! {:keys [id title stage owner helpers] :as issue}]
  (let [i (assoc issue :room (layout/room pane))
        who (into (mapv (fn [{:keys [actor name]}] {:id actor :name name}) (filter :active (:members workspace)))
                  (for [{:keys [id name active]} (:agents workspace) :when (and id active)] {:id id :name name :assistant? true}))
        put! #(dispatch! [:editor pane %])
        more? (= id (:issue-open editor))]
    (el/div {:class "env env-room-card" :data-issue id}
      (el/div {:class "env-line"} (el/strong {} title) (el/span {:class (str "env-state" (when (= "done" stage) " good"))} (stage-name stage)))
      (el/p {:class "env-meta"}
        (el/span {} (if owner (str (called owner) (when (seq helpers) (str ", with help from " (listed helpers)))) "Nobody is responsible yet"))
        (summary-line i))
      (when (and more? (not= "done" stage)) (people dispatch! who i waiting))
      (next-step dispatch! i {:reopening (:reopening editor) :set-reopening! #(put! (if % (assoc editor :reopening %) (dissoc editor :reopening))) :waiting waiting})
      (el/div {:class "env-actions"}
        (when-not (= "done" stage) (button (if more? "Less" "Change who and when") #(put! (if more? (dissoc editor :issue-open) (assoc editor :issue-open id))) "thread-action"))
        (button "Open in Issues" (fn [] (dispatch! [:editor :issues {:chosen id}]) (dispatch! [:layout :open :issues])) "thread-action")))))

(defn raise!
  "Make a post the issue. Its thread stays the discussion."
  [dispatch! room {:keys [id text]}]
  (let [line (str/trim (first (str/split-lines (str/trim (or text "")))))]
    (dispatch! [:act {:op :raise-issue :room room :message id :title (if (seq line) (subs line 0 (min 200 (count line))) "Look into this")}])))
