(ns is.simm.desktop.review.reviews
  "One destination for an authorized workspace cut, wherever it appears."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.office :as office]
            [is.simm.desktop.review.comparison :as comparison]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.workspace.preview :as preview]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn ancestry-link [dispatch! {:keys [room memory generation]}]
  (when (and room memory generation)
    (el/button {:on-click (fn [_]
                             (dispatch! [:editor :history {:room room :source :revisions
                                                           :memory [memory generation]}])
                             (dispatch! [:layout :open :history]))}
      "View ancestry")))

(defn status [{:keys [decision stale? superseded? parent-state]}]
  (case (some-> decision name)
    "approved" "Adopted"
    "rejected" "Rejected"
    (cond superseded? "Superseded"
          (= parent-state :pending) "Waiting for parent"
          (#{:rejected :superseded} parent-state) "Parent unavailable"
          stale? "Base changed"
          :else "Needs review")))

(defn destination [{:keys [room run review]}]
  (layout/address (layout/pane :room room) {:review (or review run)}))

(defn open-thread! [dispatch! pane thread]
  (let [tab (layout/address pane {:thread thread})]
    (dispatch! (if (.-matches (js/matchMedia "(max-width: 850px)"))
                 [:layout :open tab]
                 [:layout :discuss tab pane]))))

(defn card [dispatch! names {:keys [room run paths handle decision] :as row}]
  (let [tab (destination row)
        title (get names (layout/pane :room room))]
    (el/a {:key (or (:review row) run) :class (str "proposal-link" (when-not decision " pending-review"))
           :href (layout/link tab)
           :on-click (fn [e]
                       (when-not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e))
                         (.preventDefault e)
                         (some-> (.-currentTarget e) (.closest "details.proposal-menu") (aset "open" false))
                         (dispatch! [:layout (if (.-shiftKey e) :alongside :open) tab])))}
      (el/span {}
        (el/strong {} (first paths))
        (when (next paths) (el/span {} (str " +" (dec (count paths)) " more")))
        (el/element :small {} (str (when title (str title " · ")) handle
                                  (when (:previous row) " · Revision")
                                  (when (:parent-review row) " · Dependent")
                                  " · " (subs run 0 7))))
      (el/span {:class (str "proposal-status" (when (= "Needs review" (status row)) " awaiting"))}
        (status row)))))

