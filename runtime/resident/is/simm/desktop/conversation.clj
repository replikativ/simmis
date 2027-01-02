(ns is.simm.desktop.conversation
  "Bounded views and addressed delivery on the canonical Dvergr message log."
  (:require [is.simm.desktop.projection :as projection]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as dh]
            [datahike.dependency-tracking :as deps]
            [datahike.index.entity-set :as es]
            [dvergr.search.secondary :as secondary]
            [is.simm.desktop.screens :as screens]
            [is.simm.desktop.search-index :as index]
            [dvergr.discourse :as d]
            [dvergr.activity :as activity]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as messages]
            [hasch.core :as hasch]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.issues :as issues]
            [is.simm.desktop.requests :as requests]
            [is.simm.room-query :as room-query]
            [is.simm.desktop.room-journal :as digest]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.steps :as steps]
            [is.simm.desktop.transcript :as transcript]))

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- post-id [command] (hasch/uuid [:is.simm.desktop.operations/post command]))

(defn- settled-id [control command]
  (let [id (post-id command)]
    ;; Until publication, absence from the durable store proves nothing.
    (require! (not (d/pending-post? control id)) :unavailable)
    id))

(defn message [control command]
  (speaker/lookup-message control (settled-id control command)))

(defn- pinned-checklist [state id]
  (let [install (get-in state [:receipts (str id)])]
    (when (= :install-checklist (:op install))
      {:command (str id) :fields (str/split (:text install) #" ")})))

(defn own-public-post? [snapshot actor {:keys [id from to metadata]}]
  (boolean (and actor (= (keyword actor) from)
                (not (get-in snapshot [:turns (get-in snapshot [:trigger-run (str id)]) :maintenance]))
                (room-query/post? to (:dvergr/recipients metadata)))))

(def deleted "What stands in the place of a deleted message, for people and assistants." "Message deleted")

(defn rights
  "What this person may do with a post: its author can change and delete it,
   the owner of the room can delete anybody's. Cards that Simmis keeps, such as
   calls, issues and proposals, are not messages."
  [snapshot actor owner? {:keys [id from to metadata]}]
  (let [kind (get-in metadata [:object :kind])
        mine? (and actor (= (keyword actor) from))]
    (when (and (room-query/post? to (:dvergr/recipients metadata))
               (not (get-in snapshot [:changed (str id) :deleted?]))
               (not= :automation from)
               (or (nil? kind) (#{::shared ::checklist ::transcript ::comment :is.simm.desktop.model-turn/request} kind)))
      (cond-> #{}
        (or mine? owner?) (conj :delete)
        (and mine? (not= ::transcript kind)) (conj :edit)))))

(def ^:private logged
  "Where the working logs of assistants keep text."
  [:message/content :message/reasoning :message/summary :tool-call/input :tool-call/result])

(declare public-post-cap)

(defn- same-words?
  "Does another message that people can read say the same?"
  [db message old]
  (some (fn [{:keys [e v]}]
          (let [m (dh/entity db e)]
            (and (= v old) (not= message (:message/id m)) (room-query/post? (:message/to m) (:message/recipients m)))))
        (dh/datoms db :aevt :message/content)))

(defn- forget-in-logs
  "Take a message's old text out of the logs of Runs that were given it, as far
   as assistants can look it up. The logs do not say whose words they are, so
   what another message says as well stays, and so does what is too short to
   tell. What people quoted stays."
  [db message old]
  (when (and (>= (count old) 16) (not (same-words? db message old)))
    (let [quoted #(let [s (pr-str %)] (subs s 1 (dec (count s))))
          olds (distinct (mapcat (juxt quoted identity) [old (subs old 0 (min (count old) public-post-cap))]))
          has? (fn [v] (and (string? v) (some #(str/includes? v %) olds)))
          post? (fn [e] (let [m (dh/entity db e)] (room-query/post? (:message/to m) (:message/recipients m))))]
      (for [attribute logged
            :when (dh/entity db [:db/ident attribute])
            {:keys [e v]} (dh/datoms db :aevt attribute)
            :when (and (has? v) (not (and (= :message/content attribute) (post? e))))]
        [:db/add e attribute (reduce #(str/replace %1 %2 deleted) v olds)]))))

(defn- answered [s message]
  (some (fn [[run turn]] (when (= message (str (:response turn))) run)) (:turns s)))

(defn forget-in-row
  "An event of the journal without the old text of one message: as the question
   or a source of a Run, as the answer of `run`, and in earlier changes of it.
   Another message with the same words is not touched."
  [row message run old now]
  (let [swap #(if (= old %) now %)
        walk (fn walk [x of-message? of-answer?]
               (cond
                 (map? x)
                 (let [ids (keep x [:trigger :message :id])
                       ;; A source has its own id, whatever the Run was asked by.
                       of-message? (if (seq ids) (boolean (some #{message} ids)) of-message?)
                       of-answer? (or of-answer? (and run (= run (:run x))))]
                   (reduce-kv (fn [m k v]
                                (assoc m k (cond (and of-message? (= :text k)) (swap v)
                                                 (and of-answer? (= :answer k)) (swap v)
                                                 :else (walk v of-message? of-answer?))))
                              x x))
                 (or (vector? x) (set? x)) (into (empty x) (map #(walk % of-message? of-answer?)) x)
                 (seq? x) (apply list (map #(walk % of-message? of-answer?) x))
                 :else x))]
    (walk row false false)))

(defn- forget-in-journal [db s message old now]
  (let [run (answered s message)]
    (for [{:keys [e v]} (dh/datoms db :aevt :desk/event)
          :when (or (str/includes? v message) (and run (str/includes? v run)))
          :let [row (edn/read-string v) row' (forget-in-row row message run old now)]
          :when (not= row row')]
      [:db/add e :desk/event (binding [*print-length* nil *print-level* nil] (pr-str row'))])))

(defn change-tx
  "The message itself, changed in the transaction that records the change."
  [conn s {:keys [op message text]}]
  (when (= :change-message op)
    (let [db @conn id (parse-uuid message) now (or text deleted)
          old (:message/content (dh/entity db [:message/id id]))]
      (concat [[:db/add [:message/id id] :message/content now]]
              (forget-in-journal db s message old now)
              (forget-in-logs db id old)))))

(defn change
  "A changed message, also where a turn kept it as a question or an answer, so
   an assistant does not go on from the old text."
  [s {:keys [message text actor at command]}]
  (let [now (or text deleted)
        asked (get-in s [:trigger-run message])
        answered (answered s message)]
    (cond-> (assoc-in (assoc s :last-message-change command) [:changed message] (cond-> {:at at :by actor} (nil? text) (assoc :deleted? true)))
      (get-in s [:turns asked]) (assoc-in [:turns asked :text] now)
      answered (assoc-in [:turns answered :answer] now))))

(defn check-change! [{:keys [control state]} actor owner? {:keys [message text delete]}]
  (let [s @state post (speaker/lookup-message control (parse-uuid message))
        at-work #(#{:running :stopping} (get-in s [:turns % :status]))]
    (require! post :missing)
    (require! (not= (boolean text) (boolean delete)) :invalid)
    (require! (contains? (rights s actor owner? post) (if delete :delete :edit)) :denied)
    ;; A turn publishes its answer under the question that it was given.
    (require! (not (some at-work [(get-in s [:trigger-run message]) (get-in s [:wiki-runs message])])) :answering)))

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

(defn discussion-key
  "One opaque identity per room attachment. Never derive it from mail content."
  [room memory generation]
  (hasch/uuid [::selection room memory generation]))

(defn discussion-root [binding] (hasch/uuid [::discussion binding]))

(defn ensure-discussion!
  "A generated, neutral room card. Only the explicit local action calls
   this. No provider text, recipients, attention routing or assistant dispatch."
  [control binding root]
  (require! (= root (discussion-root binding)) :conflict)
  (let [object {:kind ::discussion :id binding}
        prior (speaker/lookup-message control root)]
    ;; ensure-post! compares the envelope and text. A matching envelope
    ;; belonging to some other object must never become this discussion.
    (when prior (require! (= object (get-in prior [:metadata :object])) :conflict))
    (speaker/ensure-post! control
      (assoc (d/message :automation :team "Discussion of shared mail" nil
                        {:role :assistant :object object})
             :id root :thread-root-id root))))

(defn comment!
  "A room-visible review comment never dispatches an agent, even with @mentions."
  [{:keys [control notify! discuss!]} actor command {review :id} text]
  (let [id (settled-id control command)
        thread (discuss! review)
        parent (speaker/lookup-message control (parse-uuid thread))]
    (speaker/ensure-post! control
      (assoc (d/reply (keyword actor) :team text parent
                      {:role :user :object {:kind ::comment :id (parse-uuid review)}})
             :id id))
    (notify!)
    {:receipt {:command command :message (str id) :thread thread}}))

(defn- evidence! [{:keys [control notify!]} actor command identity body root]
  ;; Never pass quoted commands, mentions or questions through attention.
  (let [id (post-id command)
        object {:kind ::transcript :id identity}
        metadata {:role :user :object object}]
    (when-let [prior (message control command)]
      (require! (= object (get-in prior [:metadata :object])) :conflict))
    (speaker/ensure-post! control
      (assoc (if root
               (d/reply (keyword actor) :team body root metadata)
               (assoc (d/message (keyword actor) :team body nil metadata) :thread-root-id id))
             :id id))
    (notify!)
    {:receipt {:command command :message (str id)}}))

(defn import-transcript! [host actor {:keys [command title text format]}]
  (evidence! host actor command (hasch/uuid [title text format]) (transcript/post-text title text format) nil))

(defn issue!
  "The card of an issue in its room. Its thread is where people discuss it."
  [{:keys [control]} {:keys [id by said message posted?]}]
  (when posted?
    (speaker/ensure-post! control
      (assoc (d/message (keyword by) :team said nil {:role :user :object {:kind ::issue :id (parse-uuid id)}})
             :id (parse-uuid message) :thread-root-id (parse-uuid message)))))

(defn start-call! [{:keys [control]} call]
  (speaker/ensure-post! control
    (assoc (d/message ::meeting :team "Room call" nil
                      {:role :user :object {:kind ::call :id (parse-uuid call)}})
           :id (post-id call) :thread-root-id (post-id call))))

(defn start-share! [{:keys [control]} share]
  (speaker/ensure-post! control
    (assoc (d/message ::share :team "Shared screen" nil
                      {:role :user :object {:kind ::share :id (parse-uuid share)}})
           :id (post-id share) :thread-root-id (post-id share))))

(defn meeting! [desk id parts call]
  ;; One visible thread, independently citable and replayable sections.
  (let [command #(str (hasch/uuid [id %]))
        post #(evidence! desk ::meeting (command %1) id %2 %3)
        parent (when call (or (message (:control desk) call)
                              (throw (ex-info "Call not yet published" {:reason :pending}))))
        first-post (post 0 (first parts) parent)]
    (if (next parts)
      (let [root (or parent (message (:control desk) (command 0)))]
        (into [first-post] (map-indexed #(post (inc %1) %2 root) (next parts))))
      [first-post])))

(defn- finish-post! [ticket ^java.util.concurrent.Semaphore slots notify!]
  ;; A disconnected waiter cannot cancel the physical write. Keep its slot
  ;; until the outcome is known and wake observers only then.
  (let [interrupted? (volatile! false)]
    (try
      (loop []
        (when (try @ticket false
                   (catch InterruptedException _
                     (vreset! interrupted? true)
                     true))
          ;; Distinguish an interrupted wait from a stored exception.
          (if (realized? ticket) @ticket (recur))))
      (finally
        (.release slots)
        ;; Waking current members reads the organization and can block.
        ;; Restore a cancelled wait only after that read has finished.
        (try (notify!)
             (finally (when @interrupted? (.interrupt (Thread/currentThread)))))))))

(defn- admit-plain! [control post ^java.util.concurrent.Semaphore slots after-admission! notify!]
  (require! (.tryAcquire slots) :busy)
  (let [ticket (try (d/admit-post! control post)
                    (catch Throwable t (.release slots) (throw t)))]
    (after-admission! #(finish-post! ticket slots notify!))))

(defn post! [{:keys [control notify! notify-post! guide state members decide-attention post-slots after-admission!]}
              actor {:keys [command text reply]}]
  (let [id (post-id command)
        prior (message control command)
        sender (keyword actor)
        to (speaker/address text)
        parent (when reply (speaker/lookup-message control (parse-uuid reply)))]
    (when reply (require! (room-query/post? (:to parent) (get-in parent [:metadata :dvergr/recipients])) :denied))
    (when (and prior (not (get-in @state [:changed (str id)])))
      (require! (= [sender text reply] [(:from prior) (:content prior) (some-> prior :in-reply-to str)]) :conflict))
    (when (and (nil? prior) (= to :guide)) (require! (:guide-enabled @state) :paused))
    (let [{:keys [targets mentions audience]}
          (when-not prior (agents/attention @state members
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
      (if (and after-admission! post-slots (nil? prior) (nil? reply) (= :team to)
               (empty? targets) (empty? mentions) (empty? audience))
        (admit-plain! control post post-slots after-admission! (or notify-post! notify!))
        (try
          (when-not prior (d/post! control post))
          ;; Sending again what has been changed since does not start anything.
          (when-not (get-in @state [:changed (str id)]) (deliver! control guide @state post))
          (finally (notify!))))
      {:receipt {:command command :message (str id)}})))

(defn- timeline-row? [chat row]
  (and (:message/id row) (= chat (:db/id (:message/chat row)))
       (room-query/post? (:message/to row) (:message/recipients row))))

(defn- public-message [db chat id]
  (when-let [row (and id (dh/entity db [:message/id id]))]
    (when (timeline-row? chat row) row)))

(defn root?
  "A message people can read that starts a thread or could."
  [{:keys [control conn]} id]
  (let [db @conn row (public-message db (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))])) (parse-uuid id))]
    (boolean (and row (= (:message/id row) (or (:message/thread-root-id row) (:message/id row)))))))

(defn- author [people from]
  (cond
    (= ::meeting from) {:author "Room meeting"}
    (= ::share from) {:author "Screen sharing"}
    (= :automation from) {:author "Room automation" :author-kind :automation}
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

(defn- page-item [{:keys [metadata] :as message}]
  ;; Drop raw reasoning, tool data and arbitrary metadata before sharing.
  ;; Retain recipient facts for the per-viewer ownership and rights checks.
  (let [work (public-work message)]
    (cond-> (assoc (select-keys message [:id :from :to :content :ts :thread-root-id :in-reply-to])
                   :metadata (cond-> (select-keys metadata [:run-id :audience :mentions :dvergr/recipients])
                               (:object metadata) (assoc :object (select-keys (:object metadata) [:kind :id]))))
      (seq work) (assoc :work work)
      (seq (drop 32 (activity/message-activities message))) (assoc :work-truncated? true))))

(defn- references [db chat thread-id items]
  ;; An imported envelope can point outside the public timeline. On-page
  ;; targets already passed selection. Look up each other target once.
  (let [loaded (into {} (map (juxt :id identity)) items)
        targets (into #{} (comp (mapcat (juxt :in-reply-to :thread-root-id))
                                (remove nil?)) items)]
    (into {}
          (for [id targets
                :let [item (loaded id)
                      row (when-not item (public-message db chat id))]
                :when (or item row)]
            [id (if item
                  {:object (get-in item [:metadata :object])}
                  (cond-> {:object {:kind (:message/object-kind row) :id (:message/object-id row)}}
                    (not= thread-id id)
                    (assoc :preview {:from (:message/from row) :text (snippet (:message/content row))})))]))))

(defn- project [control people state visible {:keys [id from content ts thread-root-id in-reply-to] :as msg}]
  (let [parent (visible in-reply-to)
        thread (or thread-root-id id)
        activity (when parent (speaker/activity control msg))
        checklist (when (and activity (= ::checklist (get-in parent [:object :kind])))
                    (pinned-checklist state (get-in parent [:object :id])))
        run-id (some-> (or (get-in msg [:metadata :run-id]) (get-in msg [:metadata :object :id])) str)
        turn (get-in state [:turns (or (get-in state [:trigger-run (str id)]) run-id)])
        invitations (when (and (= :team (:to msg)) (not turn))
                      (into [] (keep (fn [endpoint]
                                       (let [a (get people endpoint)]
                                         (when (= "contextual" (get-in state [:roster (:assignment a) :policy]))
                                           (:assignment a)))))
                            (get-in msg [:metadata :audience])))
        work (:work msg)]
    (cond-> (assoc (author people from) :id (str id) :text content :time ts
             :thread (when (or (= id thread) (visible thread)) (str thread))
             :reply (when parent (str in-reply-to)))
      (or (:thread turn) (:review turn)) (assoc :discussion-only? true)
      (seq invitations) (assoc :invitations invitations)
      (and turn (or (= (str id) (:trigger turn)) (= (str id) (:response turn))))
      (assoc :model-run (select-keys turn [:run :handle :trigger :status :route :model :settled? :review-unavailable]))
      (and (:suggestion turn) (:published? turn) (= (str id) (:response turn)))
      (assoc :schedule-ref (select-keys turn [:run :schedule-state]))
      (and (= :automation from) (get-in state [:schedule-posts id]))
      (assoc :schedule-ref (let [activation (get-in state [:schedule-posts id])]
                             {:activation activation :run (get-in state [:activities activation :plan :run])}))
      (and (:wiki-cursor turn) (:published? turn) (= (str id) (:response turn)))
      (assoc :schedule-ref (select-keys turn [:run :activation]))
      (= ::proposal (get-in msg [:metadata :object :kind])) (assoc :proposal (str (get-in msg [:metadata :object :id])))
      (= ::transcript (get-in msg [:metadata :object :kind])) (assoc :transcript? true :meeting (str (get-in msg [:metadata :object :id])))
      (seq (get-in msg [:metadata :audience]))
      (assoc :audience (mapv (fn [actor] (assoc (author people actor) :actor (name actor)))
                             (sort (get-in msg [:metadata :audience]))))
      (seq (get-in msg [:metadata :mentions])) (assoc :mentions (vec (sort (get-in msg [:metadata :mentions]))))
      (:preview parent)
      (assoc :parent (assoc (author people (get-in parent [:preview :from]))
                            :text (get-in parent [:preview :text])))
      (seq work) (assoc :work work)
      (:work-truncated? msg) (assoc :work-truncated? true)
      activity (assoc :guide-activity (cond-> activity checklist (assoc :checklist checklist))))))

(defn- participants [people snapshot]
  (reduce (fn [names {:keys [actor name handle id]}]
                         (assoc names actor {:author name :author-kind :agent :handle handle :assignment id}))
                       people (vals (:roster snapshot))))

(defn search [{:keys [control conn people state]} terms by]
  (let [db @conn
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        names (participants people @state)
        writer #(author names (:message/from %))
        matches-author? #(or (nil? by) (by (writer %)))
        ;; Rank on the immutable room index first. If other conversations,
        ;; internal envelopes or an author filter displace a hit on a full
        ;; page, rerank with the exact timeline restriction before reporting
        ;; results or overflow. A short page already exhausts the index.
        ranked (when (seq terms) (index/ranked db secondary/message-fulltext-ident terms {}))
        visible (when ranked
                  (filterv (fn [[eid]]
                             (let [row (dh/entity db eid)]
                               (and (timeline-row? chat row) (matches-author? row)))) ranked))
        hits (if (or (empty? terms)
                     (and (= (count ranked) index/probe-size) (not= ranked visible)))
               (let [ids (dh/q (into '[:find [?m ...] :in $ ?chat :where] room-query/post-clauses) db chat)
                     allowed (if by (filterv #(matches-author? (dh/entity db %)) ids) ids)]
                 (cond
                   (empty? allowed) []
                   (empty? terms) (map vector (take index/probe-size (sort > allowed)))
                   :else (index/ranked db secondary/message-fulltext-ident terms
                                       {:filter (es/entity-bitset-from-longs allowed)})))
               visible)]
    (if hits
      {:messages (mapv (fn [[eid]]
                         (let [row (dh/entity db eid)]
                           (assoc (writer row) :id (str (:message/id row))
                                  :summary (snippet (:message/content row)))))
                       (take index/page-size hits))
       :limited? (> (count hits) index/page-size)}
      {:unavailable? true})))

(defn- posts
  "Walk one AVET prefix in entity order. Seeks include their cursor.
   Count only visible messages, even across a long run of internal envelopes."
  [db chat thread cursor direction]
  (when chat
    (let [attr (if thread :message/thread-root-id :message/chat)
          value (or thread chat)
          ;; Zero is the workflow cursor for a previously empty room.
          entries (cond
                    (zero? cursor) (dh/seek-datoms db :avet attr value)
                    (= direction :newer) (dh/seek-datoms db :avet attr value cursor)
                    :else (dh/rseek-datoms db :avet attr value cursor))]
      (->> entries
           (take-while #(and (= attr (:a %)) (= value (:v %))))
           (remove #(= cursor (:e %)))
           (keep (fn [datom]
                   (let [row (dh/entity db (:e datom))]
                     (when (and (timeline-row? chat row) (not= thread (:message/id row)))
                       row))))))))

(defn- page [db chat thread cursor direction limit]
  (mapv (juxt :db/id :message/id) (take limit (posts db chat thread cursor direction))))

(defn- thread-tail [db chat root n]
  (take n (posts db chat root Long/MAX_VALUE :older)))

(def public-post-cap
  "How much of one long post, such as a transcript, an assistant is given unasked." 6000)

(def ^:private reading-limits
  "What an assistant is given of a room unasked: about 20,000 tokens, of which
   the thread that it was asked in may take most."
  {:posts 150 :chars 80000 :thread 60000})

(defn- as-read
  "A post as an assistant reads it. `you` is the assistant's own name in the room."
  [names you limit m]
  (let [text (:message/content m) {:keys [author author-kind]} (author names (:message/from m))]
    (cond-> {:id (str (:message/id m)) :at (str/replace (subs (str (.toInstant ^java.util.Date (:message/created-at m))) 0 16) "T" " ")
             :by (cond (and you (= you (:message/from m))) (str author " (you)")
                       (= :agent author-kind) (str author " (assistant)")
                       :else author)
             :text text}
      (:message/in-reply-to m) (assoc :reply-to (str (:message/in-reply-to m)))
      (> (count text) limit) (assoc :text (subs text 0 (.offsetByCodePoints ^String text 0 (.codePointCount ^String text 0 (int limit)))) :truncated true))))

(defn- deleted? [snapshot m] (get-in snapshot [:changed (str (:message/id m)) :deleted?]))

(defn- fitting
  "The first of rows that together fit into so many characters."
  [chars rows]
  (loop [left chars [row & more] rows taken []]
    (let [left (when row (- left 150 (min public-post-cap (count (:message/content row)))))]
      (if (and row (or (nat-int? left) (empty? taken))) (recur left more (conj taken row)) taken))))

(defn reading
  "What an assistant is given of the conversation, the oldest first: the whole
   thread that it was asked in, as far as it fits, and the latest of the room.
   Pin the ids before the request itself is posted."
  [{:keys [control conn people state]} {:keys [thread room? you]} pinned]
  (let [db @conn snapshot @state
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        root (when thread
               (let [m (public-message db chat (parse-uuid thread))]
                 (require! (and m (= (:message/id m) (or (:message/thread-root-id m) (:message/id m)))) :denied)
                 m))
        rows (if pinned
               (mapv #(let [m (public-message db chat (parse-uuid %))] (require! m :stale) m) pinned)
               (let [{:keys [chars] limit :posts} reading-limits
                     alive (remove #(deleted? snapshot %))
                     within (when root (fitting (:thread reading-limits)
                                                (cons root (sequence (comp alive (take limit)) (posts db chat (:message/id root) Long/MAX_VALUE :older)))))
                     seen (into #{} (map :db/id) within)
                     used (transduce (map #(+ 150 (count (:message/content %)))) + 0 within)
                     around (when (and room? (< used chars))
                              (fitting (- chars used) (sequence (comp alive (remove #(seen (:db/id %))) (take (- limit (count within))))
                                                                (posts db chat nil Long/MAX_VALUE :older))))]
                 (sort-by :db/id (concat within around))))
        names (participants people snapshot)]
    (mapv (partial as-read names you public-post-cap) rows)))

(defn look
  "What an assistant asks to see of the conversation: a search, a thread, or
   the posts before one. The oldest first."
  [{:keys [control conn people state] :as host} {query :search :keys [before thread message limit]}]
  (let [db @conn snapshot @state
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        known (fn [id] (let [m (some->> (parse-uuid id) (public-message db chat))] (require! m :missing) m))
        limit (min 50 (or limit 20))
        rows (cond message [(known message)]
                   query (let [{:keys [messages unavailable?]} (search host (index/words query) nil)]
                            (require! (not unavailable?) :unavailable)
                            (map (comp known :id) messages))
                   :else (let [root (some-> thread known) from (some-> before known)
                               older (posts db chat (:message/id root) (or (:db/id from) Long/MAX_VALUE) :older)]
                           (cond->> (take limit older) (and root (nil? before)) (cons root))))
        rows (sort-by :db/id (distinct (remove #(deleted? snapshot %) rows)))
        names (participants people snapshot)
        found (mapv (partial as-read names nil (if message 200000 public-post-cap)) rows)]
    {:messages (loop [left 40000 [m & more] (rseq found) taken ()]
                 (let [left (when m (- left (count (:text m))))]
                   (if (and m (or (nat-int? left) (empty? taken))) (recur left more (cons m taken)) (vec taken))))}))

(defn- aloud
  "One post as it is said to everybody: the words of a person that begin a thread, or the answer
   of an assistant to such words. Threads, cards, notices and unattended work are not."
  [db chat names snapshot m]
  (let [id (str (:message/id m)) from (:message/from m)
        begins? #(= (:message/id %) (or (:message/thread-root-id %) (:message/id %)))
        turn (get-in snapshot [:turns (answered snapshot id)])
        asked (some->> (:trigger turn) parse-uuid (public-message db chat))]
    (cond
      (deleted? snapshot m) nil
      turn (when (and asked (begins? asked) (not-any? turn [:thread :review :activation]))
             {:id id :author (:author (author names from)) :agent (:agent turn) :text (:message/content m) :reply (:trigger turn)})
      (and (begins? m) (contains? names (some-> from name))
           (contains? #{nil :is.simm.desktop.model-turn/request} (:message/object-kind m)))
      {:id id :author (get names (name from)) :by (name from) :text (:message/content m)})))

(defn said
  "What was said aloud after a position, the oldest first, and the position behind it. Without one
   only the position of now. `:change` moves whenever a message is corrected or deleted."
  [{:keys [control conn people state]} after]
  (let [db @conn snapshot @state
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        rows (if after
               (into [] (take 50) (posts db chat nil after :newer))
               (into [] (take 1) (posts db chat nil Long/MAX_VALUE :older)))
        names (participants people snapshot)]
    {:position (or (:db/id (peek rows)) after 0) :change (:last-message-change snapshot)
     :posts (when after (into [] (keep (partial aloud db chat names snapshot)) rows))}))

(defn words
  "The text of these messages as it is now, or nil for one that was deleted."
  [{:keys [control conn state]} ids]
  (let [db @conn snapshot @state
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))]
    (into {} (for [id ids :let [m (public-message db chat (parse-uuid id))]]
               [id (when (and m (not (deleted? snapshot m))) (:message/content m))]))))

(defn- thread-summary [db chat id]
  (let [tail (thread-tail db chat id 51)]
    (when-let [last-post (first tail)]
      {:replies (min 50 (count tail)) :more? (> (count tail) 50)
       :from (:message/from last-post)
       :time (some-> (:message/created-at last-post) inst-ms)})))

(defn- group-id [row] (or (:message/thread-root-id row) (:message/id row)))

(defn- group-root [db chat id]
  (when-let [root (public-message db chat id)]
    (when (= id (group-id root)) root)))

(defn- conversation-row [db chat people cut cursor root]
  (let [id (:message/id root)
        tail (take 51 (posts db chat id cut :older))
        last-post (or (first tail) root)]
    (when (or (nil? cursor) (< (:db/id last-post) (:db/id cursor)))
      {:id (str id) :text (snippet (:message/content root))
       :author (:author (author people (:message/from root)))
       :latest (str (:message/id last-post))
       :time (some-> (:message/created-at last-post) inst-ms)
       :last-author (:author (author people (:message/from last-post)))
       :excerpt (when (seq tail) (snippet (:message/content last-post)))
       :replies (min 50 (count tail)) :more? (> (count tail) 50)})))

(defn conversations
  "Walk public posts newest first. A group belongs to the page containing
   its last visible post at the pinned boundary. On subsequent pages the
   thread index rules out previously returned groups without replaying pages."
  [{:keys [control conn people state]} {:keys [actor limit before through edition thread anchor execution access-revision]
                                        :or {limit 30}}]
  (require! (and (not (or thread anchor execution)) (integer? limit) (<= 1 limit 200)
                 (or (and before through edition) (not (or before through edition)))) :invalid)
  (let [db @conn
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        snapshot @state
        people (participants people snapshot)
        visible #(public-message db chat (parse-uuid %))
        latest (first (filter #(group-root db chat (group-id %)) (posts db chat nil Long/MAX_VALUE :older)))
        head (if through (visible through) latest)
        cursor (when before (visible before))
        token (fn [id] (str (hasch/uuid [::conversations (:id control) actor access-revision limit
                                         (:last-message-change snapshot) (:message/id head) id])))]
    (if (and before (not (and cursor head (<= (:db/id cursor) (:db/id head))
                              (= edition (token before)))))
      {:conversations [] :stale? true}
      (let [cut (some-> head :db/id inc)
            rows (when head
                   (into []
                         (comp (map group-id)
                               (distinct)
                               (keep (partial group-root db chat))
                               (keep (partial conversation-row db chat people cut cursor))
                               (take (inc limit)))
                         (posts db chat nil (or (:db/id cursor) cut) :older)))
            page (vec (take limit rows))
            next-id (:latest (peek page))]
        (cond-> {:conversations page}
          (and through (not= through (str (:message/id latest)))) (assoc :new-activity? true)
          (> (count rows) limit)
          (assoc :older {:conversations true :limit limit :through (str (:message/id head))
                         :before next-id :edition (token next-id)}))))))

(def ^:private heard-limit "How many sentences of a call people see before its transcript is there." 200)

;; Covers selection, off-page references, thread summaries and public
;; activity labels. Journal and viewer overlays are applied after this read.
(def ^:private page-selector
  {:attributes #{:room/slug} :namespaces #{"message" "activity" "tool-use"}})

(def page-tracking {::latest page-selector})

(defn- read-page [db room-id chat thread-id cursor anchor limit]
  (let [rows (page db chat thread-id
                   (cond anchor (inc (:db/id cursor)) cursor (:db/id cursor) :else Long/MAX_VALUE)
                   :older (inc limit))
        selected (vec (reverse (take limit rows)))
        items (mapv page-item (messages/messages-at db room-id selected))
        ;; The last partial page can overlap its predecessor.
        ahead (when (and cursor (seq rows)) (page db chat thread-id (ffirst rows) :newer (inc limit)))]
    {:items items
     :references (references db chat thread-id items)
     :older (when (> (count rows) limit) (str (:id (first items))))
     :newer (when (seq ahead) (str (second (last (take limit ahead)))))
     :discussions (when-not thread-id
                    (into {} (for [{:keys [id thread-root-id]} items
                                   :when (= id thread-root-id)
                                   :let [summary (thread-summary db chat id)]
                                   :when summary]
                               [id summary])))}))

(defn- chat-id [db room-id]
  (:db/id (dh/entity db [:room/slug (store/room-id->slug room-id)])))

(defn- retain-page? [{:keys [items]}]
  ;; A page has at most 50 posts and 32 activity labels per post. Bound
  ;; variable message text separately, including large imported posts.
  (<= (reduce + 0 (map #(count (:content %)) items)) 524288))

(defn invalidate-latest! [{:keys [latest-page]}]
  ;; Detach even a reader paused between capturing its DB and claiming
  ;; the slot. Only the current desk owns the replacement.
  (vreset! latest-page (atom nil)))

(defn- public-rows [control names snapshot {:keys [items references discussions]}]
  (let [people (participants names snapshot)]
    (mapv (fn [{:keys [id] :as msg}]
            (let [summary (get discussions id)
                  changed (get-in snapshot [:changed (str id)])]
              (cond-> (project control people snapshot references msg)
                changed (assoc (if (:deleted? changed) :deleted :edited) (:at changed))
                summary (assoc :discussion
                               (assoc (dissoc summary :from)
                                      :author (:author (author people (:from summary))))))))
          items)))

(defn- rows-at [control names snapshot page]
  ;; The page belongs to one desk. A journal change or a rename replaces
  ;; only its presentation. Neither weak key keeps an old snapshot alive.
  (if-let [slot (::rows page)]
    (let [by-names (projection/at slot snapshot (fn [_] (atom nil)))]
      (projection/at by-names (or names {}) #(public-rows control % snapshot page)))
    (public-rows control names snapshot page)))

(defn window [{:keys [control conn people state] :as host} {:keys [before thread anchor limit actor admin?] :or {limit 50}}]
  ;; Select public IDs before fetching bodies. The cursor is an opaque message
  ;; UUID. The room's append-only Datahike entity order also handles backdating.
  (let [db @conn
        chat (delay (chat-id db (:id control)))
        thread-id (some-> thread parse-uuid)
        root (when thread-id (public-message db @chat thread-id))
        _ (when thread
            (require! (and root (= thread-id (or (:message/thread-root-id root) thread-id))) :denied))
        _ (require! (not (and anchor before)) :invalid)
        cursor-id (or anchor before)
        cursor (some->> cursor-id parse-uuid (public-message db @chat))
        _ (when cursor-id
            (require! (and cursor (or (nil? thread) (= thread-id (:message/thread-root-id cursor)))) :invalid))
        _ (require! (and (integer? limit) (<= 1 limit 200)) :invalid)
        {:keys [items older newer] :as page}
        (if-let [slot (::latest host)]
          (projection/at slot db #(assoc (read-page % (:id control) @chat nil nil nil 50) ::rows (atom nil))
                         retain-page? (deps/token db ::latest page-selector))
          (read-page db (:id control) @chat thread-id cursor anchor limit))
        snapshot @state
        rows (rows-at control people snapshot page)
        summarize (delay (steps/summaries db @(:organization host) actor))]
    {:root (when root (cond-> (assoc (author (participants people snapshot) (:message/from root))
                                     :id thread :text (:message/content root))
                        (= ::discussion (:message/object-kind root)) (assoc :source-discussion? true)))
     :older older :newer newer
     :anchor anchor :chat-limit limit :thread thread
     :chat (mapv (fn [{:keys [id] :as msg} row]
                   (let [turn (get-in snapshot [:turns (get-in row [:model-run :run])])
                         changed (get-in snapshot [:changed (str id)])
                         may (rights snapshot actor admin? msg)]
                     (cond-> row
                       (seq may) (assoc :may may)
                       ;; Under the question while the agent works, then with its answer.
                       (and turn (= (str id) (if (:published? turn) (:response turn) (:trigger turn))))
                       (update :model-run merge (cond-> (@summarize turn)
                                                  ;; The figures under a deleted answer go with it.
                                                  (:deleted? changed) (dissoc :tried))
                               (when-let [reason (steps/failure turn)] {:failure reason})
                               ;; What the person added while the agent worked.
                               (when-let [notes (seq (:guidance turn))]
                                 {:additions (mapv (fn [{:keys [command text step]}]
                                                     {:id command :text text :read? (some? step)})
                                                   notes)}))
                       (and (:published? turn) (= (str id) (:response turn)) (seq (:requests turn)))
                       (assoc :requests (requests/view host snapshot (:run turn) actor))
                       (get-in snapshot [:issue-posts (str id)])
                       (assoc :issue (issues/view host snapshot actor (get-in snapshot [:issues (get-in snapshot [:issue-posts (str id)])])))
                       (= ::call (get-in msg [:metadata :object :kind]))
                       (assoc :call (let [id (str (get-in msg [:metadata :object :id]))
                                          {:keys [heard?] :as call} (get-in snapshot [:calls id])]
                                      (cond-> call
                                        (and heard? (:screens host))
                                        (assoc :heard (screens/heard (:screens host) (:room-id host) id heard-limit)))))
                       (= ::share (get-in msg [:metadata :object :kind]))
                       (assoc :shared (let [id (str (get-in msg [:metadata :object :id]))
                                           share (get-in snapshot [:shares id])]
                                       (assoc (dissoc share :by) :id id :mine? (= actor (:by share)))))
                       (and admin? (= ::transcript (get-in msg [:metadata :object :kind])))
                       (assoc :wiki-run (get-in snapshot [:wiki-runs (str id)]))
                       (and (own-public-post? snapshot actor msg) (not (get-in snapshot [:wiki-runs (str id)])))
                       (assoc :own-post? true :wiki-review (get-in snapshot [:wiki-notes (str id)]))))) items rows)}))

(defn capture-window
  "Capture an admitted chat window for rendering outside the fence. The
   caller supplies the paired journal and room DB from journal/read-basis.
   Capture the slot itself so an edit can retire even an unstarted read.
   A call with live captions still needs the mutable speech file."
  [{:keys [state conn organization latest-page control screens] :as desk} viewer]
  (when-not (and screens (some :heard? (vals (:calls @state))))
    (let [org @organization
          input (assoc (select-keys desk [:people :members :owner])
                       :state state :conn conn :organization (delay org)
                       :control (select-keys control [:id])
                       ::latest (when-not (some viewer [:before :anchor :thread :limit])
                                  @latest-page))]
      #(window input viewer))))

(defn history [host request]
  (let [{:keys [chat older newer]} (window host (assoc request :limit 30))]
    {:older older :newer newer
     :rows (mapv (fn [message]
                   (-> (select-keys message [:id :author :time :reply :model-run])
                       (assoc :summary (snippet (:text message)))))
                 (rseq chat))}))

(def batch-limit 48)

(defn room-batch
  "Use the transcript's indexed page and ordering for workflow discovery.
   Nil captures the live edge. Keep generated maintenance traffic out of
   its own input, but advance over it so an idle room stays idle."
  [{:keys [conn control state]} after]
  (let [db @conn
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        s @state
        rows (when chat (page db chat nil (or after Long/MAX_VALUE) (if after :newer :older) (if after batch-limit 1)))]
    (if after
      (mapv (fn [[eid id]]
              (let [row (dh/entity db eid)
                    run (or (get-in s [:trigger-run (str id)]) (some-> (:message/run-id row) str))]
                {:cursor eid :id (str id) :size (count (:message/content row))
                 :day (digest/day (inst-ms (:message/created-at row)))
                 ;; Generated discussion and proposal cards are not evidence.
                 :generated? (boolean (or (get-in s [:turns run :maintenance])
                                          (#{::proposal ::discussion} (:message/object-kind row))))})) rows)
      (or (ffirst rows) 0))))

(defn install-time-index! [conn]
  ;; Index the original instant, including rows from earlier installations.
  (when-not (:db/index (dh/entity @conn [:db/ident :message/created-at]))
    (dh/transact conn {:tx-data [[:db/add :message/created-at :db/index true]]
                       :tx-options {:allow-index-backfill? true}})))

(defn- headline [names row]
  (merge (author names (:message/from row))
         {:id (str (:message/id row)) :time (inst-ms (:message/created-at row))
          :summary (snippet (:message/content row))}))

(defn calendar [{:keys [conn control people state]} {:keys [from until] :as interval} after]
  (let [db @conn
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        cursor (when after (public-message db chat (parse-uuid after)))
        t (if cursor (inst-ms (:message/created-at cursor)) from)
        _ (require! (or (not after) (and cursor (<= from t (dec until)))) :invalid)
        start (cond-> [:message/created-at (java.util.Date. t)]
                cursor (conj (inc (:db/id cursor))))
        names (participants people @state)
        rows (into [] (comp (take-while #(and (= :message/created-at (:a %)) (< (inst-ms (:v %)) until)))
                            (map #(dh/entity db (:e %)))
                            (filter #(timeline-row? chat %))
                            (take 31)
                            (map #(headline names %)))
                   (dh/seek-datoms db {:index :avet :components start}))]
    (cond-> (assoc interval :rows (vec (take 30 rows)))
      (> (count rows) 30) (assoc :after (:id (nth rows 29))))))

(defn highlights [{:keys [conn control people state members]} actor]
  (let [db @conn
        chat (:db/id (dh/entity db [:room/slug (store/room-id->slug (:id control))]))
        names (participants people @state)
        handle (some #(when (= actor (:actor %)) (:handle %)) members)]
    (when chat
      (mapv (fn [[eid]]
              (let [row (dh/entity db eid)
                    parent (when-let [id (:message/in-reply-to row)] (public-message db chat id))]
                (cond-> (headline names row)
                  (and (not= (keyword actor) (:message/from row))
                       (or (contains? (set (:message/mention-handles row)) handle)
                           (= (keyword actor) (:message/from parent)))) (assoc :direct? true))))
            (page db chat nil Long/MAX_VALUE :older 5)))))
