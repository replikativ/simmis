(ns is.simm.desktop.conversation
  "Bounded views and addressed delivery on the canonical Dvergr message log."
  (:require [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn message [control command]
  (speaker/lookup-message control (hasch/uuid [:is.simm.desktop.operations/post command])))

(defn post! [{:keys [control notify! guide state]} actor {:keys [command text reply]}]
  (let [id (hasch/uuid [:is.simm.desktop.operations/post command])
        prior (message control command)
        sender (keyword actor)
        to (speaker/address text)
        parent (when reply (speaker/lookup-message control (parse-uuid reply)))]
    (when reply (require! (#{:team :guide} (:to parent)) :denied))
    (when prior
      (require! (= [sender text reply] [(:from prior) (:content prior) (some-> prior :in-reply-to str)]) :conflict))
    (when (and (= to :guide) (not (:guide-enabled @state)))
      (require! (and prior (speaker/recorded-reply control id)) :paused))
    (let [post (or prior
                   (assoc (if parent
                            (d/reply sender to text parent {:role :user})
                            (assoc (d/message sender to text nil {:role :user}) :thread-root-id id))
                          :id id))]
      (try
        (when-not prior (d/post! control post))
        (speaker/respond! guide control post)
        {:receipt {:command command :message (str id)}}
        (finally (notify!))))))

(defn window [{:keys [control conn people]} {:keys [before thread]}]
  ;; Select public IDs before fetching bodies. The cursor is an opaque message
  ;; UUID. The room's append-only Datahike entity order also handles backdating.
  (let [db @conn
        slug (store/room-id->slug (:id control))
        chat (:db/id (dh/entity db [:room/slug slug]))
        cursor (when before (dh/entity db [:message/id (parse-uuid before)]))
        _ (when before (require! (and cursor (= chat (:db/id (:message/chat cursor)))
                                      (#{:team :guide} (:message/to cursor))
                                      (or (nil? thread) (= thread (str (:message/thread-root-id cursor))))) :invalid))
        rows (dh/q {:query (cond-> '[:find ?m ?id :in $ ?chat [?to ...] ?upper
                                     :where [?m :message/chat ?chat] [?m :message/to ?to]
                                     [(< ?m ?upper)] [?m :message/id ?id]]
                             thread (conj ['?m :message/thread-root-id (parse-uuid thread)]))
                    :args [db chat [:team :guide] (or (:db/id cursor) Long/MAX_VALUE)]
                    :order-by '[?m :desc] :limit 51})
        ids (mapv second (reverse (take 50 rows)))
        by-id (when (seq ids) (into {} (map (juxt :id identity))
                                    (d/messages control {:message-ids ids :limit 50})))]
    {:older (when (> (count rows) 50) (str (first ids)))
     :chat-limit 50 :thread thread
     :chat (mapv (fn [id]
                   (let [{:keys [from content thread-root-id in-reply-to]} (by-id id)]
                     {:author (if (= :guide from) speaker/label (get people (name from)))
                      :id (str id) :text content :thread (str (or thread-root-id id))
                      :reply (some-> in-reply-to str)})) ids)}))
