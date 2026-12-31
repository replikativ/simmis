(ns is.simm.desktop.sync.observation
  "A subscription keeps only its previous directory, latest chat windows and
   file views. Always replace everything else, including expiring sources.")

(defn remember [{:keys [directory browsers loaded view-heads]}]
  {:directory directory :view-heads view-heads :browsers browsers
   :chats (into {} (for [[room data] loaded :when (vector? (:chat data))]
                     [room (:chat data)]))})

(defn- expand [rows head packet]
  (cond
    (vector? packet) packet
    (and (vector? rows) (string? (:retain packet)) (= head (:retain packet))
         (or (not (:shift packet)) (seq rows)))
    (cond-> (if (:shift packet) (into [] (next rows)) rows)
      (:append packet) (conj (:append packet)))))

(defn restore
  "Rebuild a complete response before advancing the poll. A missing predecessor
   discards the whole packet. Nothing from a closed pane survives by merging."
  [{:keys [view-heads chats] :as prior} reply]
  (if (:error reply)
    reply
    (let [directory (expand (:directory prior) (:directory view-heads) (:directory reply))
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
      (if (or (and (map? (:directory reply)) (nil? directory))
              (some (fn [[_ data]] (and (contains? data :chat) (nil? (:chat data)))) loaded)
              (some nil? (vals browsers)))
        {:error :changed}
        (assoc reply :directory directory :loaded loaded :browsers browsers)))))

(defn receive
  "A cancelled request may complete after the next subscription has started."
  [current issued prior packet]
  (when (= current issued) (restore prior packet)))
