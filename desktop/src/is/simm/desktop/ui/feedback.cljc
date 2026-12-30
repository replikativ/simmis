(ns is.simm.desktop.ui.feedback
  "Summaries of current work. No command payloads, source contents or history.")

(defn mirror-message [{:keys [sync-counts schedule]}]
  (let [{:keys [conflict awaiting-upload unverified]} sync-counts]
    (cond
      (= :unavailable sync-counts) "Could not read sync status. Check again before making a change."
      (pos? (or conflict 0)) "File conflict. Refresh to review both versions where available."
      (pos? (or unverified 0)) "Upload unverified. Refresh to check the provider without uploading again."
      (pos? (or awaiting-upload 0)) "Awaiting manual upload. Refresh to download your version or verify an upload."
      (:unavailable? schedule) "Schedules paused. Check the schedule again when storage recovers."
      (:storage-error? schedule) "Schedule changes could not be confirmed. Check the schedule."
      (>= (:failures schedule 0) 2) "Scheduled refresh keeps failing. Check the connection.")))

(defn attention [personal]
  (let [mirrors (filter mirror-message (:file-mirrors personal))
        n (count mirrors)]
    (when (pos? n)
      {:label (if (= n 1) "Check sync" (str "Check sync · " n))
       :description (if (= n 1) "One private mirror needs attention."
                        (str n " private mirrors need attention."))
       :target :settings :section :mirror-status})))
