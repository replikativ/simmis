(ns is.simm.desktop.mail-import
  "One-shot export from Gmail or a local Briefkasten mirror. Runs outside the desktop."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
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
        (merge {:id id :thread (or thread (conversation m id))
                :date (max 0 (or date (some-> (.getSentDate m) .getTime) 0))
                :from (short-text (str/join ", " (.getFrom m)) 512)
                :to (short-text (str/join ", " (.getRecipients m Message$RecipientType/TO)) 1024)
                :subject (short-text (.getSubject m) 512)}
               (contents m)))
      (catch Exception _ nil))))

(defn- collect-folder [source rows read-one]
  ;; Count encoded bytes as we go. Never accumulate a folder of raw messages.
  (loop [remaining (seq rows) messages [] left (- fmt/max-bytes 8192) partial (:partial source)]
    (if (and remaining (< (count messages) fmt/max-messages))
      (let [m (read-one (first remaining))
            size (when m (inc (alength (json/write-value-as-bytes m))))]
        (if (and m (<= size left))
          (recur (next remaining) (conj messages m) (- left size) partial)
          (recur (next remaining) messages left true)))
      (assoc source :messages messages :partial (boolean (or remaining partial))))))

(def ^:private me "/gmail/v1/users/me/")

(defn gmail [fetch address folder]
  (check (= address (:emailAddress (google/request fetch (str me "profile") {}))))
  (let [path (str me "messages")
        {:keys [messages nextPageToken]} (google/request fetch path {:labelIds folder :maxResults fmt/max-messages})]
    (check (or (nil? messages) (and (vector? messages) (<= (count messages) fmt/max-messages))))
    (collect-folder
     {:address address :folder folder :provider "gmail" :partial (some? nextPageToken)
      :observed (System/currentTimeMillis)}
     messages
     (fn [{:keys [id]}]
       (check (and (string? id) (re-matches #"[A-Za-z0-9_-]+" id)))
       (try
         (let [reply (fetch (str path "/" id) {:format "raw"} (* 6 1024 1024))
               {:keys [threadId internalDate labelIds raw] :as m}
               (json/read-value reply json/keyword-keys-object-mapper)]
           (check (= id (:id m)))
           (when (some #{folder} labelIds)
             (parse-message id threadId (parse-long internalDate) (.decode (Base64/getUrlDecoder) ^String raw))))
         (catch clojure.lang.ExceptionInfo e
           (when-not (= :limit (:reason (ex-data e))) (throw e))))))))

(defn mirror [db content-store account folder]
  (let [address (:mail.account/email (d/entity db [:mail.account/id account]))
        eid (store/get-folder-eid db account folder)
        {:keys [last-sync uidvalidity]} (store/get-folder-sync-state db account folder)]
    (check (and (seq address) eid last-sync (pos-int? uidvalidity)))
    (collect-folder
     {:address address :folder folder :provider "briefkasten" :observed (.getTime last-sync)}
     (store/list-messages db eid :limit (inc fmt/max-messages))
     (fn [{:mail.message/keys [uid flags]}]
       (when-not (some #{:deleted} flags)
         (when-let [cid (:mail.message/raw-blob (store/read-message db eid {:uid uid}))]
           (when-let [stream (blob/open-stream content-store cid)]
             (with-open [in stream]
               (parse-message (str uidvalidity "/" uid) nil nil (.readNBytes in (inc raw-limit)))))))))))

(defn briefkasten [account folder directory]
  ;; Open only the existing database and raw blobs. Creating an account also
  ;; writes its configuration and opens an index writer, neither needed here.
  (let [id (UUID/nameUUIDFromBytes (.getBytes (str "briefkasten/" account) "UTF-8"))
        config {:store {:backend :file :path (str directory "/datahike") :id id}
                :schema-flexibility :write :keep-history? true}]
    (check (d/database-exists? config))
    (let [conn (d/connect config)]
      (try (mirror @conn (blob/file-store (str directory "/blobs")) (keyword account) folder)
           (finally (d/release conn))))))

(defn publish! [snapshot file]
  (fmt/validate snapshot snapshot)
  (let [bytes (json/write-value-as-bytes snapshot)
        _ (check (<= (alength bytes) fmt/max-bytes))
        path (.toAbsolutePath (.toPath (io/file file)))
        mode (PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))
        tmp (Files/createTempFile (.getParent path) ".mail-" ".tmp"
                                  (into-array java.nio.file.attribute.FileAttribute [mode]))]
    (try
      (with-open [out (io/output-stream (.toFile tmp))] (.write out ^bytes bytes))
      (Files/move tmp path (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE
                                                         StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists tmp)))))

(defn -main [& [provider account folder input output & extra]]
  (try
    (check (and output (empty? extra) (seq account) (seq folder)))
    (let [snapshot (case provider
                     "gmail" (gmail (google/gmail-reader input) account folder)
                     "briefkasten" (briefkasten account folder input))]
      (publish! snapshot output)
      (println "Messages copied" (count (:messages snapshot)) (if (:partial snapshot) "(partial)" "")))
    (catch Exception _
      (binding [*out* *err*] (println "Mail export failed. Check the source, selection and output path."))
      (System/exit 1))
    (finally (shutdown-agents))))
