(ns is.simm.desktop.review.history
  "Browse recorded evidence. Only explicit, authorized references connect sources."
  (:require [is.simm.desktop.ui.date-picker :as dates]
            [is.simm.desktop.ui.controls :refer [jump]]
            [is.simm.desktop.review.ancestry :as ancestry]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- choice [label value choices choose!]
  (el/element :select {:aria-label label :on-change #(choose! (.. % -target -value))}
    (mapv (fn [[id title]]
            (el/element :option {:key id :value id :selected (= id value)} title)) choices)))

(defn- line [key at body]
  (el/div {:key key :class "activity-line"}
    (el/element :time {:title (when at (.toLocaleString (js/Date. at)))}
      (if at (.toLocaleTimeString (js/Date. at) js/undefined #js {:hour "2-digit" :minute "2-digit"}) "—"))
    (el/div {} body)))

(defn- dated [rows render]
  (mapv (fn [group]
          (let [row (first group)]
            (el/section {:key (or (:id row) (:review row) (:revision row) (:run row))}
              (el/h3 {} (if-let [ms (or (:time row) (:started row))]
                          (.toLocaleDateString (js/Date. ms) js/undefined
                                               #js {:month "short" :day "numeric" :year "numeric"})
                          "Undated"))
              (mapv render group))))
        (partition-by #(some-> (or (:time %) (:started %)) js/Date. .toDateString) rows)))

(defn- short-id [id] (subs id 0 7))

(defn- changes [dispatch! desk rows]
  (mapv (fn [{:keys [review paths memory adopted-revision] :as row}]
          (let [mount (some #(when (= memory (:id %)) %) (:memories desk))]
            (el/div {:key review :class "activity-links"}
              (jump dispatch! (reviews/destination row) (str (reviews/status row) " · " (first paths)))
              (when (and adopted-revision mount)
                (jump dispatch! (layout/address (layout/attachment (:id desk) mount)
                                                {:revision adopted-revision})
                      (str "Published · " (short-id adopted-revision)))))))
        rows))

(defn- x [lane] (+ 10 (* 16 lane)))

(defn- rail [width {:keys [above edges at]} head?]
  (let [w (+ 4 (* 16 width))
        ;; Node centres use a fixed pixel offset. The SVG covers the rest
        ;; of a variable-height row, including expanded comparisons.
        path (apply str (for [[a b] edges]
                          (str "M" (x a) " 0 C" (x a) " 44 " (x b) " 56 " (x b) " 100 ")))]
    (el/div {:class "ancestry-rail" :aria-hidden "true" :style {:width (str w "px")}}
      (mapv #(el/span {:key % :class "ancestry-in" :style {:left (str (x %) "px")}}) (range above))
      (when (seq edges)
        (el/svg {:width w :height "100%" :viewBox (str "0 0 " w " 100") :preserveAspectRatio "none"}
          (el/element :path {:d path :stroke "currentColor" :fill "none"
                             :stroke-width "1.5" :vector-effect "non-scaling-stroke"})))
      (el/span {:class (str "ancestry-dot" (when head? " main")) :style {:left (str (x at) "px")}}))))

(defn- fork-row [dispatch! open-revision {:keys [review revision basis handle paths adopted-revision] :as fork}]
  (el/div {:key review :class "ancestry-fork" :data-review review}
    (el/span {} (reviews/status fork))
    (jump dispatch! (reviews/destination fork)
          (str handle " · " (first paths) (when (next paths) (str " +" (dec (count paths))))))
    (el/element :small {:title revision} (str "Proposed " (short-id revision)))
    (when (not= "empty" basis)
      (open-revision basis (str "Base " (short-id basis))))
    (when adopted-revision
      (open-revision adopted-revision (str "Published " (short-id adopted-revision))))))

(defn- paging [{:keys [mount trail result]} select!]
  (let [{:keys [revision latest page older-commits older-proposals]} result
        navigate! #(select! {:memory [(:id mount) (:generation mount)] :cursor (when %1 {:page %1}) :trail %2})
        older! #(navigate! % (conj (vec (take-last 30 trail)) page))]
    (el/div {:class "activity-links"}
        (when (seq trail)
          (el/button {:class "desk-action" :on-click #(navigate! (peek trail) (pop trail))} "Back"))
        (when (or (seq trail) (not= revision latest))
          (el/button {:class "desk-action" :on-click #(navigate! nil nil)}
            (if (= revision latest) "Latest" "Show new commits")))
        (when older-commits
          (el/button {:class "desk-action" :on-click #(older! older-commits)} "Older commits"))
        (when older-proposals
          (el/button {:class "desk-action" :on-click #(older! older-proposals)} "Older proposals")))))

(defn- timeline-view [{:keys [desk mount result point cursor trail] :as state} dispatch! select!]
  (let [{:keys [items position selected pending rejected adopted]} (ancestry/timeline result point)
        tab (layout/attachment (:id desk) mount)
        visit #(jump dispatch! (layout/address tab {:revision %1}) %2)
        choose! #(select! {:memory [(:id mount) (:generation mount)] :cursor cursor :trail trail :point %})
        stamp #(if-let [at (:time %)] (.toLocaleString (js/Date. at)) "Undated")
        branch #(fork-row dispatch! visit %)
        latest (:latest result)
        live? (= latest (:revision selected))
        linked (filterv #(= (:revision selected) (:adopted-revision %)) adopted)
        bases (set (map :basis pending))]
    (el/div {:class "memory-timeline"}
      (el/div {:class "timeline-now"}
        (el/strong {} "Published revisions")
        (jump dispatch! tab "Open live Memory"))
      (when (> (count items) 1)
        (el/div {:class "timeline-scale"}
          (el/div {:class "time-ticks" :aria-hidden "true"}
            (mapv (fn [{:keys [revision]}]
                    (el/span {:key revision :class (when (bases revision) "branch-tick")}))
                  items))
          (el/input {:type "range" :min 0 :max (dec (count items)) :step 1
                     :aria-label "Published revision" :value (or position 0)
                     :aria-valuetext (when selected (stamp selected))
                     :on-input #(choose! (:revision (items (js/parseInt (.. % -target -value) 10))))})
          (el/div {} (el/span {} (stamp (first items))) (el/span {} (stamp (peek items))))))
      (cond
        selected
        (el/div {:class "timeline-cut" :data-revision (:revision selected)}
          (el/div {:class "ancestry-meta"}
            (el/strong {} (if live? "Current main" "Past revision"))
            (el/span {} (stamp selected))
            (el/span {} (or (:author-name selected) (:author selected))))
          (el/div {:title (:message selected)}
            (if-let [paths (some-> selected :changes first :paths)]
              (str "Adopt " (first paths) (when (next paths) (str " +" (dec (count paths)))))
              (if (and (seq linked) (re-matches #"Adopt Memory revision [0-9a-f-]+" (or (:message selected) "")))
                "Memory adoption"
                (or (not-empty (:message selected)) "Saved revision"))))
          (el/div {:class "activity-links"}
            (visit (:revision selected) (str "Open revision " (short-id (:revision selected))))
            (when point (el/button {:class "desk-action" :on-click #(choose! nil)} "Reset selection")))
          (if (seq (:changes selected))
            (changes dispatch! desk (:changes selected))
            (mapv (fn [row]
                    (el/div {:key (:review row)}
                      (jump dispatch! (reviews/destination row)
                            (str "Recorded outcome · " (first (:paths row))))))
                  linked)))
        point (el/button {:class "desk-action" :on-click #(choose! nil)} "Revision outside page · reset selection")
        :else (el/p {} "No published revisions yet."))
      (paging state select!)
      (when (seq pending)
        (el/section {:class "timeline-options"}
          (el/h3 {} "Open alternatives")
          (el/p {:class "team-note"} "Proposed changes branch from a recorded revision. They are awaiting a decision.")
          (when (some #(bases (:revision %)) items)
            (el/p {:class "team-note"} "Raised marks show where open proposals started."))
          (mapv branch (take 4 pending))
          (when (> (count pending) 4)
            (el/details {}
              (el/summary {} (str (- (count pending) 4) " more alternatives"))
              (mapv branch (drop 4 pending))))))
      (mapv (fn [[label rows]]
              (when (seq rows)
                (el/details {:class "timeline-decisions" :key label}
                  (el/summary {} (str label " · " (count rows)))
                  (mapv branch rows))))
            [["Adopted proposals" adopted] ["Rejected alternatives" rejected]]))))

(defn- ancestry-view [{:keys [desk mount result] :as state} dispatch! select!]
  (let [{:keys [revision latest history forks]} result
        {:keys [rows width] :as graph} (ancestry/graph history)
        ids (set (map :revision history))
        by-base (group-by :basis forks)
        other (remove #(ids (:basis %)) forks)
        tab (layout/attachment (:id desk) mount)
        open-revision #(jump dispatch! (layout/address tab {:revision %1}) %2)
        render-fork #(fork-row dispatch! open-revision %)
        render-forks (fn [xs]
                       (if (> (count xs) 3)
                         (el/details {:class "ancestry-fold"}
                           (el/summary {} (str (count xs) " proposals"))
                           (mapv render-fork xs))
                         (mapv render-fork xs)))]
    (el/div {:class "ancestry"}
      (paging state select!)
      (when (> width 6)
        (el/label {:class "ancestry-expand"}
          (el/input {:type "checkbox"}) (str "Show all " width " lanes")))
      (cond
        (nil? rows) (el/p {:role "alert"} "Commit ancestry unavailable.")
        (empty? rows) (el/p {} "No revisions yet.")
        :else
        (el/div {:class "ancestry-rows"}
          (let [render-row
                (fn [{{id :revision :keys [message time author author-name parents changes]} :commit
                      :keys [outside] :as row}]
                  (let [head? (= id revision)]
                    (el/div {:key id :class "ancestry-row" :data-revision id}
                      (rail width row head?)
                      (el/div {:class "ancestry-body"}
                        (el/div {:class "ancestry-title"}
                          (when head? (el/strong {} (if (= revision latest) "main" "Snapshot")))
                          (open-revision id
                            (if-let [{:keys [paths]} (first changes)]
                              (str "Adopt " (first paths) (when (next paths) (str " +" (dec (count paths)))))
                              (or (not-empty message) (short-id id)))))
                        (el/div {:class "ancestry-meta"}
                          (el/code {:title id} (short-id id))
                          (el/span {:title author}
                            (or author-name
                                (when (and author (re-matches #"[a-f0-9-]{36}" author))
                                  (str "Author " (short-id author)))
                                (not-empty author) "Unknown author"))
                          (when time (el/element :time {} (.toLocaleString (js/Date. time))))
                          (when (empty? parents) (el/span {} "Root"))
                          (when (> (count parents) 1) (el/span {} "Merge"))
                          (mapv (fn [parent]
                                  (el/span {:key parent}
                                    (open-revision parent
                                      (str (if (some #{parent} outside) "Earlier parent " "Parent ")
                                           (short-id parent))))) parents))
                        (mapv (fn [change]
                                (el/div {:key (:review change) :class "activity-links"}
                                  (jump dispatch! (reviews/destination change)
                                        (str "Proposal by " (:handle change)))))
                              changes)
                        (render-forks (by-base id))))))]
            (mapv (fn [[row & more :as group]]
                    (if more
                      (el/details {:class "ancestry-fold" :key (get-in row [:commit :revision])}
                        (el/summary {} (str (count group) " consecutive commits"))
                        (mapv render-row group))
                      (render-row row)))
                  (ancestry/groups graph by-base)))))
      (when (seq other)
        (el/div {}
          (el/h3 {} "Proposals based outside this page")
          (render-forks other)))
      (when (seq rows)
        (el/p {:class "team-note"}
          "Solid lines connect commits. Dashed branches are proposals. Parent links open saved files.")))))

(defn- calendar [{:keys [desk mount result trail cursor picker]} dispatch! select!]
  (let [{:keys [date level previous next journal rows after]} result
        room (:id desk)
        move (fn [d l] (select! {:cursor {:date d :level l}}))
        page (:page journal)
        open (fn [{:keys [path]} label]
               (jump dispatch! (layout/address (layout/attachment room mount)
                                               {:path path :revision (:revision journal)}) label))]
    (el/div {:class "room-calendar"}
      (el/div {:class "activity-links"}
        (el/button {:class "thread-action" :disabled (nil? previous)
                    :aria-label "Previous period" :on-click #(move previous level)} "‹")
        (dates/field "Calendar date (UTC)" date picker
                     #(select! {:cursor cursor :trail trail :picker %})
                     #(if % (move % "day") (select! {})))
        (el/button {:class "thread-action" :disabled (nil? next)
                    :aria-label "Next period" :on-click #(move next level)} "›")
        (el/button {:class "thread-action" :on-click #(select! {})} "Today")
        (el/span {} "UTC")
        (choice "Period" level [["day" "Day"] ["month" "Month"] ["year" "Year"]] #(move date %)))
      (when page
        (el/div {:class "briefing-row"}
          (open page "Open published journal")
          (el/p {} (:excerpt page))))
      (when (seq (:children journal))
        (el/div {}
          (el/h3 {} "Published summaries")
          (mapv (fn [{child :date :as item}]
                  (el/div {:key child :class "briefing-row"}
                    (el/button {:class "thread-action"
                                :on-click #(move child (if (= level "year") "month" "day"))}
                      (subs child 0 (if (= level "year") 7 10)))
                    (open item (or (not-empty (:excerpt item)) "Open journal"))))
                (:children journal))))
      (when (seq (:planned result))
        (el/div {}
          (el/h3 {} "Scheduled checks")
          (mapv (fn [{:keys [id time label]}]
                  (el/div {:class "briefing-row" :key id}
                    (el/element :small {} (str (subs (.toISOString (js/Date. time)) 0 16) " UTC"))
                    (el/span {} label))) (:planned result))))
      (el/h3 {} "Recorded messages")
      (when (seq trail)
        (el/button {:class "thread-action"
                    :on-click #(select! {:cursor (peek trail) :trail (pop trail)})} "Earlier in period"))
      (if (seq rows)
        (mapv (fn [{:keys [id author time summary]}]
                (let [stamp (.toISOString (js/Date. time))]
                  (el/div {:key id :class "briefing-row"}
                    (el/element :small {} (str (subs stamp 0 10) " · " (subs stamp 11 16) " · " author))
                    (jump dispatch! (layout/address (layout/pane :room room) {:anchor id})
                          (or (not-empty summary) "Open message"))))) rows)
        (el/p {:class "team-note"} "No messages in this period."))
      (when after
        (el/button {:class "thread-action"
                    :on-click #(select! {:cursor {:date date :level level :after after}
                                         :trail (conj (vec trail) (or cursor {:date date :level level}))})}
          "Later in period")))))

(defn- records [{:keys [desk source mount result workspace-reviews cursor trail] :as state} dispatch! select!]
  (let [room (:id desk)
        message #(layout/address (layout/pane :room room) {:anchor %})
        {:keys [rows older newer]} result
        reviews (filterv #(= room (:room %)) workspace-reviews)]
    (cond
      (= source :changes)
      (el/div {}
        (el/p {:class "team-note"} "Open proposals and recent decisions you can review, grouped by submission date.")
        (if (seq reviews)
          (dated (sort-by :started > reviews)
                 #(line (:review %) (:started %) (el/div {} (:handle %) (changes dispatch! desk [%]))))
          (el/p {} "No visible proposals in this room.")))

      (or (:error result) (and (#{:timeline :revisions} source) (nil? mount)))
      (el/div {} "This reference is unavailable. "
        (when (and (#{:timeline :revisions} source) mount cursor)
          (el/button {:class "desk-action"
                      :on-click #(select! {:memory [(:id mount) (:generation mount)]})}
            "Return to latest")))
      (nil? result) (el/p {} "Loading…")
      (and (= source :runs) (:wiki? cursor))
      (el/div {}
        (el/div {:class "activity-links"}
          (el/button {:class "thread-action" :on-click #(select! {})} "All runs")
          (when (seq trail)
            (el/button {:class "thread-action"
                        :on-click #(select! {:cursor (peek trail) :trail (pop trail)})} "Parent group")))
        (el/p {:class "team-note"} "Automatic wiki checks grouped by batch. A completed check can leave the wiki unchanged.")
        (if (seq rows)
          (mapv (fn [{:keys [node batches first-time last-time id author time status posts summary] :as row}]
                  (if id
                    (line id time (jump dispatch! (message id) (str "Open message · " author)))
                    (line node last-time
                          (el/div {}
                            (el/button {:class "thread-action"
                                        :on-click #(select! {:cursor {:wiki? true :node node}
                                                             :trail (conj (vec trail) cursor)})}
                              (str (if (= 1 batches) "Sources" (str batches " batches"))
                                   " · " posts (if (= 1 posts) " post" " posts")
                                   (when status (str " · " (name status)))))
                            (when summary (el/p {} summary))
                            (when (not= first-time last-time)
                              (el/span {:class "team-note"} (str " " (.toLocaleDateString (js/Date. first-time)) " – " (.toLocaleDateString (js/Date. last-time)))))
                            (changes dispatch! desk (:changes row)))))) rows)
          (el/p {} "No automatic wiki checks with messages yet.")))

      (= source :calendar) (calendar state dispatch! select!)
      (= source :timeline) (timeline-view state dispatch! select!)
      (= source :revisions) (ancestry-view state dispatch! select!)

      :else
      (el/div {}
        (when (= source :runs)
          (el/button {:class "thread-action" :on-click #(select! {:cursor {:wiki? true}})} "Wiki batches"))
        (when (or newer (seq trail) cursor)
          (el/div {:class "activity-links"}
            (when (or newer (seq trail))
              (el/button {:class "desk-action"
                          :on-click #(select! (if newer {:cursor {:anchor newer}}
                                                  {:cursor (peek trail) :trail (pop trail)}))}
                "Newer"))
            (el/button {:class "desk-action" :on-click #(select! {})} "Latest")))
        (if (seq rows)
          (dated rows
            (fn [{:keys [id author summary time model-run reply run handle status started trigger response] :as row}]
              (if id
                (line id time
                      (el/div {}
                        (el/strong {} author)
                        (el/div {} (jump dispatch! (message id) (or summary "Open message")))
                        (when reply (jump dispatch! (message reply) "In reply to"))
                        (when-let [r (:run model-run)]
                          (el/div {} (el/span {:class "team-note"} (str "Run " (short-id r) " · " (name (:status model-run))))
                            (changes dispatch! desk (:changes row))))))
                (line run started
                      (el/div {}
                        (el/strong {} (str handle " · " (name status)))
                        (el/code {:title run} (str "  " (short-id run)))
                        (el/div {:class "activity-links"}
                          (when trigger (jump dispatch! (message trigger) "Request"))
                          (when response (jump dispatch! (message response) "Reply")))
                        (changes dispatch! desk (:changes row)))))))
          (el/p {} (if (= source :runs) "No model Runs yet." "No messages yet.")))
        (when older
          (el/button {:class "desk-action"
                      :on-click #(select! {:cursor {:before older} :trail (when (= source :runs) (conj (vec trail) cursor))})}
            "Older"))))))

(defn view [{:keys [desk directory source mount] :as state} dispatch! enquiries]
  (let [select! #(dispatch! [:editor :history (merge {:room (:id desk) :source source} %)])
        choices (cond-> [[:calendar "Calendar"] [:messages "Messages"]]
                  (seq (:memories desk)) (conj [:timeline "Memory revisions"])
                  (:run-history? desk) (conj [:runs "Runs"] [:changes "Changes"])
                  (and layout/examples? (= "team" (:id desk))) (conj [:intake "Intake"]))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view"}
        (el/div {:class "settings-heading"}
          (el/h2 {} "Timelines")
          (choice "History room" (:id desk) (map (juxt :id :title) directory)
                  #(select! {:room % :source :calendar})))
        (el/div {:class "activity-tabs"}
          (let [graph? (= :revisions source)]
            (el/div {:class "activity-links"}
              (el/button {:aria-pressed (not graph?) :class (when-not graph? "selected")
                          :on-click #(select! {:source :calendar})} "Timeline")
              (when (seq (:memories desk))
                (el/button {:aria-pressed graph? :class (when graph? "selected")
                            :on-click #(select! {:source :revisions :memory (when mount [(:id mount) (:generation mount)])})} "Graph"))
              (when-not graph?
                (choice "Timeline source" (name source) (map (fn [[k label]] [(name k) label]) choices)
                        #(select! {:source (keyword %)}))))))
        (when (#{:timeline :revisions} source)
          (choice "History Memory" (:id mount) (map (juxt :id :title) (:memories desk))
                  (fn [id]
                    (let [m (some #(when (= id (:id %)) %) (:memories desk))]
                      (select! {:memory [id (:generation m)]})))))
        (cond
          (or (nil? desk) (not (or (= :revisions source) (some #(= source (first %)) choices))))
          (el/p {} "Choose an available room or source.")
          (= :intake source) (enquiries state dispatch!)
          :else (records state dispatch! select!))))))
