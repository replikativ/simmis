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

(defn- pane-data [q pane]
  (let [kind (panes/kind pane)
        room (or (panes/room pane) "team")
        path (panes/document pane)]
    (case kind
      :intake (select-keys q [:actions :cases :editing :draft :pending :sending? :error])
      :history (select-keys q [:cases :position :pending])
      (cond-> (select-keys q [:actions :waiting :working? :issue :recovered])
        (panes/room pane) (merge (select-keys q [:names :directory :version])
                                 {:drafts (select-keys (:drafts q) [pane])})
        (= :inbox kind) (merge (select-keys q [:cases :pending]))
        (= :campaigns kind) (assoc :study (:study q) :drafts (select-keys (:drafts q) [:parent]))
        (not= :campaigns kind) (assoc :workspace (if path (get-in q [:documents path])
                                                   (get-in q [:loaded room])))))))

(defn render-items
  "Keyed Spindel items compare by identity. Keep only visible inputs from
   the preceding frame, never a history of closed or unauthorized panes."
  [previous {:keys [layout enquiries status]}]
  (when (= status :online)
    (let [prior (into {} (map (juxt :key identity)) previous)
          reuse (fn [item] (let [old (prior (:key item))] (if (= old item) old item)))]
      (into []
            (mapcat (fn [[i k]]
                      (cond-> [(reuse {:key (panes/route k) :index i :layout layout
                                       :names (:names enquiries)
                                       :data (assoc (pane-data enquiries k)
                                                    :height (get-in layout [:columns i :height])
                                                    :bottom? (contains? (:bottom layout) k)
                                                    :context? (contains? (:contexts layout) k))})]
                        (< i (count (:cuts layout)))
                        (conj (reuse {:key (str "divider-" i) :index i :cuts (:cuts layout)})))))
            (map-indexed vector (panes/showing layout))))))
