(ns is.simm.desktop.workspace.panes
  (:require [is.simm.desktop.workspace.settings :as settings]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.environment.views :as environment]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el]
            [is.simm.desktop.issues.board :as issues]
            [is.simm.desktop.workspace.finder :as finder]
            [is.simm.desktop.review.history :as history]
            [is.simm.desktop.accounting.book :as accounting]
            [is.simm.desktop.workspace.frame :as frame]))

(defn- draft
  "The screens somebody turned on in Settings, about a made-up company."
  [state dispatch! perspective]
  (case perspective
    :feed (environment/feed (assoc state :pane :feed) dispatch! frame/briefing)
    :goals (environment/goals state dispatch!)
    :relations (environment/relations state dispatch!)
    :inbox (environment/issues state dispatch!)
    :accounting (environment/resources state dispatch! accounting/view)
    :history (environment/timelines state dispatch! history/view)))

(defn view [{:keys [draft?] :as state} dispatch! perspective]
  (el/component
    (if (and draft? (#{:feed :goals :relations :inbox :accounting :history} perspective))
      (draft state dispatch! perspective)
      (case perspective
        (:settings :organization :system) (settings/view state dispatch! perspective)
        :proposals (reviews/perspective state dispatch!)
        :issues (issues/view state dispatch!)
        :search (finder/view state dispatch!)
        :accounting (accounting/view state dispatch!)
        :history (history/view state dispatch!)
        (let [k (layout/kind perspective)]
          (cond
            (= :proposal k) (reviews/page (assoc state :pane perspective) dispatch!)
            (layout/memory-settings? perspective) (settings/memory state dispatch! perspective)
            (or (#{:room :feed :inbox} k) (:workspace state))
            (sp/await (frame/view (assoc state :pane perspective) dispatch! k))
            :else (el/p {:class "tasks-view"} "Loading workspace…")))))))
