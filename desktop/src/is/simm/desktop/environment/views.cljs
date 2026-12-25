(ns is.simm.desktop.environment.views
  "DRAFT screens over the made-up company in `world`. The state of the draft
   lives in one editor slot that every perspective reads, so it is shared
   between open panes and gone after a reload."
  (:require [clojure.string :as str]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.environment.learning :as learning]
            [is.simm.desktop.environment.sim :as sim]
            [is.simm.desktop.environment.timeline :as tl]
            [is.simm.desktop.environment.world :as w]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private today (js/Date.UTC 2026 11 24))
(defn- date [day]
  (.toLocaleDateString (js/Date. (+ today (* day 86400000))) "en-GB" #js {:day "numeric" :month "short" :timeZone "UTC"}))
(defn- when-due [day]
  (cond (= day -1) "1 day late" (neg? day) (str (- day) " days late") (zero? day) "today" (= 1 day) "tomorrow"
        (< day 8) (str "in " day " days") :else (date day)))
(defn- day-of [text] (js/Math.round (/ (- (js/Date.parse text) today) 86400000)))
(defn- iso [day] (subs (.toISOString (js/Date. (+ today (* day 86400000)))) 0 10))
(defn- toggle [s x] (if (contains? s x) (disj s x) (conj s x)))
(defn- money [n] (str (when (neg? n) "−") (.toLocaleString (js/Math.abs n) "en-CA")))

(def ^:private futures 200)
(def ^:private simulated (memoize sim/simulate))
(defn- simulate "What was said, and other branches, change nothing about a future." [world assumed n] (simulated (dissoc world :graph :log :talk :signals :stage :closed :requests) assumed n))
(def ^:private matters (memoize sim/matters))
(defn- assumed [e] (sim/assume (:own e) (:method e)))
(defn- percent [p] (str (js/Math.round (* 100 p)) "%"))
(defn- chance [p] (el/span {:class (str "env-state " (cond (>= p 0.8) "good" (>= p 0.4) "warn" :else "bad"))} (percent p)))

(defn- env [state] (merge {:world (assoc w/start :graph tl/start) :view :harbor :method :average} (:environment state) {:admin? (:admin? state)}))
(defn- put! [dispatch! e] (dispatch! [:editor :environment e]))
(defn- act! [dispatch! e changes] (put! dispatch! (-> (assoc e :before (:world e)) (update :world #(reduce w/apply-change % changes)))))
(defn- go! [dispatch! e perspective more]
  (put! dispatch! (merge e more))
  (dispatch! [:layout :open perspective]))

(defn- from-present [changes] (fn [w b] (tl/fork w b [] changes)))
(defn- explore! "Shows changes as a branch in Timelines. The same changes keep their branch." [dispatch! {:keys [world] :as e} name by make changes]
  (let [same (some #(when (= (set changes) (set (map :change (tl/path (tl/graph world) (:heads %))))) (:id %)) (:branches (tl/graph world)))
        id (or same (random-uuid))]
    (go! dispatch! (cond-> e (not same) (update :world make {:id id :name name :by by})) :history {:timeline :ahead :branch id})))

(defn- button [label f & [class]] (el/button {:key label :class (or class "desk-action") :on-click (fn [_] (f))} label))
(defn- link [label f] (el/button {:class "wiki-link" :on-click (fn [_] (f))} label))

(defn- page [state dispatch! title & body]
  (let [{:keys [view before] :as e} (env state)]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "env"}
        (el/div {:class "env-head"}
          (el/h2 {} title)
          (let [select (fn [label value change! options]
                         (el/label {:class "env-view"} (el/span {} label)
                           (el/element :select {:aria-label label :on-change #(change! (.. % -target -value))}
                             (mapv (fn [[id text]] (el/element :option {:key id :value id :selected (= id value)} text)) options))))]
            (case title
              ("Goals" "Feed") nil
              "Issues" (select "Room" (if-let [r (:view-room e)] (name r) "") #(put! dispatch! (assoc e :view-room (when (seq %) (keyword %))))
                         (into [["" "All I can see"]] (map (fn [[id {:keys [name]}]] [(cljs.core/name id) name])) w/rooms))
              (select "Seen from" (name view) #(put! dispatch! (assoc e :view (keyword %)))
                (mapv (fn [id] [(name id) (:name (w/units id))]) [:harbor :studio :lab])))))
        (el/div {:class "env-draft"}
          (el/span {} "Draft with a made-up company. Today is 24 Dec 2026.")
          (when before (link "Undo" #(put! dispatch! (assoc (dissoc e :before) :world before))))
          (link "Start over" #(put! dispatch! nil)))
        (el/div {:class "env-body"} (vec (remove nil? body)))))))

(defn- tabs [selected change! options]
  (el/div {:key "tabs" :class "activity-tabs"}
    (mapv (fn [[id label]] (el/button {:key id :class (when (= id selected) "selected") :aria-pressed (= id selected)
                                       :on-click (fn [_] (change! id))} label)) options)))

(defn- party [dispatch! e id] (link (w/label id) #(go! dispatch! e :relations {:party id})))

;; ---- Feed

(defn feed "What comes in from outside, and what people said in the rooms." [state dispatch! posts]
  (let [{:keys [world] :as e} (env state) {open false read true} (group-by (comp boolean :became) (:signals world))]
    (page state dispatch! "Feed"
      (el/div {:key "signals"}
        (el/h4 {} "From outside")
        (when (empty? open) (el/p {:class "env-meta"} "Everything has been read."))
        (mapv (fn [{:keys [id day from text reads meanings]}]
                (el/section {:key (str id) :class "env-issue"}
                  (el/p {:class "env-meta"} (str from " · " (date day)))
                  (el/p {:class "env-signal"} text)
                  (el/p {:class "env-meta"} (str "Vár: " reads))
                  (el/div {:class "env-actions"}
                    (conj (mapv (fn [[label {:keys [assume]} :as meaning]]
                                  (button label #(put! dispatch! (cond-> (-> (assoc e :before world) (update :world w/give-meaning id meaning))
                                                                   assume (assoc-in [:own (first assume)] (second assume))))))
                                meanings)
                          (button "Nothing to do" #(put! dispatch! (-> (assoc e :before world) (update :world w/give-meaning id ["Nothing to do" nil]))) "thread-action")))))
              open)
        (when (seq read)
          (el/details {} (el/summary {} (str (count read) " read"))
            (mapv (fn [{:keys [id text became]}] (el/p {:key (str id) :class "env-meta"} (str text " → " became))) read))))
      (el/div {:key "rooms" :class "env-real-view"}
        (el/h4 {} "From your rooms")
        (posts state dispatch!)))))

;; ---- Issues

(defn- fact [[label value]]
  (el/div {:key label :class "env-fact"}
    (el/element :small {} label)
    (let [[kind a b] value]
      (case kind
        :money (el/strong {} (money a))
        :from-to (el/strong {} (if (= a b) (money a) (str (money a) " → " (money b))))
        :hours (el/strong {:class (when (> a b) "env-bad")} (str a " of " b " hours"))
        (el/strong {} value)))))

(defn- when-text [{:keys [id low goal day]}]
  (cond low (str "Down to " (money (second low)) " on " (date (first low)))
        (= id :offer) (str "Answer by " (date day))
        goal (str "On " (date day))
        day (str "Due " (when-due day))))

(defn- change! [dispatch! e f] (put! dispatch! (-> (assoc e :before (:world e)) (update :world f))))
(defn- settle! [dispatch! e i label changes]
  (change! dispatch! (dissoc e :issue)
    (fn [world]
      (let [world (w/tell world i :you {:did? true :text (str "decided: " label)})]
        ;; what needs somebody else's yes waits for it as a branch
        (if (some tl/agrees changes)
          (let [id (random-uuid)] (-> (tl/fork world {:id id :name label :by :you :solves (select-keys i [:id :title :room])} [] changes) (tl/approve id)))
          (w/settle world i label changes))))))
(defn- did! "A change to an issue, and a line about it in the discussion." [dispatch! e {:keys [id] :as i} change text]
  (change! dispatch! e #(-> (w/tell % i :you {:did? true :text text}) (w/place id change))))
(defn- find-issue [world id]
  (or (some #(when (= id (:id %)) %) (w/issues world :harbor)) (some #(when (= id (:was %)) %) (:closed world))))

(defn- proposal [dispatch! e {:keys [id proposal] :as i}]
  (let [{:keys [label changes now then]} proposal]
    (el/div {:class "env-proposal"}
      (el/p {} (el/strong {} (str (w/label (:who i)) (if (= :you (:who i)) " propose: " " proposes: "))) (str label "."))
      (when then (el/p {:class "env-meta"} (str "Average chance to reach the goals: " (percent now) " → " (percent then))))
      (if (:sending-back? e)
        (el/form {:class "env-back" :on-submit (fn [^js ev]
                                (.preventDefault ev)
                                (let [data (js/FormData. (.-currentTarget ev)) reason (str/trim (.get data "reason"))]
                                  (put! dispatch! (-> (dissoc e :sending-back?) (assoc :before (:world e))
                                                      (update :world w/place id {:column :todo :proposal nil :who nil :note (str "Sent back: " reason)})
                                                      (cond-> (.get data "rule") (update-in [:world :house-rules] conj {:rule reason :by "You"}))))))}
          (el/input {:name "reason" :aria-label "Why" :placeholder "Why not? For example: Ask Noor before planning extra hours" :required true})
          (el/label {:class "env-try"} (el/input {:name "rule" :type "checkbox"}) (el/span {} "Make this a rule for all assistants"))
          (el/div {:class "env-actions"} (el/button {:type "submit" :class "desk-action"} "Send back")
            (el/button {:type "button" :class "thread-action" :on-click #(put! dispatch! (dissoc e :sending-back?))} "Cancel")))
        (el/div {:class "env-actions"}
          (if (and (some #(= :set-goal (first %)) changes) (not (:admin? e))) (el/span {:class "env-meta"} "An admin decides about goals.")
            (button "Approve" #(settle! dispatch! e i label changes)))
          (button "Send back" #(put! dispatch! (assoc e :sending-back? true)))
          (button "See what happens" #(explore! dispatch! e label (or (:who i) :you) (from-present changes) changes) "thread-action"))))))

(defn- member "People and assistants of a room are chosen from one list." [id]
  (str (if (= :you id) "Me" (w/label id)) (when (= "Assistant" (:kind (w/units id))) " (assistant)")))
(defn- who-options [selected room nobody]
  (mapv (fn [[v text]] (el/element :option {:key v :value v :selected (= v (if selected (name selected) ""))} text))
        (into [["" nobody]] (map (fn [id] [(name id) (member id)])) (:members (w/rooms room)))))

(defn- mine? [{:keys [who helpers solved?] :as i}] (or (= :you who) (contains? helpers :you) (and solved? (= :you (w/asks i)))))
(defn- name-of [id] (if (= :you id) "You" (w/label id)))
(defn- by-when [{:keys [by-day]}]
  (when by-day (el/span {:class (when (neg? by-day) "env-bad")} (str "Solve by " (date by-day)))))

(defn- people "One is responsible, others can help." [dispatch! e {:keys [who helpers room by-day] :as i}]
  (el/div {:class "env-who-where"}
    (el/label {} (el/span {} "Responsible")
      (el/element :select {:on-change #(let [v (.. % -target -value) who (when (seq v) (keyword v))]
                                         (did! dispatch! e i {:who who :helpers (disj (or helpers #{}) who) :column (if who :doing :todo) :solved? nil}
                                               (if who (str "made " (if (= :you who) "yourself" (w/label who)) " responsible") "made nobody responsible")))}
        (who-options who room "Nobody yet")))
    (el/label {} (el/span {} "Solve by")
      (el/input {:type "date" :value (if by-day (iso by-day) "") :min (iso 0)
                 :on-change #(let [v (.. % -target -value) day (when (seq v) (day-of v))]
                               (did! dispatch! e i {:by-day day} (if day (str "set the date to " (date day)) "removed the date")))}))
    (el/div {:class "env-helpers"} (el/span {} "Helping")
      (mapv (fn [id]
              (let [on? (contains? helpers id)]
                (el/label {:key (str id)} (el/input {:type "checkbox" :checked on?
                                                     :on-change #(did! dispatch! e i {:helpers (toggle (or helpers #{}) id)} (str (if on? "removed " "asked ") (if (= :you id) "yourself" (w/label id)) (if on? "" " to help")))})
                  (el/span {} (member id)))))
            (remove #{who} (:members (w/rooms room)))))))

(defn- next-step "What can be done about an issue now, and by whom." [dispatch! e {:keys [id who options solved? written? how] :as i}]
  (let [asks (w/asks i)]
    (cond
      how (el/p {:class "env-meta"} how)
      (:request i)
      (let [{:keys [step who branch no?]} (:request i) open (button "See the plan" #(go! dispatch! e :history {:timeline :ahead :branch branch}) "thread-action")]
        (if no?
          (el/div {:class "env-actions"} (button "Take the step out" #(change! dispatch! (dissoc e :issue) (fn [w] (tl/drop-step w branch step (random-uuid))))) open)
          (el/div {:class "env-actions"}
            (button (str (w/label who) " agrees") #(change! dispatch! (dissoc e :issue) (fn [w] (tl/answer w step true))))
            (button (str (w/label who) " says no") #(change! dispatch! e (fn [w] (tl/answer w step false))))
            open)))
      (:proposal i) (proposal dispatch! e i)
      solved? (el/div {:class "env-proposal"}
                (el/p {} (el/strong {} (str (name-of who) (if (= :you who) " say" " says") " it is solved. ")) (if (= :you asks) "You raised it, so you decide." (str (w/label asks) " raised it and has to agree.")))
                (if (= id (:reopening e))
                  (el/form {:class "env-form" :on-submit (fn [^js ev] (.preventDefault ev)
                                                           (let [reason (.get (js/FormData. (.-currentTarget ev)) "reason")] (change! dispatch! (dissoc e :reopening) #(w/reopen % i :you reason))))}
                    (el/input {:name "reason" :class "env-title-input" :aria-label "What is missing" :placeholder "What is missing?" :required true})
                    (el/button {:type "submit" :class "desk-action"} "Send"))
                  (when (= :you asks)
                    (el/div {:class "env-actions"} (button "Yes, solved" #(change! dispatch! (dissoc e :issue) (fn [w] (w/agree w i :you))))
                      (button "Not yet" #(put! dispatch! (assoc e :reopening id)) "thread-action")))))
      written? (el/div {:class "env-actions"}
                 (if (or (nil? who) (= :you who)) (button "It is solved" #(change! dispatch! (cond-> e (= :you asks) (dissoc :issue)) (fn [w] (-> (w/place w id {:who :you}) (w/solved (assoc i :who :you) :you)))))
                   (el/span {:class "env-meta"} (str (w/label who) " says when it is solved."))))
      :else (el/div {:class "env-actions"} (mapv (fn [[label changes]] (button label #(settle! dispatch! e i label changes))) options)))))

(defn- says "One line of a conversation." [k {:keys [by day text did?]}]
  (if did?
    (el/p {:key k :class "env-meta env-did"} (str (name-of by) " " text " · " (date day)))
    (el/div {:key k :class "env-say"} (el/strong {} (name-of by)) (el/element :small {} (str " " (date day))) (el/p {} text))))

(defn- discussion [dispatch! {:keys [world] :as e} {:keys [id was] :as i}]
  (let [id (or was id) said (filterv #(and (= id (:issue %)) (not (:card? %))) (:talk world))]
    (el/div {:class "env-talk"}
      (mapv says (range) said)
      (el/form {:class "env-form" :on-submit (fn [^js ev] (.preventDefault ev)
                                               (let [form (.-currentTarget ev) text (str/trim (.get (js/FormData. form) "text"))]
                                                 (.reset form)
                                                 (when (seq text) (put! dispatch! (update e :world w/tell (assoc i :id id) :you {:text text})))))}
        (el/input {:name "text" :class "env-title-input" :aria-label "Reply" :placeholder (str "Reply in " (:name (w/rooms (:room i))) "…") :required true})
        (el/button {:type "submit" :class "desk-action"} "Send")))))

(defn- issue [dispatch! e {:keys [id title why facts commitment with day note room by] :as i}]
  (el/section {:key (str id) :class "env-issue"}
    (el/div {:class "env-line"} (el/h3 {} title) (when-let [n (:qty commitment)] (el/strong {:class "env-amount"} (money n))))
    (el/p {:class "env-meta"}
      (when-let [text (when-text i)] (el/span {:class (when (and day (neg? day)) "env-bad")} text))
      (when with (el/span {} (party dispatch! e with)))
      (el/span {} (if by (str "Raised by " (if (= :you by) "you" (w/label by))) "Found by Simmis. It closes by itself once it is no longer true.")))
    (when-not (str/blank? why) (el/p {} why))
    (when note (el/p {:class "env-meta"} note))
    (when facts (el/div {:class "env-facts"} (mapv fact facts)))
    (when-not (:request i) (people dispatch! e i))
    (next-step dispatch! e i)
    (el/h4 {} "Discussion in " (link (:name (w/rooms room)) #(put! dispatch! (assoc (dissoc e :issue) :as :room :view-room room))))
    (discussion dispatch! e i)))

(defn- card [dispatch! e {:keys [id title who helpers day by-day room column how solved?] :as i}]
  (let [closed? (some? how)]
    (el/button {:key (str id) :class "env-card" :draggable (if closed? "false" "true") :data-issue (str id)
                :on-dragstart (fn [^js ev] (.setData (.-dataTransfer ev) "text/plain" (str id)))
                :on-click (fn [_] (when-not closed? (put! dispatch! (assoc e :issue id))))}
      (el/span {:class "env-card-title"} title)
      (el/element :small {:class (when (and (or (and day (neg? day)) (and by-day (neg? by-day))) (not= column :done)) "env-bad")}
        (or how (str/join " · " (remove nil? [(when-text i) (when by-day (str "Solve by " (date by-day)))]))))
      (el/element :small {} (str/join " · " (remove nil? [(:name (w/rooms room)) (if who (str (member who) (when (seq helpers) (str " +" (count helpers)))) (when-not closed? "Nobody yet"))
                                                         (when solved? "Solved? Please confirm") (when (:proposal i) "Proposal ready")]))))))

(defn- room-card "An issue inside a conversation. It is the issue itself, so it can be worked on here." [dispatch! e id]
  (let [{:keys [title column who helpers] :as i} (find-issue (:world e) id) more? (contains? (:more-cards e) id) replies (count (filter #(and (= id (:issue %)) (not (:card? %)) (not (:did? %))) (:talk (:world e)))) open? (contains? (:open-cards e) id)]
    (if (nil? i) (el/p {:class "env-meta"} "This issue is no longer open.")
      (el/div {:class "env-room-card"}
        (el/div {:class "env-line"} (el/strong {} title) (el/span {:class (str "env-state" (when (= :done column) " good"))} (some (fn [[c text]] (when (= c column) text)) w/columns)))
        (el/p {:class "env-meta"}
          (when-not (:how i) (el/span {} (if who (str (name-of who) (when (seq helpers) (str ", with help from " (str/join ", " (map (comp str/lower-case name-of) (filter #{:you} helpers))) (when (and (helpers :you) (next helpers)) ", ") (str/join ", " (map name-of (remove #{:you} helpers)))))) "Nobody responsible yet")))
          (el/span {} (when-text i)) (by-when i))
        (when (and more? (not (:how i)) (not (:request i))) (people dispatch! e i))
        (next-step dispatch! e i)
        (el/div {:class "env-actions"}
          (button (cond open? "Hide discussion" (zero? replies) "Discuss" :else (str replies (if (= 1 replies) " reply" " replies"))) #(put! dispatch! (update e :open-cards (fn [s] (toggle (or s #{}) id)))) "thread-action")
          (when-not (or (:how i) (:request i)) (button (if more? "Less" "Change who and when") #(put! dispatch! (update e :more-cards (fn [s] (toggle (or s #{}) id)))) "thread-action"))
          (when-not (:how i) (button "Open issue" #(put! dispatch! (assoc e :issue id)) "thread-action")))
        (when open? (discussion dispatch! e i))))))

(defn- room-view [dispatch! {:keys [world view-room] :as e}]
  (let [room (or view-room :clients) said (filterv #(and (= room (:room %)) (or (:card? %) (nil? (:issue %)))) (:talk world))]
    (el/div {:class "env-room"}
      (el/h4 {} (str (:name (w/rooms room)) " · " (str/join ", " (map name-of (:members (w/rooms room))))))
      (when (empty? said) (el/p {:class "env-meta"} "Nothing has been said here yet."))
      (mapv (fn [k {:keys [by day issue text]}]
                          (el/div {:key k :class "message-row"}
                            (el/span {:class "message-avatar"} (subs (name-of by) 0 1))
                            (el/div {:class "message-body"}
                              (el/strong {} (name-of by)) (el/element :small {} (str " " (date day)))
                              (if issue (room-card dispatch! e issue) (el/p {} text)))))
            (range) said)
      (el/form {:class "env-form" :on-submit (fn [^js ev] (.preventDefault ev)
                                               (let [form (.-currentTarget ev) data (js/FormData. form) text (str/trim (.get data "text")) id (random-uuid)]
                                                 (.reset form)
                                                 (when (seq text)
                                                   (put! dispatch! (update e :world (fn [w] (if (.get data "issue")
                                                                                              (-> w (update :added conj {:id id :title text :room room :by :you}) (update :talk conj {:room room :by :you :day 0 :issue id :card? true}))
                                                                                              (update w :talk conj {:room room :by :you :day 0 :text text}))))))))}
        (el/input {:name "text" :class "env-title-input" :aria-label "Message" :placeholder (str "Write in " (:name (w/rooms room)) "…") :required true})
        (el/label {} (el/input {:type "checkbox" :name "issue"}) (el/span {} "Make it an issue"))
        (el/button {:type "submit" :class "desk-action"} "Send")))))

(defn issues [state dispatch!]
  (let [{:keys [world view-room view-who as adding-issue?] :or {as :board} :as e} (env state)
        found (concat (w/issues world :harbor) (:closed world))
        shown (filterv #(and (or (nil? view-room) (= view-room (:room %))) (case view-who nil true :you (mine? %) :nobody (and (nil? (:who %)) (not (:how %))) (or (= view-who (:who %)) (contains? (:helpers %) view-who)))) found)
        by (group-by :column shown)
        chosen (some #(when (= (:id %) (:issue e)) %) found)
        waiting (count (filter #(and (= :var (:who %)) (= :doing (:column %)) (not (:written? %))) found))
        pending (count (session/awaiting (:proposals state)))]
    (page state dispatch! "Issues"
      (if chosen
        (el/div {:key "issue"} (link "All issues" #(put! dispatch! (dissoc e :issue :sending-back?))) (issue dispatch! e chosen))
        (el/div {:key "all"}
          (tabs as #(put! dispatch! (assoc e :as %)) [[:board "Board"] [:list "List"] [:room "In the room"]])
          (if (= as :room) (room-view dispatch! e)
          (el/div {}
          (el/div {:class "env-filter"}
            (mapv (fn [[id text]] (el/button {:key text :class "thread-action" :aria-pressed (= id view-who) :on-click (fn [_] (put! dispatch! (assoc e :view-who id)))} text))
                  [[nil "Everyone"] [:you "Mine"] [:noor "Noor"] [:var "Vár"] [:nobody "Nobody yet"]]))
          (el/div {:class (if (= as :board) "env-board env-wide" "env-list")}
            (mapv (fn [[column label]]
                    (let [cards (by column)]
                      (when (or (= as :board) (seq cards))
                        (el/section {:key (str column) :class "env-column"
                                     :on-dragover (fn [^js ev] (.preventDefault ev))
                                     :on-drop (fn [^js ev] (.preventDefault ev)
                                                (let [id (.getData (.-dataTransfer ev) "text/plain")]
                                                  (when-let [i (some #(when (= id (str (:id %))) %) (w/issues world :harbor))]
                                                    (cond (not= column :done) (did! dispatch! e i {:column column :solved? nil} (str "moved it to " label))
                                                          (:written? i) (change! dispatch! e (fn [w] (w/solved (w/place w (:id i) {:who (:who i :you)}) i :you)))
                                                          :else (change! dispatch! e (fn [w] (w/place w (:id i) {:note "This closes by itself once it is no longer true."})))))))}
                          (el/h4 {} (str label " " (count cards)))
                          (mapv #(card dispatch! e %) cards)))))
                  w/columns))
          (el/div {:class "env-actions"}
            (if adding-issue?
              (el/form {:class "env-actions" :on-submit (fn [^js ev]
                                  (.preventDefault ev)
                                  (let [data (js/FormData. (.-currentTarget ev))]
                                    (put! dispatch! (let [id (random-uuid) who (.get data "who") until (.get data "by")]
                                                      (cond-> (-> (dissoc e :adding-issue?) (update-in [:world :added] conj {:id id :title (.get data "title") :room (keyword (.get data "room"))}))
                                                        (seq who) (update :world w/place id {:who (keyword who) :column :doing})
                                                        (seq until) (update :world w/place id {:by-day (day-of until)}))))))}
                (el/input {:name "title" :class "env-title-input" :aria-label "Issue" :placeholder "What is wrong, or what needs deciding?" :required true})
                (el/element :select {:name "room" :aria-label "Room" :on-change #(put! dispatch! (assoc e :adding-room (keyword (.. % -target -value))))}
                  (mapv (fn [[id {:keys [name]}]] (el/element :option {:key id :value (cljs.core/name id)} name)) w/rooms))
                (el/element :select {:name "who" :aria-label "Responsible"} (who-options nil (:adding-room e :office) "Nobody yet"))
                (el/input {:name "by" :type "date" :aria-label "Solve by" :min (iso 0)})
                (el/button {:type "submit" :class "desk-action"} "Add"))
              (button "Add an issue" #(put! dispatch! (assoc e :adding-issue? true))))
            (when (pos? waiting) (button "Let Vár work now" #(put! dispatch! (-> (assoc e :before world) (assoc :world (sim/work-through world (assumed e) :var)))))))
          (el/p {:class "env-meta"} (str "Vár works through its issues every morning and proposes what to do. " waiting " waiting for its next round."))
          (when (pos? pending) (el/p {} (link (str pending " proposals in your real workspace") #(dispatch! [:layout :open :proposals])))))))))))

;; ---- Goals

(def ^:private helps "What each single step does for the goals, the best for `id` first." 
  (memoize (fn [world assumed id]
             (let [now (:chance (sim/simulate world assumed futures))]
               (->> sim/moves
                    (keep (fn [[kind x]]
                            (let [change (if (= kind :rules) [:rule x (sim/rules x)] x)]
                              (when (if (= kind :rules) (not (contains? (:rules world) x)) (w/possible? world x))
                                (let [then (:chance (sim/simulate (w/apply-change world change) assumed futures))]
                                  {:change change :now (now id) :then (then id)
                                   :average-now (sim/score {:chance now}) :average (sim/score {:chance then})
                                   :worse (for [g (w/measured (:goals world)) :when (and (not= id (:id g)) (<= (- (then (:id g)) (now (:id g))) -0.05))] (w/goal-name g))})))))
                    (filter #(>= (- (:then %) (:now %)) 0.05))
                    (sort-by (comp - :then)))))))

(defn- propose! "A person's proposal goes on the issue it solves, or on a new one." [dispatch! e issue-id title room proposal]
  (let [exists? (some #(= issue-id (:id %)) (w/issues (:world e) :harbor))
        id (if exists? issue-id [:proposed (random-uuid)])]
    (go! dispatch! (-> (dissoc e :helping :changing) (assoc :before (:world e))
                       (cond-> (not exists?) (update-in [:world :added] conj {:id id :title title :room room}))
                       (update :world w/place id {:column :review :who :you :proposal proposal}))
         :inbox {:issue id})))


(defn- goal-fields [{:keys [least until]}]
  [(when least (el/label {:key "least"} (el/span {} "At least") (el/input {:name "least" :type "number" :value (str least) :min "0" :step "any" :required true})))
   (when until (el/label {:key "until"} (el/span {} "Until") (el/input {:name "until" :type "date" :value (iso until) :min (iso 1) :max (iso sim/horizon) :required true})))])
(defn- goal-values [^js ev]
  (.preventDefault ev)
  (let [data (js/FormData. (.-currentTarget ev)) least (.get data "least") until (.get data "until")]
    (cond-> {} least (assoc :least (js/parseInt least)) until (assoc :until (day-of until)))))

(defn- change-goal [dispatch! {:keys [admin?] :as e} {:keys [id] :as g}]
  (el/form {:class "env-form"
            :on-submit (fn [ev]
                         (let [values (goal-values ev) change [:set-goal id values]]
                           (if admin? (act! dispatch! (dissoc e :changing) [change])
                             (propose! dispatch! e nil (str "Change a goal: " (w/goal-name g)) :office
                                       {:label (w/goal-name (merge g values)) :changes [change]}))))}
    (vec (remove nil? (goal-fields g)))
    (el/button {:type "submit" :class "desk-action"} (if admin? "Save" "Propose this change"))
    (when admin? (el/button {:type "button" :class "thread-action" :on-click #(act! dispatch! (dissoc e :changing) [[:drop-goal id]])} "Drop this goal"))
    (el/button {:type "button" :class "thread-action" :on-click #(put! dispatch! (dissoc e :changing))} "Cancel")))

(defn- help-list [dispatch! {:keys [world] :as e} {:keys [id unit] :as g} issue-id]
  (let [found (helps world (assumed e) id)]
    (el/div {:class "env-help"}
      (if (empty? found)
        (el/p {} "No single step helps by 5 points or more. Several together might.")
        (mapv (fn [{:keys [change now then worse average average-now]}]
                (el/div {:key (str change) :class "env-row"}
                  (el/span {:class "env-what"} (w/text change)
                    (when (seq worse) (el/element :small {:class "env-warn"} (str " Makes it harder to: " (str/join "; " worse)))))
                  (el/span {} (chance now) " → " (chance then))
                  (button "Propose" #(propose! dispatch! e issue-id (str "Goal at risk: " (w/goal-name g)) (w/room-of unit)
                                               {:label (w/text change) :changes [change] :now average-now :then average}) "thread-action")))
              found))
      (el/div {:class "env-actions"}
        (link "Try several together" #(go! dispatch! e :history {:timeline :ahead}))))))

(defn goals [state dispatch!]
  (let [{:keys [world adding? changing helping admin?] :as e} (env state)
        shown (w/measured (:goals world))
        qualities (remove (set shown) (:goals world))
        chances (:chance (simulate world (assumed e) futures))
        found (w/issues world :harbor)
        issue-of (fn [id blocker] (:id (first (filter #(or (= id (:id (:goal %))) (and blocker (= (:id blocker) (:id %)))) found))))]
    (page state dispatch! "Goals"
      (el/p {:key "how" :class "env-meta"} (str "Goals hold for the whole company. " (if admin? "As an admin you can change them." "Admins change them, and anyone can propose a change.")
                                                " The chance to reach each comes from " futures " simulated futures."))
      (el/div {:key "goals"}
        (mapv (fn [{:keys [id unit measure least until] :as g}]
                (let [{:keys [state now low low-agreed blocker day next]} (w/judge world g) issue-id (issue-of id blocker) met? (= state :met)]
                  (el/section {:key (str id) :class "env-issue"}
                    (el/div {:class "env-line"} (el/h3 {} (w/goal-name g)) (if met? (el/span {:class "env-state good"} "Reached") (chance (chances id))))
                    (el/p {:class "env-meta"} (el/span {} (w/label unit)))
                    (case measure
                      :cash (el/p {} (str (money now) " today. Lowest " (money (second low)) " on " (date (first low))
                                          " if people pay as they usually do, " (money (second low-agreed)) " if everyone pays on time."))
                      :sales (el/div {}
                               (el/div {:class "env-bar"} (el/div {:style {:width (str (min 100 (js/Math.round (/ (* 100 now) least))) "%")}}))
                               (el/p {} (str (money now) " of " (money least) " signed.")))
                      :done (el/p {} (cond met? "Delivered." blocker (str "Waits for " (:what blocker) " from " (w/label (:from blocker)) ".")
                                           :else (str "Expected " (date (w/arrives world :likely (get-in world [:commitments (:commitment g)]))) ".")))
                      :tax (el/p {} (if next (str "Next: " (:what next) ", " (date (w/due world next)) ".") "Nothing open."))
                      :credit (el/p {} (str "Lasts until " (date day) " at the current pace.")))
                    (cond
                      (= id changing) (change-goal dispatch! e g)
                      :else (el/div {:class "env-actions"}
                              (when issue-id (button "Open the issue" #(go! dispatch! e :inbox {:issue issue-id}) "thread-action"))
                              (when-not (or met? (>= (chances id) 0.98))
                                (button (if (= id helping) "Hide what would help" "What would help?") #(put! dispatch! (if (= id helping) (dissoc e :helping) (assoc e :helping id))) "thread-action"))
                              (when (or until admin?) (button (if admin? "Change" "Propose a change") #(put! dispatch! (assoc e :changing id)) "thread-action"))))
                    (when (= id helping) (help-list dispatch! e g issue-id)))))
              shown))
      (el/div {:key "qualities"}
        (mapv (fn [{:keys [id criterion text] :as g}]
                (el/section {:key (str id) :class "env-issue"}
                  (el/div {:class "env-line"} (el/h3 {} (w/goal-name g)) (el/span {:class "env-state"} "Read by judges"))
                  (el/p {:class "env-meta"} (or text (get-in learning/criteria [criterion :text])))
                  (when admin? (el/div {:class "env-actions"} (button "Drop" #(act! dispatch! e [[:drop-goal id]]) "thread-action")))))
              qualities))
      (el/div {:key "add"}
        (case adding?
          :cash (el/form {:class "env-form" :on-submit #(act! dispatch! (dissoc e :adding?) [[:goal (merge {:id (random-uuid) :unit :harbor :measure :cash} (goal-values %))]])}
                  (goal-fields {:least 8000 :until 30}) (el/button {:type "submit" :class "desk-action"} "Add goal"))
          :judged (el/form {:class "env-form" :on-submit (fn [^js ev] (.preventDefault ev)
                                                           (act! dispatch! (dissoc e :adding?)
                                                                 [[:goal {:id (random-uuid) :unit :harbor :measure :judged :what (.get (js/FormData. (.-currentTarget ev)) "what")
                                                                          :text "New. No judge has read the record for this yet."}]]))}
                    (el/input {:name "what" :class "env-title-input" :aria-label "Goal" :placeholder "For example: Answer every customer within a day" :required true})
                    (el/button {:type "submit" :class "desk-action"} "Add goal"))
          (when admin?
            (el/div {:class "env-actions"} (button "Add a money goal" #(put! dispatch! (assoc e :adding? :cash))) (button "Add a goal in words" #(put! dispatch! (assoc e :adding? :judged)))))))
      (el/div {:key "told"}
        (el/details {}
          (el/summary {} "What every assistant is told")
          (el/pre {:class "env-told"} (learning/briefing world)))))))

;; ---- Relations

(defn- owed-row [dispatch! e who c]
  (let [{:keys [world]} e day (w/due world c)]
    (el/div {:key (:id c) :class "env-row"}
      (el/span {:class (str "env-when" (when (neg? day) " env-bad"))} (when-due day))
      (el/span {:class "env-what"} (:what c)
        (when (:rule c) (el/element :small {} (str " · " (:rule c))))
        (when (:estimate? c) (el/element :small {} " · Estimate")))
      (when who (el/span {:class "env-who"} (party dispatch! e who)))
      (el/strong {:class "env-amount"} (if (:qty c) (money (:qty c)) (if (:hours c) (str (:hours c) " h") "")))
      (link (case (:does c) :pay "Paid" :file "Filed" "Done") #(act! dispatch! e [[:keep (:id c)]])))))

(defn relations [state dispatch!]
  (let [{:keys [world view] :as e} (env state)
        rows (w/relations world view)
        {:keys [id name] :as chosen} (some #(when (= (:id %) (:party e)) %) rows)]
    (page state dispatch! "Relations"
      (if chosen
        (let [{:keys [place habit terms]} (or (w/parties id) (get-in world [:leads id]))
              side (fn [d] (filter #(= d (w/direction view %)) (:open chosen)))
              column (fn [title cs]
                       (el/div {:key title}
                         (el/h4 {} title)
                         (if (seq cs) (mapv #(owed-row dispatch! e nil %) cs) (el/p {:class "env-meta"} "Nothing open"))))]
          (el/div {:key "party"}
            (link "All relations" #(put! dispatch! (dissoc e :party)))
            (el/h3 {:class "env-title"} name)
            (el/p {:class "env-meta"} (when-not (str/blank? place) (el/span {} place))
              (when-not (str/blank? habit) (el/span {} habit)))
            (when (and (= id :birke) (:offer world))
              (let [o (some #(when (= :offer (:id %)) %) (w/issues world view))] (when o (link "Open the issue" #(go! dispatch! e :inbox {:issue :offer})))))
            (column (str name " owes " (if (= view :harbor) "us" (w/label view))) (side :in))
            (column (str (if (= view :harbor) "We owe " (str (w/label view) " owes ")) name) (side :out))
            (when terms (el/div {} (el/h4 {} "Agreed") (el/p {} terms)))
            (when-not (= "Inside the company" (:group chosen))
              (el/div {} (el/h4 {} "Shared") (el/p {:class "env-meta"} "Here: the room, files and contacts you share with them.")))))
        (el/div {:key "list"}
          (mapv (fn [[group members]]
                  (el/div {:key group}
                    (el/h4 {} group)
                    (mapv (fn [{:keys [id name in out late open]}]
                            (el/button {:key id :class "env-party" :on-click (fn [_] (put! dispatch! (assoc e :party id)))}
                              (el/strong {} name)
                              (el/span {:class (when late "env-bad")}
                                (cond late "Something is late" (and (empty? open) (= id :birke)) "Waits for your answer" (empty? open) "Nothing agreed yet"
                                      :else (str "Next " (when-due (w/due world (first open))))))
                              (el/span {:class "env-amount"} (when (pos? in) (str "owes " (money in))))
                              (el/span {:class "env-amount"} (when (pos? out) (str "gets " (money out))))))
                          members)))
                (map (juxt (comp :group first) identity) (partition-by :group rows))))))))

;; ---- Resources

(defn resources [state dispatch! books]
  (let [{:keys [world view tab] :or {tab :have} :as e} (env state)
        in (w/inside view)
        tab! #(put! dispatch! (assoc e :tab %))
        cash (reduce + (vals (select-keys (:levels world) in)))
        cs (filter #(= :pay (:does %)) (w/seen world view))
        sum (fn [d] (reduce + (map :qty (filter #(= d (w/direction view %)) cs))))
        [_ low] (w/lowest (w/cash world view :likely))
        [_ need have] (last (w/work world))
        row (fn [title now promised coming free note bad?]
              (el/element :tr {:key title}
                (el/element :td {} (el/strong {} title) (el/element :small {} note))
                (el/element :td {} now) (el/element :td {} promised) (el/element :td {} coming)
                (el/element :td {:class (when bad? "env-bad")} free)))]
    (if (= tab :books)
      (page state dispatch! "Resources"
        (tabs tab tab! [[:have "What we have"] [:owed "Owed and expected"] [:books "Books"]])
        (el/div {:key "books" :class "env-real-view"} (books state dispatch!)))
      (page state dispatch! "Resources"
        (tabs tab tab! [[:have "What we have"] [:owed "Owed and expected"] [:books "Books"]])
        (if (= tab :have)
          (el/div {:key "have" :class "env-table"}
            (el/element :table {}
              (el/element :thead {} (el/element :tr {} (mapv #(el/element :th {:key %} %) ["" "Now" "Promised away" "Coming in" "Free to use"])))
              (el/element :tbody {}
                (vec (remove nil?
                  [(when (some in [:harbor :studio :lab])
                     (row "Money" (money cash) (money (sum :out)) (money (sum :in)) (money (max 0 low)) "CAD, next 45 days" (neg? low)))
                   (when (in :studio) (row "Working time" (str (* 7 (:hours world)) " h a week") (str need " h") "" (str (- have need) " h") "until the last delivery" (> need have)))
                   (when (in :lab) (row "AI credit" (str (:credit world)) (str (:burn world) " a day") "" (str "lasts until " (date (w/credit-lasts world))) "Research" false))]))))
            (el/p {:class "env-meta"} "Free to use is what you can spend today and still keep every promise, if others pay as they usually do."))
          (let [line (w/cash world view :likely 70)
                balance (into {} (map (juxt first second)) line)
                rows (sort-by first (map (juxt #(w/arrives world :likely %) identity) cs))]
            (el/div {:key "owed" :class "env-table"}
              (el/element :table {}
                (el/element :thead {} (el/element :tr {} (mapv #(el/element :th {:key %} %) ["Expected" "" "With" "In" "Out" "Left after"])))
                (el/element :tbody {}
                  (mapv (fn [[day c]]
                          (let [d (w/direction view c) late (- day (w/due world c))]
                            (el/element :tr {:key (:id c)}
                              (el/element :td {} (date day) (when (pos? late) (el/element :small {:class "env-bad"} (str "due " (date (w/due world c))))))
                              (el/element :td {} (:what c) (when (:estimate? c) (el/element :small {} "Estimate")))
                              (el/element :td {} (party dispatch! e (if (= d :in) (:from c) (:to c))))
                              (el/element :td {} (if (= d :in) (money (:qty c)) ""))
                              (el/element :td {} (if (= d :out) (money (:qty c)) ""))
                              (el/element :td {:class (when (< (balance day 0) 5000) "env-bad")} (money (balance day 0))))))
                        rows))))))))))

;; ---- Timelines

(defn- line [x y values] (str/join " " (map-indexed (fn [day n] (str (if (zero? day) "M" "L") (x day) " " (y n))) values)))

(defn- chart [now tried floor]
  (let [shown (remove nil? [now tried])
        values (cons 0 (mapcat #(concat (:poor %) (:good %)) shown))
        top (* 1.05 (apply max values)) bottom (min 0 (* 1.05 (apply min values)))
        x #(js/Math.round (+ 50 (* 7 %))) y #(js/Math.round (- 220 (* 200 (/ (- % bottom) (- top bottom)))))
        step (if (> top 60000) 20000 10000)
        band (fn [{:keys [poor good]}] (str (line x y good) " " (str/replace (str/join " " (map (fn [day n] (str "L" (x day) " " (y n))) (range sim/horizon -1 -1) (rseq poor))) "M" "L") " Z"))
        ;; Labels are HTML: Spindel renders an SVG :text element as a text node.
        mark (fn [k px py text] (el/span {:key k :style {:left (str (/ px 7) "%") :top (str (/ py 2.5) "%")}} text))]
    (el/div {:class "env-chart"}
      (el/svg {:viewBox "0 0 700 250" :role "img" :aria-label "Expected bank balance over the next 90 days"}
        (el/element :path {:key "zero" :class "zero" :d (str "M50 " (y 0) " H680")})
        (el/element :path {:key "floor" :class "floor" :d (str "M50 " (y floor) " H680")})
        (vec (mapcat (fn [[id r]]
                       (when r [(el/element :path {:key (str id "band") :class (str "band " id) :d (band r)})
                                (el/element :path {:key (str id "line") :class (str "line " id) :d (line x y (:middle r))})]))
                     [["likely" now] ["tried" tried]])))
      (el/div {:class "env-axis"}
        (-> (mapv (fn [day] (mark (str "x" day) (x day) 236 (date day))) [0 20 40 60 80])
            (into (map (fn [n] (mark (str "y" n) 0 (y n) (if (zero? n) "0" (str (/ n 1000) "k"))))) (filterv #(< bottom % top) (range -40000 100001 step)))
            (conj (mark "goal" 610 (- (y floor) 9) "Your goal")))))))

;; The graph of futures. Days are across, the real timeline is the first lane.

(def ^:private first-day -22)
(def ^:private last-day 45)
(def ^:private lane-height 40)
(defn- across [day] (* 100 (/ (- (min last-day (max first-day day)) first-day) (- last-day first-day))))
(defn- down [lane] (+ (* lane lane-height) (/ lane-height 2)))
(def ^:private kind-names {:happened "Happened" :decision "Decision" :assumption "Assumption"})
(defn- step-text [{:keys [text change]}] (or text (w/text change)))
(defn- person [id] (cond (= :you id) "You" (keyword? id) (w/label id) :else id))

(defn- waits-for "Who has not answered yet." [world id] (distinct (for [{:keys [branch who no?]} (vals (:requests world)) :when (and (= id branch) (not no?))] (w/label who))))

(defn- node [k lane day {:keys [kind wrong? change] :as step}]
  (el/i {:key k :class (str "env-node " (name kind) (when wrong? " wrong") (when (tl/condition change) " waits")) :title (str (kind-names kind) ": " (step-text step))
         :style {:left (str (across day) "%") :top (str (down lane) "px")}}))

(defn- days-axis []
  (el/div {:class "env-days"} (mapv (fn [day] (el/span {:key (str day) :style {:left (str (across day) "%")}} (if (zero? day) "Today" (date day)))) [-20 -10 0 10 20 30 40])))

(defn- graph-view [dispatch! {:keys [world branch] :as e}]
  (let [lanes (tl/layout world) height (* lane-height (inc (count lanes))) now (across 0)
        bend (fn [[a b]] (let [x1 (across (:day a)) y1 (down (:lane a)) turned (across (+ 3 (:day a))) y2 (down (:lane b)) mid (/ (+ x1 turned) 2)]
                           (str "M" x1 " " y1 (when (not= y1 y2) (str " C" mid " " y1 " " mid " " y2 " " turned " " y2)) " H" (across (:day b)))))
        chosen (set (map :id (tl/path (tl/graph world) (:heads (tl/branch world branch)))))
        lane (fn [id title note selected?]
               (el/button {:key (str id) :type "button" :class (str "env-lane" (when selected? " selected")) :aria-pressed (str selected?) :style {:height (str lane-height "px")}
                           :on-click (fn [_] (put! dispatch! (assoc (dissoc e :why) :branch (when-not selected? id))))}
                 (el/span {:title title} title) (el/element :small {} note)))]
    (el/div {:key "graph" :class "env-graph"}
      (el/div {:class "env-lanes"}
        (lane nil "Real timeline" "What happened and what is agreed" (nil? branch))
        (mapv (fn [{:keys [id name by] :as b}]
                (lane id name (str (case (tl/status world b) :proposal "Proposal" :scenario "Scenario" :ruled-out "Ruled out"
                                 :waiting (str "Waiting for " (str/join ", " (waits-for world id))) :declined "Not agreed") " · " (person by)) (= id branch))) lanes))
      (el/div {:class "env-field" :style {:height (str height "px")}}
        (el/svg {:viewBox (str "0 0 100 " height) :preserveAspectRatio "none" :aria-hidden "true"}
          (el/element :path {:key "today" :class "today" :d (str "M" now " 0 V" height)})
          (el/element :path {:key "past" :class "past" :d (str "M0 " (down 0) " H" now)})
          (el/element :path {:key "agreed" :class "agreed" :d (str "M" now " " (down 0) " H100")})
          (el/element :g {:key "lanes"}
            (mapv (fn [{:keys [id lane edges end] :as b}]
                    (el/element :path {:key (str id) :class (str "future " (name (tl/status world b)) (when (= id branch) " selected"))
                                       :d (str (str/join " " (map bend edges)) " M" (across end) " " (down lane) " H100")})) lanes))
          ;; the steps a selected branch shares with others
          (el/element :path {:key "shared" :class "future selected" :d (str/join " " (for [l lanes :when (not= branch (:id l)) [_ to :as edge] (:edges l) :when (chosen (:id to))] (bend edge)))}))
        (el/div {:key "nodes" :aria-hidden "true"}
          (-> (into [] (map-indexed (fn [i {:keys [day] :as s}] (node (str "past" i) 0 day s))) tl/past)
              (into (map-indexed (fn [i text] (node (str "log" i) 0 (- (* 0.8 i) (* 0.8 (dec (count (:log world))))) {:kind (if (str/starts-with? text "Happened") :happened :decision) :text text})) (:log world)))
              (into (map-indexed (fn [i {:keys [change] :as plan}] (let [c [:when (:if plan) change]] (node (str "plan" i) 0 (min 38 (get-in w/conditions [(:if plan) :day])) {:kind :decision :change c})))) (:plans world))
              (into (mapcat (fn [{:keys [lane steps]}] (map (fn [s] (node (str (:id s)) lane (:at s) s)) steps)) lanes)))))
      (days-axis)
      (el/p {:class "env-meta env-kinds"}
        (el/span {} (el/i {:class "env-node happened"}) "Happened") (el/span {} (el/i {:class "env-node decision"}) "Decision, ours to make") (el/span {} (el/i {:class "env-node decision waits"}) "Only if something holds") (el/span {} (el/i {:class "env-node assumption"}) "Assumption")))))

(defn- step-row [dispatch! {:keys [world] :as e} {:keys [id kind change made wrong?] :as s} skipped? asked? holds]
  (el/div {:key (str id) :class "env-row"}
    (el/i {:class (str "env-node " (name kind) (when wrong? " wrong") (when (tl/condition change) " waits"))})
    (el/span {:class "env-what"} (step-text s)
      (el/element :small {} (str " " (kind-names kind) (when holds (str ". Comes true in " (percent holds) " of the futures"))
                       (when-let [who (tl/agrees change)]
                         (let [who' (w/label who)] (cond (:no? s) (str ". " who' " said no") (:yes? s) (str ". " who' " agreed") (= who (:by s)) (str ", proposed by " who') asked? (str ". Asked " who') :else (str ", needs a yes from " who'))))
                       (when (neg? made) (str ", added " (date made)))
                       (cond wrong? ". It did not happen." skipped? ". Already so, or no longer possible."))))
    (when (and asked? (tl/needs s) (not (:no? s)))
      (el/span {:class "env-settle"}
        (button (str (w/label (tl/needs s)) " agrees") #(put! dispatch! (-> (assoc e :before world) (update :world tl/answer id true))) "thread-action")
        (button "Says no" #(put! dispatch! (-> (assoc e :before world) (update :world tl/answer id false))) "thread-action")))
    (when (and (= :assumption kind) (not wrong?))
      (el/span {:class "env-settle"}
        (button "It happened" #(put! dispatch! (-> (assoc e :before world) (update :world tl/settle id true))) "thread-action")
        (button "It did not" #(put! dispatch! (-> (assoc e :before world) (update :world tl/settle id false))) "thread-action")))
    (when (and (= :decision kind) (tl/may-wait? change))
      (el/element :select {:class "env-if" :aria-label (str "When to " (step-text s)) :title "Whether this is done in any case"
                           :on-change #(let [v (.. % -target -value)] (put! dispatch! (update e :world tl/wait-for (:branch e) id (when (seq v) (keyword v)) (random-uuid))))}
        (into [(el/element :option {:key "always" :value "" :selected (nil? (tl/condition change))} "In any case")]
              (map (fn [[c {:keys [text]}]] (el/element :option {:key c :value (name c) :selected (= c (tl/condition change))} (str "Only if " text)))) w/conditions)))
    (el/button {:type "button" :class "thread-action" :aria-label (str "Remove " (step-text s)) :title "Remove from this branch"
                :on-click (fn [_] (put! dispatch! (update e :world tl/drop-step (:branch e) id (random-uuid))))} "×")))

(defn- plans-view "What is agreed for the case that something holds." [dispatch! {:keys [world] :as e} {:keys [fires]}]
  (when (seq (:plans world))
    (el/div {:key "plans"}
      (el/h4 {} "Agreed for later")
      (mapv (fn [{:keys [change] :as plan}]
              (let [settle (fn [true?] #(put! dispatch! (-> (assoc e :before world) (update :world w/come-true plan true?))))]
                (el/div {:key (pr-str plan) :class "env-row"}
                  (el/i {:class "env-node decision waits"})
                  (el/span {:class "env-what"} (w/text [:when (:if plan) change])
                    (el/element :small {} (str " Comes true in " (percent (get fires plan 0)) " of the futures")))
                  (el/span {:class "env-settle"} (button "It came true" (settle true) "thread-action") (button "It did not" (settle false) "thread-action")))))
            (:plans world)))))

(defn- branch-view [dispatch! {:keys [world branch why] :as e} {:keys [heads by] :as b} {:keys [fires]}]
  (let [steps (tl/path (tl/graph world) heads) skipped (set (map :id (:skipped (tl/replay world heads)))) kind (tl/status world b) needs (distinct (keep tl/needs (remove (comp skipped :id) steps)))
        options (tl/options world heads) others (remove #(= branch (:id %)) (:branches (tl/graph world)))
        choose (fn [label groups f]
                 (el/element :select {:key (str label (count steps)) :aria-label label :on-change #(let [v (.. % -target -value)] (when (seq v) (f (js/parseInt v))))}
                   (into [(el/element :option {:key "none" :value ""} label)]
                         (keep (fn [[title xs]] (when (seq xs) (el/element :optgroup {:key title :label title} (mapv (fn [[i text]] (el/element :option {:key i :value (str i)} text)) xs)))) groups))))
        numbered (map-indexed vector options)
        fork (fn [name f] (let [id (random-uuid)] (put! dispatch! (assoc (update e :world f {:id id :name name :by :you}) :branch id))))]
    (el/div {:key (str "branch" branch) :class "env-branch"}
      (el/div {:class "env-line"}
        (el/input {:class "env-name" :aria-label "Name of this branch" :value (:name b)
                   :on-change #(put! dispatch! (assoc-in e [:world :graph :branches] (mapv (fn [x] (if (= branch (:id x)) (assoc x :name (.. % -target -value)) x)) (:branches (tl/graph world)))))})
        (el/span {:class "env-meta"} (str "By " (person by))))
      (el/p {:class "env-meta"}
        (case kind
          :proposal (cond (empty? steps) "Nothing in it yet. Add a first step."
                      (seq needs) (str "A proposal. After your approval it still needs a yes from " (str/join " and " (map w/label needs)) ". It takes effect as a whole, once everyone has agreed.")
                      :else "A proposal. Every step is ours to decide, so it can be approved.")
          :waiting (str "You approved it. It takes effect when " (str/join " and " (waits-for world branch)) (if (next (waits-for world branch)) " have" " has") " agreed. Changing it withdraws your approval.")
          :declined "Somebody it needs said no. Take that step out to propose the rest."
          :scenario "A scenario. It assumes something nobody here can decide, so it cannot be approved."
          :ruled-out "Ruled out, because something it assumed did not happen."))
      (el/div {:key "steps"} (mapv #(step-row dispatch! e % (contains? skipped (:id %)) (= :waiting kind) (when-let [c (tl/condition (:change %))] (get fires {:if c :change (tl/plain (:change %))}))) steps))
      (when why (el/p {:class "env-bad"} why))
      (el/div {:class "env-actions env-branch-actions"}
        (when (= :proposal kind)
          (when (seq steps)
            (button (if (seq needs) (str "Approve and ask " (str/join " and " (map w/label needs))) "Approve")
              #(put! dispatch! (-> (if (seq needs) e (dissoc e :branch :against)) (assoc :before world) (update :world tl/approve branch))))))
        (when (= :waiting kind) (button "Take back" #(put! dispatch! (-> (assoc e :before world) (update :world tl/take-back branch)))))
        (when (and (#{:scenario :ruled-out} kind) (some #(= :decision (:kind %)) steps))
          (button "Propose its decisions"
            #(let [[first-one & more] (filter (fn [s] (= :decision (:kind s))) steps)]
               (explore! dispatch! e (str (step-text first-one) (when (seq more) (str " and " (count more) " more"))) :you
                         (fn [w new] (tl/decisions w branch new)) (map :change (cons first-one more))))))
        (when (not= :ruled-out kind)
          (choose "Add a step" (let [group (fn [ok?] (for [[i c] numbered :when (ok? c)] [i (w/text c)]))]
                                [["What we could do" (group #(and (= :decision (tl/kind-of %)) (not= :rule (first %))))]
                                 ["How we work" (group #(= :rule (first %)))]
                                 ["What could happen (assumption)" (group #(= :assumption (tl/kind-of %)))]])
            #(put! dispatch! (update e :world tl/extend-branch branch (nth options %) (random-uuid)))))
        (button "Branch from here" #(fork (str (:name b) ", and then") (fn [w new] (tl/fork w new heads []))) "thread-action")
        (when (seq others)
          (choose "Combine with" [["Branches" (map-indexed (fn [i o] [i (:name o)]) others)]]
            #(let [other (nth (vec others) %) id (random-uuid) {:keys [world why]} (tl/combine world b other {:id id :name (str (:name b) " + " (:name other)) :by :you})]
               (put! dispatch! (if why (assoc e :why why) (assoc (dissoc e :why) :world world :branch id))))))
        (button "Remove" #(put! dispatch! (-> (dissoc e :branch) (assoc :before world) (update :world tl/remove-branch branch))) "thread-action")))))

(defn- bars-view "Who does what until when, on the same days as the graph." [view [world result] [other-world other-result]]
  (let [before (into {} (mapcat (fn [[_ xs]] (map (juxt :id identity) xs))) (when other-world (tl/bars other-world other-result view)))
        pos (fn [a b] {:left (str (across a) "%") :width (str (max 0.6 (- (across b) (across a))) "%")})]
    (el/div {:key "bars" :class "env-bars"}
      (mapv (fn [[who xs]]
              (el/div {:key (name who) :class "env-bar-group"}
                (el/h5 {} (w/label who))
                (mapv (fn [{:keys [id what from to late-to due mark?]}]
                        (let [old (before id) late? (> to due)]
                          (el/div {:key (str id) :class "env-bar-row"}
                            (el/span {:title what} what)
                            (el/div {:class "env-track" :title (str (if mark? "Expected " (str (date from) " to ")) (date to) ". Due " (date due) (when (> late-to to) (str ". In a slow future " (date late-to))))}
                              (when (and old (not= (select-keys old [:from :to]) {:from from :to to})) (el/i {:key "old" :class "old" :style (pos (:from old) (:to old))}))
                              (when (> late-to to) (el/i {:key "slow" :class "slow" :style (pos to late-to)}))
                              (if mark? (el/i {:key "mark" :class (str "mark" (when late? " late")) :style {:left (str (across to) "%")}})
                                (el/i {:key "bar" :class (str "bar" (when late? " late")) :style (pos from to)}))
                              (el/i {:key "due" :class "due" :style {:left (str (across due) "%")}})))))
                      xs)))
            (tl/bars world result view))
      (days-axis)
      (el/p {:class "env-meta env-kinds"}
        (el/span {} (el/i {:class "bar"}) "Work") (el/span {} (el/i {:class "slow"}) "Until here in 9 of 10 futures") (el/span {} (el/i {:class "due"}) "Due") (el/span {} (el/i {:class "bar late"}) "Usually late")
        (when other-world (el/span {} (el/i {:class "old"}) "Compared with"))))))

(def ^:private timeline-tabs [[:ahead "Futures"] [:model "Business model"] [:record "Track record"] [:past "What happened"]])

(defn- ahead [dispatch! {:keys [world view branch against] :as e}]
  (let [a (assumed e) b (tl/branch world branch) e (cond-> e (nil? b) (dissoc :branch)) other (when b (tl/branch world against))
        future-of (fn [b] (let [w (:world (tl/replay world (:heads b)))] [w (simulate w a futures)]))
        real [world (simulate world a futures)] chosen (when b (future-of b)) base (if other (future-of other) real)
        [_ now] base [_ tried] chosen base-name (if other (:name other) "The real timeline")]
    (el/div {:key "ahead"}
      (graph-view dispatch! e)
      (el/div {:class "env-actions"}
        (button "New branch" #(let [id (random-uuid)] (put! dispatch! (-> (assoc e :branch id) (update :world tl/fork {:id id :name "New branch" :by :you} [] [])))))
        (button "Search for a better one" #(let [{:keys [changes rules]} (sim/improve (dissoc world :graph :log :talk) a 100) all (into (vec changes) (map tl/rule) rules)]
                                             (explore! dispatch! e "Found by search" "Search" (from-present all) all)) "thread-action"))
      (if b (branch-view dispatch! e b (second chosen)) (plans-view dispatch! e (second real)))
      (el/div {:key "effect" :class "env-line env-effect"}
        (el/h4 {} (if b "What it changes" "Where the real timeline leads"))
        (when b
          (el/label {:class "env-view"} (el/span {} "Compared with")
            (el/element :select {:aria-label "Compared with" :on-change #(let [v (.. % -target -value)] (put! dispatch! (assoc e :against (some (fn [x] (when (= v (str (:id x))) (:id x))) (:branches (tl/graph world))))))}
              (into [(el/element :option {:key "real" :value "" :selected (nil? other)} "The real timeline")]
                    (map (fn [x] (el/element :option {:key (str (:id x)) :value (str (:id x)) :selected (= (:id x) (:id other))} (:name x))))
                    (remove #(= branch (:id %)) (:branches (tl/graph world))))))))
      (mapv (fn [{:keys [id] :as g}]
              (el/div {:key (str id) :class "env-row"}
                (el/span {:class "env-what"} (w/goal-name g))
                (chance (get-in now [:chance id]))
                (when tried (el/span {} "→"))
                (when tried (chance (get-in tried [:chance id])))))
            (filterv #((w/inside view) (:unit %)) (w/measured (:goals world))))
      (el/h4 {} "People and work")
      (bars-view view (or chosen real) (when b base))
      (el/h4 {} "Money")
      (chart now tried 5000)
      (el/p {:class "env-meta env-legend"}
        (el/span {:class "likely"} base-name)
        (when b (el/span {:class "tried"} (:name b)))
        (el/span {} (str "The shaded area holds 8 of 10 of " futures " simulated futures.")))
      (el/p {:class (if (> (:broke (or tried now)) 0.1) "env-bad" "env-meta")}
        (str "Money runs out within 90 days in " (percent (:broke now)) " of them" (when tried (str ", and in " (percent (:broke tried)) " with this branch")) ".")))))

(defn- model-view [dispatch! {:keys [world own] :as e}]
  (let [a (assumed e) effect (matters world a futures)
        rows (sort-by #(- (effect (:id %))) (vals a))
        shown #(/ (js/Math.round (* % 10)) 10)]
    (el/div {:key "model"}
      (el/p {:class "env-meta"} "What the futures are made of. The ones that matter most for your goals come first. Change a number to see its effect everywhere.")
      (el/div {:class "env-table"}
        (el/element :table {}
          (el/element :thead {} (el/element :tr {} (mapv #(el/element :th {:key %} %) ["" "Expected" "Varies by" "Known from" "If it turns out worse"])))
          (el/element :tbody {}
            (mapv (fn [{:keys [id label unit value spread from guess? own?]}]
                    (el/element :tr {:key (str id "-" value)}
                      (el/element :td {} label)
                      (el/element :td {} (el/input {:type "number" :step "any" :value (str (shown value)) :aria-label label
                                                    :on-change #(let [n (js/parseFloat (.. % -target -value))] (when-not (js/isNaN n) (put! dispatch! (assoc-in e [:own id] n))))})
                        (el/span {} (str " " unit)))
                      (el/element :td {} (if (pos? spread) (str "± " (shown spread)) ""))
                      (el/element :td {:class (when (or guess? own?) "env-warn")}
                        (cond own? (link "Your number. Undo" #(put! dispatch! (assoc e :own (dissoc own id)))) :else from))
                      (el/element :td {} (let [points (js/Math.round (* 100 (effect id)))] (if (pos? points) (str "−" points " points") "No difference")))))
                  rows))))
      (el/p {:class "env-meta"} "Points are the average chance over all goals."))))

(defn- record-view [dispatch! {:keys [method] :as e}]
  (let [grades (mapv (fn [m] (assoc (sim/grade (sim/track-record m)) :id m)) [:on-time :average :latest])
        used (some #(when (= method (:id %)) %) grades)
        best (apply min (map :error grades))
        days #(str (js/Math.round %))]
    (el/div {:key "record"}
      (el/p {} (str "How well would the model have done? Each past invoice was forecast using only the ones before it. "
                    (:inside used) " of " (:n used) " were paid within the expected range. It should be about 8 in 10."))
      (el/div {:class "env-table"}
        (el/element :table {}
          (el/element :thead {} (el/element :tr {} (mapv #(el/element :th {:key %} %) ["Way to forecast" "Off by" "Within the range" ""])))
          (el/element :tbody {}
            (mapv (fn [{:keys [id n inside error]}]
                    (el/element :tr {:key (str id)}
                      (el/element :td {} (sim/ways id))
                      (el/element :td {:class (when (= best error) "env-best")} (str (.toFixed error 1) " days"))
                      (el/element :td {} (str inside " of " n))
                      (el/element :td {} (if (= id method) "In use" (button "Use this" #(put! dispatch! (assoc e :method id)) "desk-action")))))
                  grades))))
      (el/h4 {} "Invoice by invoice")
      (el/div {:class "env-table"}
        (el/element :table {}
          (el/element :thead {} (el/element :tr {} (mapv #(el/element :th {:key %} %) ["Customer" "Expected days late" "Range" "Really" ""])))
          (el/element :tbody {}
            (mapv (fn [{:keys [i who actual expected low high inside?]}]
                    (el/element :tr {:key i}
                      (el/element :td {} (if (= who :older) "Past customer" (w/label who)))
                      (el/element :td {} (days expected)) (el/element :td {} (str (days low) " to " (days high)))
                      (el/element :td {} (str actual))
                      (el/element :td {} (el/span {:class (str "env-state " (if inside? "good" "bad"))} (if inside? "Within" "Missed")))))
                  (rseq (sim/track-record method)))))))))

(defn timelines [state dispatch! past]
  (let [{:keys [world timeline] :or {timeline :ahead} :as e} (env state)]
    (page state dispatch! "Timelines"
      (tabs timeline #(put! dispatch! (assoc e :timeline %)) timeline-tabs)
      (case timeline
        :ahead (ahead dispatch! e)
        :model (model-view dispatch! e)
        :record (record-view dispatch! e)
        :past (el/div {:key "past"}
                (when (seq (:log world)) (el/div {} (el/h4 {} "In the draft company") (mapv #(el/p {:key %} %) (:log world))))
                (el/div {:class "env-real-view"} (past state dispatch!)))))))
