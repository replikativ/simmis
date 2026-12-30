(ns is.simm.desktop.mail
  "A private read-only folder. The importer publishes a bounded file outside
   file Memories. Only the signed-in person's desktop can subscribe to its contents."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.conversation-selection :as selection]
            [is.simm.desktop.mail-format :as fmt :refer [check text?]])
  (:import [java.util.concurrent Executors ScheduledExecutorService ScheduledThreadPoolExecutor TimeUnit]))

(defn load-folder [selection]
  (let [{:keys [observed partial? messages]} (fmt/read-copy selection)
        rows (sort-by (juxt :date :id) messages)
        ;; A freshness check changes the subscription head. Only a changed
        ;; selection or visible content should invalidate an open thread.
        revision (str (hasch/uuid [(:provider selection) (:address selection) (:google-account selection)
                                   (or (:folder selection) :account) partial? (vec rows)]))]
    {:revision revision :head [revision observed] :observed observed :partial? partial?
     :threads (->> rows (group-by :thread) vals
                   (sort-by (comp (juxt :date :id) peek) #(compare %2 %1)) vec)}))

(defn- page [{:keys [threads revision] :as snapshot} {:keys [thread query] :as request}]
  (cond
    (nil? snapshot) {:error :unavailable}
    (not (and (or (nil? thread) (text? thread 160)) (text? (or query "") 128))) {:error :invalid}
    (and thread (not= revision (:revision request))) {:error :changed}
    :else
    (let [needle (str/lower-case (str/trim (or query "")))
          matches? (fn [m] (some #(str/includes? (str/lower-case (m %)) needle) [:subject :from :to :text]))
          selected (when thread (some #(when (= thread (:thread (peek %))) %) threads))]
      (cond-> (select-keys snapshot [:observed :partial? :revision :head])
        (and thread (nil? selected)) (assoc :error :changed)
        selected (assoc :messages selected)
        (nil? thread)
        (assoc :rows (vec (for [ms threads :when (or (empty? needle) (some matches? ms))
                                :let [last-message (peek ms)]]
                            (assoc (select-keys last-message [:thread :subject :from :date])
                                   :count (count ms)
                                   :excerpt (subs (:text last-message) 0 (min 120 (count (:text last-message))))
                                   :attached? (boolean (some (comp seq :attachments) ms))))))))))

(defn- offer [db actor {:keys [id] :as source}]
  (let [{:keys [revision connected? generation]} (org/mail-connection db (parse-uuid actor) id)]
    (assoc (select-keys source [:address :folder :provider :account :window])
           :selection (str id) :generation generation :revision (some-> revision str) :connected? (boolean connected?))))

(defn delivery-ready? [{:keys [ready?] :as account}]
  (and account (or (nil? ready?) (ready?))))

(defn settings [{:keys [mail organization gmail-connector mail-sync delivery]} actor]
  (when-let [sources (get-in mail [:sources actor])]
    (mapv (fn [source]
            (let [item (offer @organization actor source)
                  item (if-let [account (and (:connected? item) (get delivery [actor (:selection item)]))]
                         (assoc item :delivery (cond-> (assoc @(:state account) :via (:via account))
                                                 (not (delivery-ready? account)) (assoc :needs-connection? true)
                                                 (some-> account :busy deref) (assoc :outcome :sending)))
                         item)
                  item (if-let [status (and (:connected? item) (:status mail-sync))]
                         (if-let [sync (status actor source item)] (assoc item :sync sync) item)
                         item)]
              (if-let [status (and (:connected? item) (= "gmail" (:provider item))
                                   (when-let [status (:status gmail-connector)] (status actor (:id source))))]
                (assoc item :google (cond-> status
                                      (:refresh source) (assoc :refresh true)
                                      (and (:until status) (:share source)) (assoc :share true)))
                item))) sources)))

(defn- source [mail actor selection]
  (some #(when (= selection (str (:id %))) %) (get-in mail [:sources actor])))

(defn- current [{:keys [mail organization]} actor selection]
  (some->> (source mail actor selection) (offer @organization actor)))

(defn memories
  "Project only connected offers into the owner's desktop directory. Keep
   addresses out of the file catalog consumed by Git, MCP and room agents."
  [offers]
  (for [{:keys [selection generation address folder provider account connected? google]} offers :when connected?]
    {:id selection :generation generation :title (str address " · " (if account "Account copy" folder))
     :verify-gmail? (boolean (:until google))
     :share-gmail? (true? (:share google))
     :account? (true? account)
     :capabilities [:conversations :search :attachments] :provider provider
     :permission "read" :read-only? true :private? true}))

(defn- private-head [{:keys [snapshot reply-head]} {:keys [thread preview]} account]
  ;; Only an open private thread can observe rehearsals. In particular a
  ;; reply must not change a room preview or the copied messages themselves.
  (let [version (when-not preview (get reply-head thread))]
    (cond-> (:head snapshot)
      version (vector version)
      (and account thread (not preview)) (vector (boolean (delivery-ready? account))))))

(defn snapshot-revisions [{:keys [mail delivery]} actor browsers]
  (let [cache @(:cache mail)]
    (into {} (for [[pane request] (take 3 (when (map? browsers) browsers))
                   :when (:conversations? request)]
               [pane (private-head (get cache [actor (:memory request)]) request
                                   (get delivery [actor (:memory request)]))]))))

(defn- preview [db actor offer snapshot {:keys [memory generation thread preview revision query] :as request} previous]
  ;; Scope comes from the host offer, never a union of folders with matching addresses.
  (cond
    (nil? snapshot) {:error :unavailable}
    (not= revision (:revision snapshot)) {:error :changed}
    :else
    (try
      (let [person (parse-uuid actor)
            room (when (string? (:room preview)) (parse-uuid (:room preview)))
            policy (:audience preview :fixed)]
        (check (and (map? preview)
                    (or room (not (or (contains? preview :room) (contains? preview :audience))))
                    (if (nil? thread) (nil? query) (and (text? thread 160) (seq thread)))))
        (let [audience (when room (org/room-audience db person room policy))
              readers (when audience
                        (mapv #(select-keys % [:name :handle :owner?]) (org/room-people db room)))
              source {:owner person :memory memory :generation generation :thread thread
                      :scope (if (:account offer) :account :folder)}
              rows (if thread (:messages (page snapshot request)) (into [] cat (:threads snapshot)))
              {:keys [messages selection]} (selection/review source rows (dissoc preview :room :audience))
              head (str (hasch/uuid [(:head snapshot) selection room policy readers
                                     (when room (org/title db room))]))]
          (if (= previous head)
            {:unchanged? true}
            (cond-> (assoc (select-keys snapshot [:observed :partial?]) :head head :messages messages :selection selection)
              readers (assoc :readers readers :audience policy)))))
      (catch clojure.lang.ExceptionInfo _ {:error :denied}))))

(defn- observe*
  [{:keys [mail] :as host} actor {:keys [memory generation] :as request} previous]
  (let [{:keys [connected? revision] :as offer} (current host actor memory)
        cache (:cache mail)
        k [actor memory]
        entry (get @cache k)
        account (get (:delivery host) k)
        snapshot (:snapshot entry)]
    (if-not (and (not (.isShutdown ^ScheduledExecutorService (:worker mail)))
                 connected? (true? (:conversations? request)) (pos-int? generation) (= generation (:generation offer))
                 (every? #{:memory :generation :conversations? :thread :query :revision :preview} (keys request)))
      {:error :denied}
      (cond
        (not= revision (:connection entry))
        (do (swap! cache assoc k {:connection revision :last-read (System/currentTimeMillis)})
            ((:refresh! mail) k)
            {:error :loading})
        :else
        (do (swap! cache assoc-in [k :last-read] (System/currentTimeMillis))
            (cond
              (not (contains? entry :snapshot)) {:error :loading}
              (contains? request :preview)
              (let [result (preview @(:organization host) actor offer snapshot request previous)]
                (cond-> result
                  (and (:readers result) (contains? (:reviewers host) actor))
                  (assoc :can-review? (<= (count (:messages result)) fmt/max-messages))))
              (and snapshot (= previous (private-head entry request account))) {:unchanged? true}
              :else
              (let [{:keys [messages] :as result} (page snapshot request)]
                (if (seq messages)
                  (assoc result :head (private-head entry request account) :reply-from (:address offer)
                         :send-via (when (delivery-ready? account) (:via account))
                         :replies (select-keys (:replies entry) (map :id messages)))
                  result))))))))

(defn observe
  "Under the host fence. Keep the preview's provider IDs on the host."
  [host actor request previous]
  (dissoc (observe* host actor request previous) :selection))

(defn reply-fields? [to text]
  ;; A single explicit address. Never interpret a copied display name,
  ;; Reply-To header or participant list as an instruction.
  (and (text? to 254) (re-matches #"[A-Za-z0-9_+%-]+(?:\.[A-Za-z0-9_+%-]+)*@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+" to)
       (text? text 32768) (not (str/blank? text))))

(defn- reply-change [{:keys [state] :as prior} {:keys [action to text]}]
  (case action
    :edit (when (#{:empty :review} state) (assoc prior :state :editing))
    :review (when (= :editing state) {:state :review :to to :text text})
    :simulate (when (= :review state) (assoc prior :state :simulated :occurrence (:version prior)))
    :discard (when (not= :empty state) {:state :empty})
    nil))

(defn rehearse-reply!
  "Under the desktop fence. One volatile slot per message in this copy.
   The review version identifies one simulated occurrence. There is no
   provider dispatch, durable approval or room journal entry."
  [{:keys [mail] :as host} actor {:keys [request message basis action to text] :as data}]
  (cond
    (not mail) {:error :denied}
    (not (and (map? request)
              (= #{:memory :generation :thread :revision :conversations?} (set (keys request)))
              (text? (:thread request) 160) (text? message 160)
              (= (set (keys data)) (cond-> #{:request :message :basis :action}
                                     (= action :review) (conj :to :text)))
              (or (not= action :review) (reply-fields? to text)))) {:error :invalid}
    :else
    (let [{:keys [messages replies observed error]} (observe* host actor request nil)
          prior (get replies message {:state :empty})
          next-reply (reply-change prior data)]
      (cond
        error {:error error}
        (not (some #(= message (:id %)) messages)) {:error :denied}
        (and (= :simulate action) (= :simulated (:state prior)) (= basis (:occurrence prior)))
        {:simulated basis}
        (or (not= basis (:version prior)) (nil? next-reply)) {:error :stale}
        :else
        (let [version (str (random-uuid))
              reply (cond-> (assoc next-reply :version version)
                      (= action :simulate) (assoc :observed observed :at (System/currentTimeMillis)))]
          (swap! (:cache mail) update [actor (:memory request)]
                 #(-> % (assoc-in [:reply-head (:thread request)] version)
                      (assoc-in [:replies message] reply)))
          ((:wake! mail) actor)
          (if (= action :simulate) {:simulated basis} {:changed true}))))))

(defn review-plan
  "Rebuild the owner's exact preview. Only :display goes to the reviewer.
   Pin even a standing audience to the roster shown during review."
  [{:keys [organization] :as host} actor {:keys [request head] :as data}]
  (when (and (= #{:request :head} (set (keys data))) (string? head)
             (map? request) (get-in request [:preview :room]))
    (let [{:keys [can-review? readers messages observed partial? audience] :as result}
          (observe* host actor request nil)]
      (when (and can-review? (= head (:head result)))
        (let [db @organization
              room (parse-uuid (get-in request [:preview :room]))
              offer (current host actor (:memory request))
              choice (:preview request)]
          {:roster (org/room-audience db (parse-uuid actor) room)
           :connection (:revision offer) :head head
           :manifest (selection/manifest result)
           :google-account (:google-account (source (:mail host) actor (:memory request)))
           :display {:action "mail-rehearsal" :room (org/title db room) :room-id (str room)
                     :source (select-keys offer [:provider :address :folder :account])
                     :scope (cond (:message choice) :message (:whole-thread? choice) :thread
                                  :else (:scope choice))
                     :observed observed :partial partial? :audience audience
                     :readers readers :messages messages}})))))

(defn withdraw! [mail actor selection]
  (doseq [[withdraw! source] @(:withdrawals mail) :when (= [actor selection] source)]
    (withdraw!)))

(defn change! [{:keys [mail organization] :as host} actor {:keys [selection revision connect]}]
  (let [prior (current host actor selection)]
    (if (and prior (boolean? connect) (= revision (:revision prior)) (not= connect (:connected? prior)))
      (do
        (org/change! organization (parse-uuid actor)
                     {:op :select-mail :command (random-uuid) :source (parse-uuid selection)
                      :connect connect :window (:window prior) :revision (some-> revision parse-uuid)})
        (when-not connect (withdraw! mail actor selection))
        (swap! (:cache mail) dissoc [actor selection])
        ((:wake! mail) actor)
        {:changed true})
      {:error :stale})))

(defrecord Mailbox [sources cache wake! refresh! worker deadlines fence withdrawals]
  java.io.Closeable
  (close [_]
    (locking fence
      (.shutdownNow ^ScheduledExecutorService worker)
      (.shutdownNow ^ScheduledExecutorService deadlines)
      (reset! cache {})
      (run! (fn [withdraw!] (withdraw!)) (keys @withdrawals)))))

(defn- offers [[actor selections]]
  (check (and (string? actor) (= actor (str (parse-uuid actor)))
              (vector? selections) (seq selections)
              (apply distinct? (map (juxt :provider :address :folder) selections))))
  [actor (mapv (fn [{:keys [address folder provider file] :as selection}]
                 (fmt/selection! selection)
                 (check (and (string? file) (.isAbsolute (java.io.File. file))))
                 (when (contains? selection :share)
                   (check (and (= "gmail" provider) (true? (:share selection)))))
                 (when (contains? selection :refresh)
                   (check (and (= "gmail" provider) (true? (:refresh selection)))))
                 (assoc selection :id (hasch/uuid (cond-> [actor address (or folder :account) provider file]
                                                    (:google-account selection) (conj (:google-account selection))
                                                    (:refresh selection) (conj :refresh)
                                                    (:sync selection) (conj (:sync selection))
                                                    (:delivery selection) (conj (:delivery selection))))))
               selections)])

(defn published!
  "Under the fence, update an open copy. Only a content change ends rehearsals."
  [{:keys [cache wake!]} [actor _ :as k] snapshot]
  (when-let [entry (get @cache k)]
    (when (or (not (contains? entry :snapshot))
              (not= (:head snapshot) (get-in entry [:snapshot :head])))
      (swap! cache update k
             #(cond-> (assoc % :snapshot snapshot)
                (not= (:revision snapshot) (get-in % [:snapshot :revision]))
                (dissoc :replies :reply-head)))
      (wake! actor))))

(defn publish-copy!
  "Validate the staged bytes outside the fence. Only move them under current authority."
  [{:keys [mail fence]} actor selection source allowed? staged move!]
  (let [snapshot (load-folder (assoc source :file staged))]
    (locking fence
      (check (allowed?))
      (move!)
      (published! mail [actor selection] snapshot))))

(defn- refresh! [{:keys [fence mail] :as host} [actor selection :as k]]
  (let [cache (:cache mail)
        active (fn []
                 (let [{:keys [connected? revision]} (current host actor selection)]
                   (when connected? revision)))
        prior (locking fence
                (when-let [{:keys [last-read connection] :as entry} (get @cache k)]
                  (if (and (<= (- (System/currentTimeMillis) last-read) 120000)
                           (= connection (active)))
                    entry
                    (do (swap! cache dissoc k) nil))))]
    (when prior
      (let [snapshot (try (load-folder (source mail actor selection)) (catch Exception _ nil))]
        ;; A disconnect, suspension or direct publication during I/O wins.
        (locking fence
          (let [entry (get @cache k)]
            (when (and (= (:connection prior) (:connection entry) (active))
                       (identical? (:snapshot prior) (:snapshot entry)))
              (published! mail k snapshot))))))))

(defn service [host config wake!]
  (let [sources (into {} (map offers) config)
        cache (atom {})
        worker (Executors/newSingleThreadScheduledExecutor)
        ;; An idle controlled selection must expire even when a private
        ;; file read stalls. No deadline thread starts until the first grant.
        deadlines (doto (ScheduledThreadPoolExecutor. 1) (.setRemoveOnCancelPolicy true))
        refresh (partial refresh! (assoc host :mail {:sources sources :cache cache :wake! wake!}))]
    ;; A writable offer must never feed another person's copy.
    (doseq [[_ copies] (group-by #(.getCanonicalPath (java.io.File. ^String (:file %)))
                                 (mapcat val sources))
            :when (some #(or (:refresh %) (:sync %)) copies)]
      (check (= 1 (count copies))))
    ;; Keep the Memory identity stable. Changing a window retires the
    ;; connection and its schedule even if the operator later changes back.
    (when-let [conn (:organization host)]
      (doseq [[actor offers] sources
              {:keys [id window]} offers
              :let [person (parse-uuid actor)
                    prior (when-let [db @conn] (org/mail-connection db person id))]
              :when (and (:connected? prior) (not= window (:window prior)))]
        (org/change! conn person {:op :select-mail :command (random-uuid) :source id
                                  :connect false :revision (:revision prior)})))
    (when (seq sources)
      (.scheduleWithFixedDelay worker ^Runnable #(run! refresh (keys @cache)) 30 30 TimeUnit/SECONDS))
    (->Mailbox sources cache wake! #(.execute worker ^Runnable (partial refresh %))
               worker deadlines (:fence host) (atom {}))))
