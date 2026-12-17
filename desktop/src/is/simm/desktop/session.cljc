(ns is.simm.desktop.session
  "Own transient editor state across layout and roster transitions."
  (:require [is.simm.desktop.layout :as panes]))

(defn change-layout
  "Retire editor state only when a pane actually leaves the layout.
   A command and its receipt outlive the editor that issued it."
  [{:keys [layout] :as state} f & args]
  (let [next-layout (apply f layout args)
        retained (set (panes/tabs next-layout))
        removed (remove retained (panes/tabs layout))]
    (reduce (fn [s pane]
              (update s :enquiries
                      (fn [q]
                        (cond-> q
                          (:drafts q) (update :drafts dissoc pane)
                          (= pane (:origin q)) (dissoc :origin)))))
            (assoc state :layout next-layout) removed)))

(defn finish-command
  "Only the still-attached origin may consume its submitted text."
  [{:keys [origin drafts] :as q} cmd {:keys [error recorded]} unknown?]
  (if (not= cmd (:waiting q))
    q
    (cond-> (assoc q :issue error :working? false)
      (boolean? recorded) (assoc :recovered (if recorded :recorded :absent))
      (not unknown?) (dissoc :waiting :origin)
      (and (nil? error) (= :experiment (:op cmd))) (update :drafts dissoc :parent)
      (and (nil? error) origin (= (:text cmd) (get-in drafts [origin :text])))
      (update :drafts dissoc origin))))