(defn listing [rows names dispatch! expanded?]
  (let [pending (remove :decision rows)
        closed (filter :decision rows)]
    (el/div {:class "proposal-list"}
      (if (seq pending)
        (mapv #(card dispatch! names %) pending)
        (el/span {:class "team-note"} "No pending workspace proposals"))
      (when (seq closed)
        (el/details {:open expanded?}
          (el/summary {} (str "Recent decisions · " (count closed)))
          (mapv #(card dispatch! names %) closed))))))

(defn perspective [{:keys [workspace-reviews names]} dispatch!]
  (el/div {:class "team-view tasks-view"}
    (el/div {:class "team-stack review-queue"}
      (el/h2 {} "Proposals")
      (el/h3 {} "Pending review")
      (listing workspace-reviews names dispatch! true))))

(defn references [by-run text dispatch!]
  ;; A message can name a change, never authorize access to its contents.
  (when (and (seq by-run) (string? text))
    (into []
          (keep (fn [[token run index]]
                  (when-let [row (get by-run run)]
                    (when-let [path (get (:paths row) (js/Number index))]
                      (el/button {:key token :class "thread-action"
                                  :on-click #(dispatch! [:layout :open (destination row)])}
                        (str "Review · " path))))))
          (distinct (re-seq #"simmis:proposal/([a-f0-9-]{36})/([0-7])\b" text)))))

(defn menu [rows dispatch!]
  (let [n (count (remove :decision rows))]
    (preview/control :proposals "Room proposals"
                     (case n
                       0 "No changes awaiting review. Browse recent decisions."
                       1 "One change awaiting review. Open it to compare revisions."
                       (str n " changes awaiting review. Select one to inspect the diff."))
                     nil (when (pos? n) n) (listing rows nil dispatch! false))))

(defn short-id [s] (if (= "empty" s) "empty" (subs s 0 7)))

(defn conversation-links [pane dispatch! trigger response]
  (el/div {:class "file-toolbar"}
    (mapv (fn [[label target]]
            (when target
              (let [tab (layout/address pane {:anchor target})]
                (el/button {:key label :on-click #(dispatch! [:layout :open tab])} label))))
          [["Show request" trigger] ["Show reply" response]])))

(defn- wiki-impact [pages pane dispatch!]
  (when (seq pages)
    (el/details {:class "review-source"}
      (el/summary {} (str "Wiki links and evidence · " (count (distinct (mapcat :sources pages))) " sources"))
      (mapv
       (fn [{:keys [path sources links related more-links? more-related?]}]
         (el/div {:key path :class "schedule-result"}
           (el/strong {} path)
           (el/div {:class "file-toolbar"}
             (mapv (fn [id]
                     (el/button {:class "thread-action" :key id :title id
                                 :on-click #(dispatch! [:layout :open (layout/address pane {:anchor id})])}
                       (str "Source " (short-id id)))) sources))
           (mapv (fn [{:keys [link status from to]}]
                   (el/div {:key link}
                     (str (case status :removed "Removed" :unresolved "Unresolved" :redirected "Redirected" "Linked")
                          " · " link (when from (str " · " (:path from))) (when to (str " → " (:path to))))))
                 links)
           (when more-links? (el/p {} "First 32 link changes shown. Inspect the full diff below."))
           (when (seq related)
             (el/p {} (str "Also referenced by " (str/join ", " related)
                           (when more-related? " and others")))))) pages))))

(defn- discussion [{:keys [workspace pane waiting editor]} row dispatch!]
  (let [{:keys [id thread discussion previous latest superseded? decision parent-review parent-state]} row
        visit #(dispatch! [:layout :open (layout/address pane %)])
        base {:room (layout/room pane) :review id}
        routes (set (remove #{"rehearsal"} (get-in workspace [:models :routes])))
        agents (sort-by #(not= (:agent row) (:id %))
                        (for [{:keys [active id route] :as a} (:agents workspace)
                              :when (and active id)
                              model (if (routes route) [route] (sort routes))]
                          (assoc a :choice (str id "/" model) :model model)))
        open? (not (or decision superseded?))
        funded? (pos? (get-in workspace [:models :microdollars] 0))
        can-run? (and open? (seq agents) funded? (not (#{:rejected :superseded} parent-state)))]
    (el/div {:class "proposal-discussion"}
      (el/div {:class "file-toolbar"}
        (when previous (el/button {:on-click #(visit {:review previous})} "Previous revision"))
        (when superseded? (el/button {:on-click #(visit {:review latest})} "Latest revision"))
        (when parent-review
          (el/button {:on-click #(visit {:review parent-review})}
            (str "Parent proposal · " (name parent-state))))
        (when thread (el/button {:on-click #(open-thread! dispatch! pane thread)} "Open room thread")))
      (when (seq discussion)
        (el/div {:class "review-comments"}
          (mapv (fn [{:keys [id author text]}]
                  (el/p {:key id} (el/strong {} author) " " text)) discussion)))
      (when open?
        (el/form {:class "review-feedback" :key (str id (:feedback-sent editor))
                  :on-submit
                  (fn [e]
                    (.preventDefault e)
                    (let [data (js/FormData. (.-currentTarget e))
                          text (.get data "feedback")
                          agent (some #(when (= (:choice %) (.get data "assignment")) %) agents)
                          action (some-> e .-submitter .-value)]
                      (when (and (not waiting) (not (str/blank? text)))
                        (if (= action "comment")
                          (dispatch! [:act (assoc base :op :post :text text) pane])
                          (when (and can-run? agent (#{"revise" "stack"} action))
                            (dispatch! [:act (assoc base :op :ask-model :agent (:id agent)
                                                   :route (:model agent) :text text :stack (= action "stack")) pane]))))))}
          (el/element :textarea {:name "feedback" :rows 2 :required true :maxLength 4000
                                 :disabled (boolean waiting) :aria-label "Proposal feedback"
                                 :placeholder "Feedback visible in the room thread…"})
          (el/div {:class "file-toolbar"}
            (el/button {:type "submit" :value "comment" :disabled (boolean waiting)} "Comment")
            (when can-run?
              (el/element :select {:name "assignment" :aria-label "Revision agent"}
                (mapv (fn [{:keys [choice handle model route]}]
                        (el/element :option {:key choice :value choice}
                          (str handle " · " model (when (not= model route) " (once)")))) agents)))
            (when can-run?
              (el/button {:type "submit" :value "revise" :disabled (boolean waiting)
                          :title "Use the room budget to revise this proposal"} "Request changes"))
            (when can-run?
              (el/button {:type "submit" :value "stack" :disabled (boolean waiting)
                          :title "Use the room budget for a separate change based on this revision"} "Build on this"))
            (when-not can-run?
              (el/span {:class "team-note"}
                (cond (#{:rejected :superseded} parent-state) "Parent revision unavailable"
                      (not funded?) "Agent revisions need a funded room"
                      :else "Enable an agent model in room settings to request changes")))))))))

(defn workspace-review [{:keys [workspace pane waiting editor] :as state} info dispatch!]
  (el/div {:class "workspace-comparison"}
    (el/div {:class "review-location"}
      (icons/tool :back "Back to proposals" #(dispatch! [:layout :open :proposals]))
      (el/strong {} "Proposals")
      (when info
        (el/span {} " / "))
      (when info
        (el/button {:title "Open conversation"
                    :on-click #(dispatch! [:layout :open (layout/base pane)])}
          (:title info))))
    (if-let [{:keys [memory id run notes comparisons decision stale? basis revision adopted-revision main live] :as row}
             (:selected-review workspace)]
      (let [rebase? (and stale? (every? #(not (comparison/touched? % (get-in main [:files (:path %)]))) notes))
            attachment (some #(when (= memory (:id %)) %) (:memories info))
            open! (fn [path rev]
                    (dispatch! [:follow (layout/attachment (:id info) attachment)
                                {:path path :revision rev}]))]
        (el/div {:class "review-content"}
          (el/div {:class "review-meta"}
            (el/strong {} (status row))
            (when (and attachment (not= (:title info) (:title attachment)))
              (el/span {} (:title attachment)))
            (when attachment
              (ancestry-link dispatch! {:room (:id info) :memory memory
                                        :generation (:generation attachment)})))
          (when-let [reports (seq (:evaluations row))]
            (el/button {:class "thread-action"
                        :on-click #(do (dispatch! [:editor :simulations
                                                   {:room (layout/room pane) :section :evaluations
                                                    :report (:report (first reports))}])
                                       (dispatch! [:layout :open :simulations]))}
              (str "Evaluation · " (reduce + (map :passed reports)) " of "
                   (reduce + (map :total reports)) " passed")))
          (el/details {:class "review-source"}
            (el/summary {} "Source and revisions")
            (when (:trigger row)
              (conversation-links pane dispatch! (:trigger row) (:response row)))
            (el/div {:class "review-ancestry"}
              (when (:trigger row) (el/span {:title run} (str "Run " (short-id run))))
              (el/span {:title basis} (str "Base " (short-id basis)))
              (el/span {:title revision} (str "→ Submitted " (short-id revision)))
              (when adopted-revision
                (el/span {:title adopted-revision} (str "→ Adopted " (short-id adopted-revision))))))
          (wiki-impact (:wiki-impact row) pane dispatch!)
          (when (next notes)
            (el/details {:class "review-index"}
              (el/summary {} (str (count notes) " changed files"))
              (mapv (fn [i {:keys [path]}]
                      (el/button {:key path
                                  :on-click (fn [e]
                                              (let [root (.closest (.-currentTarget e) ".review-content")
                                                    file (aget (.querySelectorAll root ".review-file") i)]
                                                (.focus file)
                                                (.scrollIntoView file #js {:block "start"})))}
                        path))
                    (range) notes)))
          (mapv (fn [i {:keys [path before after] :as note}]
                  (el/div {:key path :class "review-file" :tabindex -1}
                    (el/div {:class "file-toolbar"}
                      (el/h2 {} path)
                      (when (and attachment before (not (:parent-review row)))
                        (icons/tool :history "Open base" #(open! path basis)))
                      (when (and attachment after adopted-revision)
                        (icons/tool :memory "Open adopted revision" #(open! path adopted-revision)))
                      (icons/tool :thread "Discuss file"
                        #(dispatch! [:cite (layout/base pane) (str "simmis:proposal/" id "/" i)])))
                    (if-let [report (:office (get comparisons i))]
                      (el/div {}
                        (office/review-layout (layout/room pane) id note (get-in editor [:pages path])
                          #(dispatch! [:editor pane (update-in editor [:pages path] not)]) dispatch!)
                        (office/review report (get-in main [:files path])))
                      (comparison/view note (get comparisons i) (get-in main [:files path]) live stale?
                                       (get-in editor [:modes path])
                                       #(dispatch! [:editor pane (assoc-in editor [:modes path] %)])))))
                (range) notes)
          (discussion state row dispatch!)
          (when-not (or decision (:superseded? row))
            (el/div {:class "file-toolbar"}
              (when stale? (el/span {} "Memory has changed since this proposal."))
              (mapv (fn [[choice label]]
                      (el/button {:key choice :class "desk-action" :disabled (boolean (or waiting (and (= :approved choice) (or (and stale? (not rebase?)) (and (:parent-review row) (not= :approved (:parent-state row)))))))
                                  :on-click #(dispatch! [:act (cond-> {:op :decide-workspace :room (layout/room pane)
                                                                       :run run :review id :command id :decision choice}
                                                              (and rebase? (= choice :approved))
                                                              (assoc :onto (:revision main))) pane])}
                        label))
                    [[:approved (if rebase? "Rebase and adopt" "Adopt changes")] [:rejected "Reject"]])))))
      (if workspace (el/p {:role "alert"} "Review unavailable.") (el/p {} "Loading proposal…")))))
