(ns is.simm.desktop.workspace.panes
  (:require [is.simm.desktop.workspace.settings :as settings]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.elements :as el]
            [is.simm.desktop.workspace.finder :as finder]
            [is.simm.desktop.review.history :as history]
            [is.simm.desktop.accounting.book :as accounting]
            [is.simm.desktop.experiments.simulations :as simulations]
            [is.simm.desktop.workspace.frame :as frame]
            [is.simm.desktop.examples.intake-view :as intake]))

(defn view [state dispatch! perspective]
  (el/component
    (case perspective
      (:settings :organization :system) (settings/view state dispatch! perspective)
      :proposals (reviews/perspective state dispatch!)
      :search (finder/view state dispatch!)
      :accounting (accounting/view state dispatch!)
      :simulations (simulations/view state dispatch!)
      :history (history/view state dispatch! intake/history)
      :intake (intake/view state dispatch!)
      (let [k (layout/kind perspective)]
        (cond
          (layout/memory-settings? perspective) (settings/memory state dispatch! perspective)
          (case k :campaigns (:study state) :room true :feed true :inbox (or (not layout/examples?) (:workspace state)) (:workspace state))
          (sp/await (frame/view (assoc state :pane perspective) dispatch! k))
          :else (el/p {:class "tasks-view"} "Loading workspace…"))))))
