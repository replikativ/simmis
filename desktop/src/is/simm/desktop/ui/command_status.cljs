(ns is.simm.desktop.ui.command-status
  "Shared command feedback for the active room and settings panes."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn issue-label [issue]
  (case issue
    :file-exists "File already exists. Attach the saved revision or choose another name."
    :invalid-file "Check the file type, name and contents. Text files must use UTF-8."
    :file-limit "Files can be up to 1 MiB, or 32 KiB for text."
    :attachment-limit "File saved. Shorten the message before attaching it."
    (str "Action refused · " (name issue))))

(defn view [{:keys [waiting working? recovered issue upload]} dispatch!]
  (when (or (and waiting (not working?)) recovered issue upload)
    (el/div {:class "command-status"}
      (when upload (el/span {:role "status"} (str "Uploading · " upload)))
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
                                (issue-label issue)))))))
