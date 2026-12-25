(ns is.simm.desktop.review.pushed
  "Proposals that people pushed as branches with Git."
  (:require [clojure.string :as str]
            [is.simm.desktop.review.comparison :as comparison]
            [is.simm.desktop.ui.command-status :as command-status]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn open! [dispatch! {:keys [memory id]}]
  (dispatch! [:editor :proposals {:memory memory :proposal id}])
  (dispatch! [:layout :open :proposals]))

(defn- status [{:keys [status decide?]}]
  (case status
    :accepted "Accepted" :rejected "Rejected" :withdrawn "Withdrawn"
    (if decide? "Needs review" "Open")))

(defn- time-text [ms] (.toLocaleString (js/Date. ms)))

(defn card [dispatch! {:keys [id title branch memory-title author-name version] :as row}]
  (let [open? (= :open (:status row))]
    (el/button {:key id :type "button" :class (str "proposal-link" (when open? " pending-review"))
                :on-click (fn [e]
                            (some-> (.-currentTarget e) (.closest "details.proposal-menu") (aset "open" false))
                            (open! dispatch! row))}
      (el/span {}
        (el/strong {} title)
        (el/element :small {} (str/join " · " (remove nil? [memory-title author-name branch (when (< 1 version) (str "Version " version))]))))
      (el/span {:class (str "proposal-status" (when (and open? (:decide? row)) " awaiting"))} (status row)))))

(defn awaiting
  "Those that this person can decide now."
  [rows]
  (filter #(and (= :open (:status %)) (:decide? %)) rows))

(defn listing [rows dispatch! expanded?]
  (let [{open true decided false} (group-by #(= :open (:status %)) rows)]
    (el/div {:class "proposal-list"}
      (mapv #(card dispatch! %) open)
      (when (seq decided)
        (el/details {:open expanded?}
          (el/summary {} (str "Decided branches · " (count decided)))
          (mapv #(card dispatch! %) decided))))))

(defn- merge-state [{:keys [state explanation]}]
  (when state
    (el/p {:class (when-not (= :ready state) "patch-warning") :role "status"}
      (case state
        :ready "This merges cleanly into the Memory as it is now."
        :merged "The Memory already has these commits."
        explanation))))

(defn- file-view [{:keys [editor files]} {:keys [path change size] :as note} dispatch!]
  (let [note (or (get files path) note)
        text? (contains? note :before)
        requested? (contains? files path)]
    (el/div {:key path :class "review-file" :tabindex -1}
      (el/h2 {} path)
      (cond
        text? (comparison/view note (:comparison note) nil nil false (get-in editor [:modes path])
                               #(dispatch! [:editor :proposals (assoc-in editor [:modes path] %)]))
        (= :loading (get files path)) (el/p {} "Loading comparison…")
        requested? (el/p {} (str (case change :added "Added" :removed "Deleted" "Modified") " · No text to compare" (when size (str " · " size " bytes")) "."))
        :else (el/button {:class "thread-action" :on-click #(dispatch! [:proposal-file path])} "Show changes")))))

(defn- commits [{:keys [commits commit-count]}]
  (el/details {:class "review-source"}
    (el/summary {} (str commit-count (if (= 1 commit-count) " commit" " commits")))
    (mapv (fn [{:keys [oid title author-name time]}]
            (el/div {:key oid :class "schedule-result"}
              (el/element :code {:title oid} (subs oid 0 7))
              (el/span {} (str " " title " "))
              (el/element :small {} (str author-name " · " (time-text time)))))
          commits)
    (when (< (count commits) commit-count)
      (el/p {} (str "The last " (count commits) " are shown.")))))

(defn- versions [{:keys [versions shown]} editor dispatch!]
  (when (next versions)
    (el/div {:class "patch-controls"}
      (mapv (fn [{:keys [number by-name at oid]}]
              (el/button {:key (str number) :type "button" :aria-pressed (str (= number (:number shown)))
                          :title (str by-name " · " (time-text at) " · " (subs oid 0 7))
                          :on-click #(dispatch! [:editor :proposals (-> (select-keys editor [:memory :proposal])
                                                                         (cond-> (not= number (:number (peek versions)))
                                                                           (assoc :version number)))])}
                (str "Version " number)))
            versions))))

(defn- decisions [{:keys [memory id tip merge decide? mine? shown] :as proposal} waiting dispatch!]
  (when (= :open (:status proposal))
    (let [latest? (= tip (:oid shown))
          button (fn [label decision enabled? warning]
                   (el/button {:key decision :class "desk-action" :disabled (boolean (or waiting (not enabled?)))
                               :on-click #(when (or (nil? warning) (js/confirm warning))
                                            (dispatch! [:act {:op :decide-proposal :memory memory :proposal id
                                                              :tip tip :decision decision} :proposals]))}
                     label))]
      (el/div {:class "file-toolbar"}
        (when-not latest? (el/span {} "This is an earlier version. Open the last one to decide."))
        (when decide? (button "Accept" "accepted" (and latest? (= :ready (:state merge))) nil))
        (when decide? (button "Reject" "rejected" latest? nil))
        (when mine? (button "Withdraw" "withdrawn" latest? "Withdraw this proposal?\n\nThe branch stays. Pushing it again opens a new proposal."))
        (when-not (or decide? mine?)
          (el/span {:class "team-note"} "People who can change this Memory decide."))))))

(defn page [{:keys [editor proposal files waiting] :as state} dispatch!]
  (el/div {:class "team-view tasks-view"}
    (el/div {:class "workspace-comparison review-queue"}
      (el/div {:class "review-location"}
        (icons/tool :back "Back to proposals" #(dispatch! [:editor :proposals nil]))
        (el/strong {} "Proposals"))
      (command-status/view state dispatch!)
      (cond
        (nil? proposal) (el/p {} "Loading proposal…")
        (:error proposal) (el/p {:role "alert"} (if (#{:denied :missing} (:error proposal))
                                                  "This proposal does not exist, or you cannot read its Memory."
                                                  "The proposal could not be loaded. Reload the page to try again."))
        :else
        (let [{:keys [title text branch author-name opened changes room thread decided decided-name] :as p} (:proposal proposal)]
          (el/div {:class "review-content" :key (:id p)}
            (el/h2 {} title)
            (el/div {:class "review-meta"}
              (el/strong {} (status p))
              (el/span {} (str (or author-name "Someone") " · " (time-text opened)))
              (el/element :code {} branch)
              (when decided (el/span {} (str (status p) " by " (or decided-name "the branch") " · " (time-text decided))))
              (when thread
                (el/button {:on-click #(dispatch! [:layout :open (layout/address (layout/pane :room room) {:thread thread})])}
                  "Open room thread")))
            (when-not (str/blank? text) (el/p {:class "proposal-text"} text))
            (merge-state (:merge p))
            (versions p editor dispatch!)
            (commits p)
            (when (next changes)
              (el/details {:class "review-index"}
                (el/summary {} (str (count changes) " changed files"))
                (mapv (fn [i {:keys [path]}]
                        (el/button {:key path
                                    :on-click (fn [e]
                                                (let [root (.closest (.-currentTarget e) ".review-content")
                                                      file (aget (.querySelectorAll root ".review-file") i)]
                                                  (.focus file)
                                                  (.scrollIntoView file #js {:block "start"})))}
                          path))
                      (range) changes)))
            (when (empty? changes) (el/p {} "No file differs."))
            (mapv #(file-view (assoc state :files files) % dispatch!) changes)
            (decisions p waiting dispatch!)))))))
