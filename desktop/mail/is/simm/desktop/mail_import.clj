(ns is.simm.desktop.mail-import
  "Bounded exports from Gmail or a local Briefkasten mirror."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [datahike.blob :as dh-blob]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.mail-format :as fmt :refer [check]]
            [jsonista.core :as json]
            [org.replikativ.briefkasten.blob :as blob]
            [org.replikativ.briefkasten.store :as store])
  (:import [java.io ByteArrayInputStream]
           [java.nio.file Files StandardCopyOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.util Base64 Properties UUID]
           [javax.mail Message$RecipientType Multipart Part Session]
           [javax.mail.internet MimeMessage]
           [org.jsoup Jsoup]))

(def raw-limit (* 4 1024 1024))
(def ^:private session (Session/getInstance (Properties.)))

(defn- short-text [s n]
  (let [s (str s)] (subs s 0 (min (count s) n))))

(defn- contents [^Part root]
  (let [left (volatile! 100)
        budget (volatile! fmt/max-attachment)
        attachments (volatile! [])
        partial (volatile! false)
        body (volatile! {})]
    (letfn [(attachment [^Part part filename]
              (if (>= (count @attachments) 32)
                (vreset! partial true)
                (let [name (short-text (str/replace (or (not-empty filename) "attachment")
                                                     #"[\\/\p{Cntrl}]" "_") 200)
                      bytes (with-open [in (.getInputStream part)] (.readNBytes in (inc @budget)))
                      fits? (<= (alength bytes) @budget)]
                  (if fits? (vswap! budget - (alength bytes)) (vreset! partial true))
                  (vswap! attachments conj
                          (cond-> {:name name} fits? (assoc :data (.encodeToString (Base64/getEncoder) bytes)))))))
            (visit [^Part part depth]
              (if (or (> depth 12) (neg? (vswap! left dec)))
                (vreset! partial true)
                (let [filename (.getFileName part)]
                  (cond
                    (or filename (= "attachment" (some-> (.getDisposition part) str/lower-case)))
                    (attachment part filename)

                    (.isMimeType part "multipart/*")
                    (let [^Multipart parts (.getContent part)]
                      (dotimes [i (min (.getCount parts) @left)]
                        (visit (.getBodyPart parts i) (inc depth)))
                      (when (<= @left 0) (vreset! partial true)))

                    (or (.isMimeType part "text/plain") (.isMimeType part "text/html"))
                    (let [kind (if (.isMimeType part "text/plain") :plain :html)]
                      (if (get @body kind)
                        (vreset! partial true)
                        (vswap! body assoc kind (str (.getContent part)))))

                    :else (attachment part "attachment")))))]
      (visit root 0)
      (let [text (or (:plain @body) (some-> ^String (:html @body) Jsoup/parse .text) "")]
        {:text (short-text text 32768) :attachments @attachments
         :partial (or @partial (> (count text) 32768))}))))

(defn- conversation [^MimeMessage m fallback]
  (if-let [root (some #(some->> (.getHeader m % " ") (re-find #"<[^<>\s]+>"))
                      ["References" "In-Reply-To" "Message-ID"])]
    (str (UUID/nameUUIDFromBytes (.getBytes ^String root "UTF-8")))
    fallback))

(defn parse-message [id thread date ^bytes raw]
  (when (and raw (<= (alength raw) raw-limit))
    (try
      (let [m (MimeMessage. session (ByteArrayInputStream. raw))]
        (with-meta (merge {:id id :thread (or thread (conversation m id))
                :date (max 0 (or date (some-> (.getSentDate m) .getTime) 0))
                :from (short-text (str/join ", " (.getFrom m)) 512)
                :to (short-text (str/join ", " (.getRecipients m Message$RecipientType/TO)) 1024)
                :subject (short-text (.getSubject m) 512)}
               (contents m))
          {::message-id (.getMessageID m)}))
      (catch Exception _ nil))))

(defn- collect-folder [source rows read-one]
  ;; Count encoded bytes as we go. Never accumulate a folder of raw messages.
  (loop [remaining (seq rows) messages [] left (- fmt/max-bytes 8192) partial (:partial source)]
    (if (and remaining (< (count messages) (fmt/window source)))
      (let [m (read-one (first remaining))
            size (when m (inc (alength (json/write-value-as-bytes m))))]
        (if (and m (<= size left))
          (recur (next remaining) (conj messages m) (- left size) partial)
          (recur (next remaining) messages left true)))
      (assoc source :messages messages :partial (boolean (or remaining partial))))))

(def ^:private me "/gmail/v1/users/me/")

(def ^:private excluded-labels #{"DRAFT" "SPAM" "TRASH"})

(defn- gmail-item [fetch {:keys [folder account]} id format]
  (check (and (fmt/text? id 160) (re-matches #"[A-Za-z0-9_-]+" id)))
  (let [path (str me "messages/" id)
        reply (fetch path {:format format} (* 6 1024 1024))
        {:keys [threadId labelIds] :as m} (json/read-value reply json/keyword-keys-object-mapper)]
    (check (and (= id (:id m)) (vector? labelIds) (every? string? labelIds)))
    ;; The list can race a move. A cached body never confers membership.
    (when (if account
            (not-any? excluded-labels labelIds)
            (some #{folder} labelIds))
      (check (and (fmt/text? threadId 160) (seq threadId)))
      m)))

(defn- gmail-message [fetch source cached {:keys [id]}]
  (let [previous (get cached id)]
    (when-let [{:keys [threadId internalDate raw]} (gmail-item fetch source id (if previous "minimal" "raw"))]
      (if previous
        (do (check (= threadId (:thread previous))) previous)
        (parse-message id threadId (parse-long internalDate)
                       (.decode (Base64/getUrlDecoder) ^String raw))))))

(defn- history-number [id]
  ;; Gmail IDs increase with gaps and need not fit in a signed long.
  (check (and (string? id) (re-matches #"[1-9][0-9]{0,19}" id)))
  (bigint id))

(defn- profile-cursor [fetch {:keys [address google-account]}]
  (let [profile (google/gmail-profile fetch address)]
    (check (= google-account (:google-account profile)))
    (:history-id profile)))

(defn- changed-id [{:keys [id]}]
  (check (and (fmt/text? id 160) (seq id)))
  id)

(defn- changes [record kind]
  (let [entries (get record kind [])]
    (check (vector? entries))
    entries))

(defn- check-change! [{:keys [folder account]} selected record]
  ;; Generic messages can duplicate typed changes. Never infer continued
  ;; membership from a generic entry alone, or from the final labels.
  (doseq [kind [:messagesAdded :messagesDeleted]
          {:keys [message]} (changes record kind)]
    (check (not (selected (changed-id message)))))
  (let [generic (changes record :messages)
        labels (for [kind [:labelsAdded :labelsRemoved]
                     {:keys [message labelIds]} (changes record kind)]
                 [(changed-id message) kind labelIds])
        exits (if account :labelsAdded :labelsRemoved)
        excluded (if account excluded-labels #{folder})]
    (check (some seq [generic labels (:messagesAdded record) (:messagesDeleted record)]))
    (doseq [[id kind ids] labels :when (selected id)]
      (check (and (vector? ids) (seq ids) (every? #(and (fmt/text? % 255) (seq %)) ids)))
      (when (= exits kind) (check (not-any? excluded ids))))
    (let [explained (set (map first labels))]
      (doseq [m generic :let [id (changed-id m)] :when (selected id)]
        (check (explained id))))))

(def ^:private history-fields
  (str "historyId,nextPageToken,history(id,messages/id,messagesAdded(message/id),"
       "messagesDeleted(message/id),labelsAdded(message/id,labelIds),labelsRemoved(message/id,labelIds))"))

(defn- read-history! [fetch start through visit!]
  ;; No label filter. Losing the label is precisely the event we need.
  ;; Discard each page before requesting the next. Only publish a cursor
  ;; after draining the entire interval, including changes during the reads.
  (loop [token nil seen #{} previous (history-number start) minimum through]
    (check (not (contains? seen token)))
    (when (>= (count seen) 16)
      (throw (ex-info "History exceeds one refresh" {:reason :history-overflow})))
    (let [page (google/request fetch (str me "history")
                               {:startHistoryId start :maxResults 100 :fields history-fields :pageToken token})
          records (get page :history [])
          _ (check (vector? records))
          last-id (reduce (fn [prior record]
                            (let [id (history-number (:id record))]
                              (check (< prior id))
                              (visit! record)
                              id))
                          previous records)
          next-token (:nextPageToken page)
          high (history-number (:historyId page))]
      (check (<= last-id high))
      (check (<= minimum high))
      (if (contains? page :nextPageToken)
        (do (check (and (fmt/text? next-token 4096) (not (str/blank? next-token))))
            (recur next-token (conj seen token) last-id high))
        (:historyId page)))))

(defn verify-gmail
  "Recheck one fixed set for the controlled reader. Never infer access from
   a page, a previous export or another message in the same thread. Discard
   attachments and require a complete result before publishing any text."
  [request! allowed? {:keys [provider] :as source} ids cursor]
  (fmt/selection! source)
  (check (and (= provider "gmail") (vector? ids) (seq ids) (<= (count ids) fmt/max-messages)
              (= (count ids) (count (set ids)))))
  (let [fetch (fn [path params limit]
                (check (allowed?))
                (let [reply (request! path params limit)]
                  (check (allowed?))
                  reply))
        before-id (profile-cursor fetch source)
        start (if (nil? cursor) before-id cursor)
        _ (check (<= (history-number start) (history-number before-id)))
        rows (mapv (fn [id]
                     (let [before (gmail-item fetch source id "minimal")]
                       (check before)
                       (let [message (gmail-message fetch source nil {:id id})]
                         (check (and message (= (:threadId before) (:thread message))))
                         (dissoc message :attachments))))
                   ids)]
    (doseq [{:keys [id thread]} rows]
      (check (= thread (:threadId (gmail-item fetch source id "minimal")))))
    (let [after (history-number (profile-cursor fetch source))]
      (check (<= (history-number before-id) after))
      {:messages rows :cursor (read-history! fetch start after (partial check-change! source (set ids)))})))

(defn- previous-copy [source file]
  (when (and file (.isFile (io/file file)))
    ;; The previous approval may have covered more messages. Check the
    ;; account and selection before using only the newly listed subset.
    (let [{:keys [history-id messages]} (fmt/read-copy (assoc source :file file :window fmt/max-private-window))]
      {:cursor history-id
       :cached (into {} (map (fn [m] [(:id m) (-> m (assoc :partial (:partial? m)) (dissoc :partial?))])) messages)})))

(defn- gmail-window [fetch {:keys [account folder window] :as source}]
  (let [params (if account {:includeSpamTrash false :q "-in:drafts"} {:labelIds folder})]
    (loop [token nil seen #{} rows [] left (fmt/window source)]
      (let [size (min left fmt/max-messages)
            page (google/request fetch (str me "messages")
                                 (cond-> (assoc params :maxResults size) token (assoc :pageToken token)))
            entries (get page :messages [])
            next-token (:nextPageToken page)]
        (check (and (vector? entries) (<= (count entries) size)))
        (let [items (into rows entries)
              left (- left (count entries))]
          (check (= (count items) (count (set (map changed-id items)))))
          (if (and window next-token (pos? left))
            (do (check (and (< (count seen) 15) (fmt/text? next-token 4096)
                            (not (str/blank? next-token)) (not (seen next-token))))
                (recur next-token (conj seen next-token) items left))
            {:items items :partial (some? next-token)}))))))

(defn- changed-messages [fetch cursor through cached]
  ;; A private copy can be rebuilt. A controlled grant must instead fail
  ;; when history expires, even if all its messages have returned.
  (let [changed (volatile! #{})]
    (try
      (read-history! fetch cursor through
                     (fn [record]
                       (let [messages (concat (changes record :messages)
                                              (for [kind [:messagesAdded :messagesDeleted :labelsAdded :labelsRemoved]
                                                    entry (changes record kind)]
                                                (:message entry)))]
                         (check (seq messages))
                         (vswap! changed into (comp (map changed-id) (filter cached)) messages))))
      @changed
      (catch clojure.lang.ExceptionInfo e
        (when-not (#{:expired-history :history-overflow :limit} (:reason (ex-data e))) (throw e))
        nil))))

(defn- gmail-copy [fetch {:keys [address window] :as source} file]
  (let [{:keys [google-account history-id]} (google/gmail-profile fetch address)
        _ (when (:google-account source) (check (= google-account (:google-account source))))
        source (assoc source :google-account google-account)
        _ (fmt/selection! source)
        {:keys [cached cursor]} (previous-copy source file)
        {:keys [items partial]} (gmail-window fetch source)
        baseline (when window (history-number history-id))
        changed (when (and window cursor (seq cached) (seq items))
                  (check (<= (history-number cursor) baseline))
                  (changed-messages fetch cursor baseline cached))
        ;; Retain the pre-list cursor so changes during enumeration or
        ;; copying are checked again on the next refresh.
        snapshot (collect-folder
                  (cond-> (assoc source :partial partial :observed (System/currentTimeMillis))
                    window (assoc :history-id history-id))
                  items
                  (fn [{:keys [id threadId] :as row}]
                    (let [previous (get cached id)]
                      (if (and previous changed (not (changed id)) (= threadId (:thread previous)))
                        previous
                        (try (gmail-message fetch source cached row)
                             (catch clojure.lang.ExceptionInfo e
                               (when-not (= :limit (:reason (ex-data e))) (throw e))))))))]
    (check (= google-account (google/gmail-account fetch address)))
    snapshot))

(defn gmail
  "Reconcile the current label window. Recheck membership before reusing a body."
  ([fetch address folder] (gmail fetch address folder nil))
  ([fetch address folder file]
   (gmail-copy fetch {:address address :folder folder :provider "gmail"} file)))

(defn mirror [db content-store account folder & [window]]
  (let [address (:mail.account/email (d/entity db [:mail.account/id account]))
        eid (store/get-folder-eid db account folder)
        {:keys [last-sync uidvalidity]} (store/get-folder-sync-state db account folder)
        source (cond-> {:address address :folder folder :provider "briefkasten"}
                 window (assoc :window window))]
    (check (and (seq address) eid last-sync (pos-int? uidvalidity)
                (empty? (:mail.folder/unindexed (d/entity db eid)))))
    (collect-folder
     (assoc source :observed (.getTime last-sync))
     (store/list-messages db eid :limit (inc (fmt/window source)))
     (fn [{:mail.message/keys [uid flags]}]
       (when-not (some #{:deleted} flags)
         (let [cid (:mail.message/raw-blob (store/read-message db eid {:uid uid}))]
           (check (uuid? cid))
           (with-open [in (or (blob/open-stream content-store cid) (check false))]
             (let [raw (.readNBytes in (inc raw-limit))]
               (when (<= (alength raw) raw-limit)
                 (check (= cid (dh-blob/blob-id raw)))
                 (when-let [m (parse-message (str uidvalidity "/" uid) nil nil raw)]
                   ;; Reused Message-IDs must not resolve into the prior mailbox.
                   (update m :thread #(str uidvalidity "/" %))))))))))))

(defn briefkasten [account folder directory & [expected-address window]]
  ;; Open only the existing database and raw blobs. Creating an account also
  ;; writes its configuration and opens an index writer, neither needed here.
  (let [id (UUID/nameUUIDFromBytes (.getBytes (str "briefkasten/" account) "UTF-8"))
        config {:store {:backend :file :path (str directory "/datahike") :id id}
                :schema-flexibility :write :keep-history? true}]
    (check (d/database-exists? config))
    (let [conn (d/connect config)]
      (try (let [db @conn]
             (when expected-address
               (check (= expected-address (:mail.account/email (d/entity db [:mail.account/id (keyword account)])))))
             (mirror db (blob/file-store (str directory "/blobs")) (keyword account) folder window))
           (finally (d/release conn))))))

(defn- stage! [snapshot file commit!]
  (fmt/validate snapshot snapshot)
  (let [bytes (json/write-value-as-bytes snapshot)
        _ (check (<= (alength bytes) fmt/max-bytes))
        path (.toAbsolutePath (.toPath (io/file file)))
        mode (PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))
        tmp (Files/createTempFile (.getParent path) ".mail-" ".tmp"
                                  (into-array java.nio.file.attribute.FileAttribute [mode]))]
    (try
      (with-open [out (io/output-stream (.toFile tmp))] (.write out ^bytes bytes))
      (commit! (.toFile tmp)
               #(Files/move tmp path (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE
                                                                     StandardCopyOption/REPLACE_EXISTING])))
      (finally (Files/deleteIfExists tmp)))))

(defn- replace-copy! [_ move!] (move!))

(defn publish! [snapshot file]
  (stage! snapshot file replace-copy!))

(defn- write-copy! [output read! commit!]
  ;; Serialize read, fetch and atomic replacement. Lock a separate inode so
  ;; replacing the snapshot never releases a second writer on the new file.
  (with-open [lock-file (java.io.RandomAccessFile. (str output ".lock") "rw")
              _lock (or (.tryLock (.getChannel lock-file)) (check false))]
    (let [snapshot (read!)]
      (stage! snapshot output commit!)
      (select-keys (assoc snapshot :count (count (:messages snapshot))) [:count :partial]))))

(defn refresh-gmail!
  "The desktop supplies an exact pinned source and authorizes the final rename."
  [fetch source output commit!]
  (fmt/selection! source)
  (check (= "gmail" (:provider source)))
  (write-copy! output #(gmail-copy fetch source output) commit!))

(defn refresh-mirror! [{:keys [name directory]} source output commit!]
  (write-copy! output #(briefkasten name (:folder source) directory (:address source) (:window source)) commit!))

(defn refresh! [provider account folder input output]
  (write-copy! output
               #(case provider
                  "gmail" (gmail (google/gmail-reader input) account folder output)
                  "gmail-account" (do
                                    (check (= "--all-mail" folder))
                                    (gmail-copy (google/gmail-reader input)
                                                {:address account :account true :provider "gmail"} output))
                  "briefkasten" (briefkasten account folder input))
               replace-copy!))

(defn -main [& [provider account folder input output & extra]]
  (try
    (check (and output (empty? extra) (seq account) (seq folder)))
    (let [{:keys [count partial]} (refresh! provider account folder input output)]
      (println "Messages copied" count (if partial "(partial)" "")))
    (catch Exception _
      (binding [*out* *err*] (println "Mail export failed. Check the source, selection and output path."))
      (System/exit 1))
    (finally (shutdown-agents))))

(defn- newest-in-thread!
  "Private send preflight only. A fixed room selection cannot tell us about
   mail outside its label or window. Never add these IDs to that selection."
  [fetch {:keys [thread date] target :id}]
  (let [{:keys [id messages]}
        (try
          (google/request fetch (str me "threads/" thread)
                          {:format "full" :fields "id,messages(id,threadId,internalDate)"})
          ;; This read precedes the claim. Even a timeout here is a known non-send.
          (catch Exception _ (google/check false :thread-changed)))
        ids (when (vector? messages) (set (map :id messages)))]
    ;; Gmail orders the inbox by internalDate. Do not rely on array order,
    ;; a sender's Date header, or an arbitrary tie-break between messages.
    (google/check
      (and (= thread id) (contains? ids target) (= (count ids) (count messages))
           (every? (fn [{:keys [id threadId internalDate]}]
                     (let [at (when (string? internalDate) (parse-long internalDate))]
                       (and (= thread threadId) (string? id) (seq id) (nat-int? at)
                            (if (= target id) (= date at) (< at date)))))
                   messages))
      :thread-changed)))

(defn reply-headers
  "Read the original again. Keep wire identifiers out of the copy and browser."
  [{:keys [provider address google-account folder sync] :as offer} fetch expected]
  (let [source (select-keys offer [:provider :address :google-account :folder :account])
        message (if (= "gmail" provider)
                  (do (check (= google-account (google/gmail-account fetch address)))
                      (gmail-message fetch source nil expected))
                  (some #(when (= (:id %) (:id expected)) %)
                        (:messages (briefkasten (:name sync) folder (:directory sync) address))))
        {::keys [message-id]} (meta message)
        valid #"<[A-Za-z0-9._+%=-]+@[A-Za-z0-9.-]+>"]
    (check (and message (= (dissoc expected :attachments) (fmt/text-message message))
                (string? message-id) (re-matches valid message-id) (< (count message-id) 900)
                (not (re-find #"[\p{Cntrl}]" (:subject message)))))
    (when (= "gmail" provider) (newest-in-thread! fetch message))
    {:parent message-id}))
