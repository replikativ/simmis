(ns is.simm.desktop.receipts
  "The room keeps command receipts for replay. Index just the latest
   commands shown in Activity, in journal order, without copying their data.")

(def ^:private limit 12)

(defn- visible? [row]
  (not (#{:monitor-tick :observation-result} (:op row))))

(defn record [state {:keys [command] :as row}]
  (if-not command
    state
    (let [s (assoc-in state [:receipts command] row)
          ids (:recent-commands state [])]
      (cond
        ;; A discussion claim and its completion share a command.
        (visible? row)
        (assoc s :recent-commands
               (let [prior (filterv #(not= command %) ids)]
                 (conj (if (< (count prior) limit) prior (into [] (next prior))) command)))

        ;; Only replacing a visible receipt with a hidden one needs backfill.
        (some #{command} ids)
        (assoc s :recent-commands (->> (vals (:receipts s)) (filter visible?)
                                      (sort-by :position) (take-last limit) (mapv :command)))

        :else s))))

(defn recent [{:keys [receipts recent-commands]}]
  (mapv #(select-keys (receipts %) [:op :position :actor :enabled :decision]) recent-commands))
