(ns is.simm.desktop.conversation
  "Bounded views and addressed delivery on the canonical Dvergr message log."
  (:require [clojure.string :as str]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.activity :as activity]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn message [control command]
  (speaker/lookup-message control (hasch/uuid [:is.simm.desktop.operations/post command])))

(defn- pinned-checklist [state id]
  (let [install (get-in state [:receipts (str id)])]
    (when (= :install-checklist (:op install))
      {:command (str id) :fields (str/split (:text install) #" ")})))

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
    (let [metadata (cond-> {:role :user}
                     (and (= to :guide) (:checklist @state))
                     (assoc :object {:kind ::checklist :id (parse-uuid (get-in @state [:checklist :command]))}))
          post (or prior
                   (assoc (if parent
                            (d/reply sender to text parent metadata)
                            (assoc (d/message sender to text nil metadata) :thread-root-id id))
                          :id id))]
      (try
        (when-not prior (d/post! control post))
        (let [object (get-in post [:metadata :object])
              fields (when (= ::checklist (:kind object))
                       (let [pinned (pinned-checklist @state (:id object))]
                         (require! pinned :unavailable)
                         (:fields pinned)))]
          (speaker/respond! guide control (assoc post :checklist-fields fields)))
        {:receipt {:command command :message (str id)}}
        (finally (notify!))))))

(defn- public-message [db chat id]
  (when-let [row (and id (dh/entity db [:message/id id]))]
    (when (and (= chat (:db/id (:message/chat row))) (#{:team :guide} (:message/to row)))
      row)))

(defn- author [people from]
  (if (= :guide from) speaker/label (get people (some-> from name) "Participant")))

(defn- snippet [^String text]
  ;; Stop at a code point boundary, including when an emoji straddles the limit.
  (when text
    (if (> (.codePointCount text 0 (.length text)) 96)
      (str (.substring text 0 (.offsetByCodePoints text 0 96)) "…")
      text)))

(defn- public-work [message]
  ;; Only metadata on the admitted envelope. Never traverse a run tree or
  ;; expose private prompts, tool payloads, arbitrary outcomes or reasoning.
  (mapv (fn [a]
          (cond-> {:id (str (:activity/id a))
                   :kind (:activity/kind a) :verb (:activity/verb a)}
            (:activity/status a) (assoc :status (:activity/status a))
            (:activity/run-id a) (assoc :run (str (:activity/run-id a)))
            (:activity/tool-name a) (assoc :tool (snippet (:activity/tool-name a)))))
        (take 32 (activity/message-activities message))))

(defn- project [control people state visible loaded {:keys [id from content ts thread-root-id in-reply-to] :as msg}]
  ;; Imported envelopes may refer to another audience. Only publish links and
  ;; previews for targets that would themselves pass this window's policy.
  (let [parent (visible in-reply-to)
        thread (or thread-root-id id)
        activity (when parent (speaker/activity control msg))
        checklist (when (and activity (= ::checklist (:message/object-kind parent)))
                    (pinned-checklist state (:message/object-id parent)))
        work (public-work msg)]
    (cond-> {:author (author people from) :id (str id) :text content :time ts
             :thread (when (or (= id thread) (visible thread)) (str thread))
             :reply (when parent (str in-reply-to))}
      (and parent (not (loaded in-reply-to)))
      (assoc :parent {:author (author people (:message/from parent))
                      :text (snippet (:message/content parent))})
      (seq work) (assoc :work work)
      (seq (drop 32 (activity/message-activities msg))) (assoc :work-truncated? true)
      activity (assoc :guide-activity (cond-> activity checklist (assoc :checklist checklist))))))

(defn- page [db chat thread cursor direction limit]
  (let [forward? (= direction :newer)]
    (dh/q {:query (cond-> '[:find ?m ?id :in $ ?chat [?to ...] ?bound
                            :where [?m :message/chat ?chat] [?m :message/to ?to]
                            [?m :message/id ?id]]
                    true (conj (if forward? '[(> ?m ?bound)] '[(< ?m ?bound)]))
                    thread (conj ['?m :message/thread-root-id thread] [(list 'not= '?id thread)]))
           :args [db chat [:team :guide] cursor]
           :order-by (if forward? '[?m :asc] '[?m :desc]) :limit (inc limit)})))

(defn window [{:keys [control conn people state]} {:keys [before thread anchor limit] :or {limit 50}}]
  ;; Select public IDs before fetching bodies. The cursor is an opaque message
  ;; UUID. The room's append-only Datahike entity order also handles backdating.
  (let [db @conn
        slug (store/room-id->slug (:id control))
        chat (:db/id (dh/entity db [:room/slug slug]))
        visible (memoize (partial public-message db chat))
        thread-id (some-> thread parse-uuid)
        root (visible thread-id)
        _ (when thread
            (require! (and root (= thread-id (or (:message/thread-root-id root) thread-id))) :denied))
        _ (require! (not (and anchor before)) :invalid)
        cursor-id (or anchor before)
        cursor (some-> cursor-id parse-uuid visible)
        _ (when cursor-id
            (require! (and cursor (or (nil? thread) (= thread-id (:message/thread-root-id cursor)))) :invalid))
        _ (require! (and (integer? limit) (<= 1 limit 200)) :invalid)
        rows (page db chat thread-id
                   (cond anchor (inc (:db/id cursor)) before (:db/id cursor) :else Long/MAX_VALUE)
                   :older limit)
        ids (mapv second (reverse (take limit rows)))
        ;; The final partial page overlaps the preceding window, so a client
        ;; with an expanded window can still advance without dropping rows.
        ahead (when (and cursor (seq rows)) (page db chat thread-id (ffirst rows) :newer limit))
        by-id (when (seq ids) (into {} (map (juxt :id identity))
                                    (d/messages control {:message-ids ids :limit limit})))
        snapshot @state
        loaded (cond-> (set ids) root (conj thread-id))]
    {:root (when root {:author (author people (:message/from root))
                       :id thread :text (:message/content root)})
     :older (when (> (count rows) limit) (str (first ids)))
     :newer (when (seq ahead) (str (second (last (take limit ahead)))))
     :anchor anchor :chat-limit limit :thread thread
     :chat (mapv #(project control people snapshot visible loaded (by-id %)) ids)}))
