(ns is.simm.desktop.conversation
  "Bounded views and addressed delivery on the canonical Dvergr message log."
  (:require [clojure.string :as str]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.activity :as activity]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.speaker :as speaker]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn message [control command]
  (speaker/lookup-message control (hasch/uuid [:is.simm.desktop.operations/post command])))

(defn- pinned-checklist [state id]
  (let [install (get-in state [:receipts (str id)])]
    (when (= :install-checklist (:op install))
      {:command (str id) :fields (str/split (:text install) #" ")})))

(defn- public? [to recipients]
  (or (#{:team :guide} to) (and (nil? to) (contains? (set recipients) :team))))

(defn- deliver-guide! [guide control state post]
  (require! (or (:guide-enabled state) (speaker/recorded-reply control (:id post))) :paused)
  (let [object (get-in post [:metadata :object])
        fields (when (= ::checklist (:kind object))
                 (let [pinned (pinned-checklist state (:id object))]
                   (require! pinned :unavailable)
                   (:fields pinned)))]
    (speaker/respond! guide control (assoc post :to :guide :checklist-fields fields))))

(defn- deliver! [control guide s post]
  ;; Only the original durable endpoints may run. Continue after a local
  ;; failure so one broken speaker cannot suppress a sibling's reply.
  (let [targets (disj (get-in post [:metadata :dvergr/recipients] #{}) :team)
        targets (cond-> targets (= :guide (:to post)) (conj :guide))
        roster (into {} (map (juxt :actor identity)) (vals (:roster s)))
        attempt (fn [target]
                  (try
                    (if (= target :guide)
                      (deliver-guide! guide control s post)
                      (let [assignment (roster target)]
                        (require! assignment :unavailable)
                        (agents/respond! control post assignment)))
                    nil
                    (catch Exception e e)))]
    (when-let [failure (first (into [] (keep attempt) (sort targets)))]
      (throw failure))))

(defn post! [{:keys [control notify! guide state people owner decide-attention]} actor {:keys [command text reply]}]
  (let [id (hasch/uuid [:is.simm.desktop.operations/post command])
        prior (message control command)
        sender (keyword actor)
        to (speaker/address text)
        parent (when reply (speaker/lookup-message control (parse-uuid reply)))]
    (when reply (require! (public? (:to parent) (get-in parent [:metadata :dvergr/recipients])) :denied))
    (when prior
      (require! (= [sender text reply] [(:from prior) (:content prior) (some-> prior :in-reply-to str)]) :conflict))
    (when (and (nil? prior) (= to :guide)) (require! (:guide-enabled @state) :paused))
    (let [{:keys [targets mentions audience]}
          (when-not prior (agents/attention @state (agents/members owner people (:enabled @state))
                                            text (:from parent) (or decide-attention agents/contextual-decision)))
          metadata (cond-> {:role :user}
                     (seq mentions) (assoc :mentions mentions)
                     (or (seq audience) (seq targets)) (assoc :audience (into audience targets))
                     (and (= to :guide) (:checklist @state))
                     (assoc :object {:kind ::checklist :id (parse-uuid (get-in @state [:checklist :command]))}))
          post (or prior
                   (assoc (if parent
                            (d/reply sender to text parent metadata)
                            (assoc (d/message sender to text nil metadata) :thread-root-id id))
                          :id id))
          post (if (seq targets)
                 (d/with-recipients post (cond-> (conj targets :team) (= to :guide) (conj :guide)))
                 post)]
      (try
        (when-not prior (d/post! control post))
        (deliver! control guide @state post)
        {:receipt {:command command :message (str id)}}
        (finally (notify!))))))

(defn- public-message [db chat id]
  (when-let [row (and id (dh/entity db [:message/id id]))]
    (when (and (= chat (:db/id (:message/chat row))) (public? (:message/to row) (:message/recipients row)))
      row)))

(defn- author [people from]
  (cond
    (= :guide from) {:author speaker/label :author-kind :agent :handle "@guide"}
    (contains? people from) (get people from)
    :else {:author (get people (some-> from name) "Participant")}))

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
        run-id (some-> (or (get-in msg [:metadata :run-id]) (get-in msg [:metadata :object :id])) str)
        turn (get-in state [:turns (or (get-in state [:trigger-run (str id)]) run-id)])
        invitations (when (and (= :team (:to msg)) (not turn))
                      (into [] (keep (fn [endpoint]
                                       (let [a (get people endpoint)]
                                         (when (= "contextual" (get-in state [:roster (:assignment a) :policy]))
                                           (:assignment a)))))
                            (get-in msg [:metadata :audience])))
        work (public-work msg)]
    (cond-> (assoc (author people from) :id (str id) :text content :time ts
             :thread (when (or (= id thread) (visible thread)) (str thread))
             :reply (when parent (str in-reply-to)))
      (seq invitations) (assoc :invitations invitations)
      (and turn (or (= (str id) (:trigger turn)) (= (str id) (:response turn))))
      (assoc :model-run (select-keys turn [:run :status :route :model :settled?]))
      (seq (get-in msg [:metadata :audience]))
      (assoc :audience (mapv (fn [actor] (assoc (author people actor) :actor (name actor)))
                             (sort (get-in msg [:metadata :audience]))))
      (seq (get-in msg [:metadata :mentions])) (assoc :mentions (vec (sort (get-in msg [:metadata :mentions]))))
      (and parent (not (loaded in-reply-to)))
      (assoc :parent (assoc (author people (:message/from parent))
                            :text (snippet (:message/content parent))))
      (seq work) (assoc :work work)
      (seq (drop 32 (activity/message-activities msg))) (assoc :work-truncated? true)
      activity (assoc :guide-activity (cond-> activity checklist (assoc :checklist checklist))))))

(defn- page [db chat thread cursor direction limit]
  (let [forward? (= direction :newer)]
    (dh/q {:query (cond-> '[:find ?m ?id :in $ ?chat ?bound
                            :where [?m :message/chat ?chat] (or [?m :message/to :team]
                                                      [?m :message/to :guide]
                                                      (and [?m :message/recipients :team] (not [?m :message/to _])))
                            [?m :message/id ?id]]
                    true (conj (if forward? '[(> ?m ?bound)] '[(< ?m ?bound)]))
                    thread (conj ['?m :message/thread-root-id thread] [(list 'not= '?id thread)]))
           :args [db chat cursor]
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
        people (reduce (fn [names {:keys [actor name handle id]}]
                         (assoc names actor {:author name :author-kind :agent :handle handle :assignment id}))
                       people (vals (:roster snapshot)))
        loaded (cond-> (set ids) root (conj thread-id))]
    {:root (when root (assoc (author people (:message/from root))
                             :id thread :text (:message/content root)))
     :older (when (> (count rows) limit) (str (first ids)))
     :newer (when (seq ahead) (str (second (last (take limit ahead)))))
     :anchor anchor :chat-limit limit :thread thread
     :chat (mapv #(project control people snapshot visible loaded (by-id %)) ids)}))
