(ns is.simm.desktop.controlled-mail
  "Read an approved, fixed selection through one room. Only a host with an
   independent source authority may install this reader. Personal JSON copies
   cannot supply that authority. Reads run under the desktop fence."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.conversation-selection :as selection]
            [is.simm.desktop.mail-format :as fmt :refer [check]]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent ScheduledExecutorService TimeUnit]))

(defn gmail-authority
  "One fixed set of candidate messages on a connected Gmail offer. The
   operator's verifier runs outside the desktop fence. A lost verification
   closes this authority permanently, including any refresh in flight."
  [{:keys [organization fence mail]} owner folder ids
   {:keys [now max-age-ms expires-at purge-by] :as limits}]
  (let [offer (some #(when (= folder (:id %)) %) (get-in mail [:sources (str owner)]))
        {:keys [connected? revision generation] :as connection} (org/mail-connection @organization owner folder)
        ^ScheduledExecutorService worker (:worker mail)
        _ (check (and (not (.isShutdown worker)) connected? (= "gmail" (:provider offer))
                      (vector? ids) (seq ids) (<= (count ids) fmt/max-messages)
                      (= (count ids) (count (set ids)))
                      (pos-int? max-age-ms) (pos-int? expires-at) (pos-int? purge-by)
                      (< (now) expires-at) (<= expires-at purge-by)))
        grant (merge (select-keys limits [:max-age-ms :expires-at :purge-by])
                       {:subject (parse-uuid (:google-account offer)) :authorization (random-uuid)
                        :connection revision :generation generation
                        :scope (if (:account offer) :account :folder)})
        approvals (atom {})
        state (atom :pending)
        writer (Object.)]
    (letfn [(close! []
              (reset! state :closed)
              (swap! (:withdrawals mail) dissoc close!)
              (let [[before _] (reset-vals! approvals {})]
                (doseq [reader (set (mapcat #(get-in % [:audience :readers]) (vals before)))
                        :while (not (.isShutdown worker))]
                  ((:wake! mail) (str reader)))))
            (valid? [t start]
              (and (not= :closed @state) (not (.isShutdown worker)) (<= start t) (< (- t start) max-age-ms)
                   (< t expires-at) (= connection (org/mail-connection @organization owner folder))))
            (active? [t]
              (if (valid? t (:verified-at @state t)) true (do (close!) false)))
            (expire! [start]
              ;; A previous timer must never remove a newer verification.
              (locking fence
                (when (= start (:verified-at @state)) (close!))))
            (publish! [start rows cursor]
              (locking fence
                (let [t (now)]
                  (if (and (active? t) (valid? t start)
                           (= ids (mapv :id rows))
                           (or (= :pending @state) (= rows (:messages @state))))
                    (do
                      ;; Track only published snapshots. A pending read checks
                      ;; the connection and mailbox lifetime again here.
                      (when (= :pending @state)
                        (swap! (:withdrawals mail) assoc close! [(str owner) (str folder)]))
                      (.schedule worker ^Runnable #(expire! start)
                                 (min (- expires-at t) (- max-age-ms (- t start))) TimeUnit/MILLISECONDS)
                      (reset! state (assoc grant :verified-at start :messages rows :cursor cursor))
                      true)
                    (do (close!) false)))))
            (refresh! [verify]
              ;; Waiting on a slow provider must never block a disconnect.
              (check (not (Thread/holdsLock fence)))
              (locking writer
                (when-let [[start previous] (locking fence
                                              (let [t (now)] (when (active? t) [t (:cursor @state)])))]
                  (try
                    (let [source (select-keys offer [:provider :address :folder :account :google-account])
                          {:keys [messages cursor]} (verify source ids previous)]
                      (check (and (string? cursor) (seq cursor)
                                  (vector? messages) (= (count ids) (count messages))))
                      (publish! start (mapv #(select-keys % [:id :thread :from :to :date :subject :text :partial])
                                            messages) cursor))
                    (catch Exception _ (locking fence (close!)) false)))))]
      {:now now :approvals approvals :refresh! refresh!
       :candidate-ids ids :label (select-keys offer [:provider :address :folder :account])
       :withdraw! (fn [] (locking fence (close!)))
       :current (fn [actor id]
                  (when (and (= owner actor) (= folder id))
                    (locking fence (when (and (active? (now)) (map? @state)) (dissoc @state :cursor)))))})))

(defn- authorized-copy
  "current is a nonblocking lookup of an immutable, verified snapshot. The
   authority rotates authorization on withdrawal, even if later reversed."
  [db {:keys [current now]} owner folder]
  (let [{:keys [connected? generation revision]} (org/mail-connection db owner folder)]
    (check connected?)
    (let [{:keys [subject authorization scope verified-at max-age-ms expires-at purge-by messages]
           :as copy} (current owner folder)
          t (now)]
      (check (and (uuid? subject) (uuid? authorization) (#{:folder :account} scope)
                  (= generation (:generation copy)) (= revision (:connection copy))
                  (pos-int? verified-at) (pos-int? max-age-ms)
                  (pos-int? expires-at) (pos-int? purge-by)
                  (<= verified-at t) (< (- t verified-at) max-age-ms)
                  (< t expires-at) (<= expires-at purge-by)
                  (vector? messages) (<= (count messages) fmt/max-messages)))
      {:source (assoc (select-keys copy [:subject :authorization :scope :connection :generation
                                        :max-age-ms :expires-at :purge-by])
                      :memory (str folder) :owner owner)
       :messages messages})))

(defn- prepare [{:keys [organization controlled-mail]} owner folder room thread choice]
  (let [db @organization
        audience (org/room-audience db owner room)
        {:keys [source messages]} (authorized-copy db controlled-mail owner folder)
        rows (if thread (filterv #(= thread (:thread %)) messages) messages)]
    (check (or (nil? thread) (and (fmt/text? thread 160) (seq thread))))
    (let [result (selection/review (assoc source :thread thread) (mapv fmt/text-message rows) choice)]
      ;; Each Gmail verifier follows precisely one selection. Changes to
      ;; unrelated mail cannot affect its validity or visible head.
      (when-let [ids (:candidate-ids controlled-mail)]
        (check (= ids (get-in result [:selection :ids]))))
      {:audience audience
       :manifest (selection/manifest result)
       :display {:action "mail-share" :source (:label controlled-mail) :room (org/title db room) :room-id (str room)
                 :readers (mapv #(select-keys % [:name :handle :owner?]) (org/room-people db room))
                 :audience :fixed :messages (:messages result)
                 :scope (cond (:message choice) :message (:whole-thread? choice) :thread
                              :else (:scope choice))
                 :limits (select-keys source [:max-age-ms :expires-at :purge-by])}})))

(defn- attach!
  "Called once at the writer. A durable attachment alone cannot recover
   a manifest lost on expiry or restart."
  [{:keys [organization controlled-mail mail fence]} owner {:keys [manifest audience] :as plan}]
  (let [{:keys [room readers]} audience
        {:keys [approvals now]} controlled-mail
        id (random-uuid)
        forget! (fn []
                  (locking fence (swap! approvals dissoc id))
                  (run! #((:wake! mail) (str %)) readers))]
    (org/change! organization owner {:op :attach-conversation :room room :command id})
    (let [basis (org/conversation-path @organization owner id audience)
          remaining (- (get-in manifest [:source :expires-at]) (now))]
      (if-not (pos? remaining)
        {:error :changed}
        (do
          (.schedule ^ScheduledExecutorService (:worker mail) ^Runnable forget! remaining TimeUnit/MILLISECONDS)
          (swap! approvals assoc id (select-keys plan [:manifest :audience]))
          {:room (str room) :memory (str id) :generation (:generation basis) :conversations? true})))))

(defn confirm!
  "Host integration seam for simulated consent. There is no HTTP command,
   production authority or terminal action for sharing. A rehearsal cannot
   answer a share request."
  [host owner folder room thread choice]
  (review/decide! host (str owner)
                  #(when (:controlled-mail host)
                     (try (prepare host owner folder room thread choice)
                          (catch clojure.lang.ExceptionInfo _ nil)))
                  (partial attach! host owner)))

(defn- read-selection
  [db service person {:keys [memory room generation conversations?] :as request} previous]
  (check (and (true? conversations?) (string? memory) (string? room) (pos-int? generation)
              (= #{:memory :room :generation :conversations?} (set (keys request)))))
  (let [id (parse-uuid memory)
        {:keys [manifest audience]} (get @(:approvals service) id)
        {:keys [owner]} audience]
    (check (and id (= memory (str id)) (= room (str (:room audience))) manifest))
    (let [basis (org/conversation-path db person id audience)]
      (check (= generation (:generation basis)))
      (let [{:keys [source messages]} (authorized-copy db service owner (parse-uuid (get-in manifest [:source :memory])))
            ids (set (:ids manifest))
            rows (into [] (comp (filter #(ids (:id %))) (map fmt/text-message)) messages)
            visible (selection/reviewed-messages manifest (assoc source :thread (get-in manifest [:source :thread])) rows)
            head (str (hasch/uuid [basis (:version manifest)]))]
        ;; Even a cached response depends on current consent and exact content.
        (if (= head previous) {:unchanged? true}
            {:head head :messages visible :expires-at (:expires-at source)})))))

(defn observations
  "Only explicit room paths, never the file rail. Recompute the bounded
   response at delivery, including cache hits and expiry without a DB write."
  [{:keys [organization controlled-mail]} actor {:keys [browsers heads]}]
  (when controlled-mail
    (let [db @organization
          person (parse-uuid actor)]
      (into {} (for [[pane request] (take 3 (when (map? browsers) browsers))
                     :when (and (string? pane) (map? request) (:conversations? request) (:room request))]
                 [pane (try (read-selection db controlled-mail person request (get heads pane))
                            (catch Exception _ {:error :denied}))])))))
