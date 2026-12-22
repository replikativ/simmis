(ns is.simm.desktop.ui.command-status
  "Shared command feedback for the active room and settings panes."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn view [{:keys [waiting working? recovered issue]} dispatch!]
  (when (or (and waiting (not working?)) recovered issue)
    (el/div {:class "command-status"}
      (when (and waiting (not working?))
        (el/button {:class "btn desk-action" :on-click #(dispatch! [:act :retry])}
          (if (#{:recover :receipt :file-receipt :benchmark-receipt} (:op waiting))
            "Check interrupted command"
            (str "Retry " (name (:op waiting))))))
      (when recovered
        (el/p {:role "status"} (if (= :recorded recovered)
                                 "The interrupted command was recorded."
                                 "No receipt found. Review the latest state before submitting.")))
      (when issue
        (el/p {:role "alert"} (if waiting "Outcome unknown. Retry to check the original receipt."
                                (str "Action refused · " (name issue))))))))
