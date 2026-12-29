(ns is.simm.desktop.workspace.panes
  (:require [is.simm.desktop.workspace.settings :as settings]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el]
            [is.simm.desktop.issues.board :as issues]
            [is.simm.desktop.workspace.finder :as finder]
            [is.simm.desktop.workspace.mail :as mail]
            [is.simm.desktop.review.history :as history]
            [is.simm.desktop.accounting.book :as accounting]
            [is.simm.desktop.workspace.frame :as frame]))

(defn view [state dispatch! perspective]
  (el/component
    (case perspective
      (:settings :organization :system) (settings/view state dispatch! perspective)
      :proposals (reviews/perspective state dispatch!)
      :issues (issues/view state dispatch!)
      :search (finder/view state dispatch!)
      :accounting (accounting/view state dispatch!)
      :history (history/view state dispatch!)
      (let [k (layout/kind perspective)]
        (cond
          (:conversation-memory state) (mail/view (assoc state :pane perspective) dispatch!)
          (= :proposal k) (reviews/page (assoc state :pane perspective) dispatch!)
          (layout/memory-settings? perspective) (settings/memory state dispatch! perspective)
          (or (#{:room :feed :inbox} k) (:workspace state))
          (sp/await (frame/view (assoc state :pane perspective) dispatch! k))
          :else (el/p {:class "tasks-view"} "Loading workspace…"))))))
