(ns is.simm.desktop.sync.observation
  "A subscription keeps only its previous directory, public contacts, latest chat windows and
   file views. Always replace everything else, including expiring sources.")

(defn roster-paths [{:keys [loaded] :as reply}]
  ;; These public fields alone may survive from settings and workspaces.
  (concat [[:directory]]
          (when (get-in reply [:settings :people]) [[:settings :people]])
          (for [[room data] loaded k [:members :people] :when (get data k)]
            [:loaded room k])))

(defn remember [{:keys [browsers loaded view-heads] :as reply}]
  {:roster (into {} (map (fn [path] [path (get-in reply path)])) (roster-paths reply))
   :view-heads view-heads :browsers browsers
   :chats (into {} (for [[room data] loaded :when (vector? (:chat data))]
                     [room (:chat data)]))})

(defn- expand [rows head packet]
  (cond
    (vector? packet) packet
    (and (vector? rows) (string? (:retain packet)) (= head (:retain packet))
         (or (not (:shift packet)) (seq rows)))
    (cond-> (if (:shift packet) (into [] (next rows)) rows)
      (:append packet) (conj (:append packet)))))

(defn- restore-roster [{:keys [roster view-heads]} reply]
  (reduce (fn [result path]
            (let [field (get-in result path)
                  head (when (map? field) (:retain field))]
              (cond
                (and (string? head) (= head (get-in view-heads path)) (get roster path))
                (assoc-in result path (get roster path))
                (or head (and (= path [:directory]) (not (vector? field)))) (reduced nil)
                :else result)))
          reply (roster-paths reply)))

(defn restore
  "Rebuild a complete response before advancing the poll. A missing predecessor
   discards the whole packet. Nothing from a closed pane survives by merging."
  [{:keys [view-heads chats] :as prior} reply]
  (if (:error reply)
    reply
    (let [reply (restore-roster prior reply)
          loaded (into {} (for [[room {:keys [chat] :as data}] (:loaded reply)]
                            [room (if (map? chat)
                                    (assoc data :chat (expand (get chats room)
                                                              (get-in view-heads [:chats room (if (:shift chat) :tail :all)])
                                                              chat))
                                    data)]))
          browsers (into {} (for [[pane entry] (:browsers reply)
                                  :let [old (get-in prior [:browsers pane])]]
                              [pane (if (get-in entry [:data :unchanged?])
                                      (when (= (:request old) (:request entry)) old)
                                      entry)]))]
      (if (or (nil? reply)
              (some (fn [[_ data]] (and (contains? data :chat) (nil? (:chat data)))) loaded)
              (some nil? (vals browsers)))
        {:error :changed}
        (assoc reply :loaded loaded :browsers browsers)))))

(defn receive
  "A cancelled request may complete after the next subscription has started."
  [current issued prior packet]
  (when (= current issued) (restore prior packet)))
