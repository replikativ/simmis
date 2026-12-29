(ns is.simm.desktop.meeting
  "Desktop-only Jitsi admission. Never put an invitation in the room log."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]
            [is.simm.desktop.transcript :as transcript]
            [clojure.string :as str]
            [replikativ.logging :as log]
            [hasch.core :as hasch]
            [kabel.auth.jwt :as jwt]))

(defn conference-id [owner room] (str (hasch/uuid [::conference owner room])))

(defn issuer [env owner]
  (let [url (env "SIMMIS_JITSI_URL")
        app (or (env "SIMMIS_JITSI_APP_ID") "simmis")
        secret (env "SIMMIS_JITSI_JWT_SECRET")]
    (when (or url secret)
      (let [uri (try (java.net.URI. url) (catch Exception _ nil))]
        (when-not (and uri (.getHost uri)
                       (or (= "https" (.getScheme uri))
                           (and (= "http" (.getScheme uri))
                                (#{"localhost" "127.0.0.1"} (.getHost uri))))
                       (not (.getUserInfo uri)) (not (.getQuery uri)) (not (.getFragment uri))
                       (#{"" "/"} (.getPath uri))
                       (not (str/blank? app)) (not (str/blank? secret)) (<= 32 (count secret)))
          (throw (ex-info "Set a Jitsi origin, app ID and dedicated JWT secret (32+ characters)." {})))
        (fn [room actor display]
          (let [now (quot (System/currentTimeMillis) 1000)
                conference (conference-id owner room)
                token (jwt/sign-hs256 secret
                        {:iss app :aud app :sub "*" :room conference :nbf (- now 10) :exp (+ now 300)
                         :context {:user {:id actor :name display}
                                   ;; Whoever may join may ask for a transcript and a recording. Jitsi refuses what is not named.
                                   :features {:transcription true :recording true}}})]
            {:src (str (.resolve uri (str "/" conference)) "?jwt=" token
                       "#config.disableDeepLinking=true")}))))))

(def speech-path "Where the transcriber sends what is said. The secret follows." "/calls/speech/")

(defn speech-secret [env]
  (when-let [secret (not-empty (env "SIMMIS_CALL_SPEECH_SECRET"))]
    (when-not (re-matches #"[A-Za-z0-9_-]{32,}" secret)
      (throw (ex-info "SIMMIS_CALL_SPEECH_SECRET needs 32 letters or digits or more" {})))
    secret))

(defn listener
  "Answers the status for a request of the transcriber to `uri`, whose body `read` gives.
   It cannot send a header, so the secret is in the address."
  [secret hear!]
  (fn [^String uri read]
    (if-not (java.security.MessageDigest/isEqual (.getBytes (subs uri (count speech-path)) "UTF-8") (.getBytes ^String secret "UTF-8"))
      404
      (try (some-> (read) transcript/sentence hear!)
           200
           ;; Never print what somebody said.
           (catch Exception e
             (log/debug ::speech "A sentence of a call was refused" {:reason (or (:reason (ex-data e)) (class e))})
             403)))))

(defn- candidates [root]
  ;; Jigasi writes transcript*.json into a per-conference directory. Never
  ;; follow mounts supplied as links or route from filenames or utterances.
  (with-open [paths (java.nio.file.Files/walk root 2 (make-array java.nio.file.FileVisitOption 0))]
    (into [] (filter (fn [^java.nio.file.Path p]
                       (and (re-matches #"transcript.*\.json" (str (.getFileName p)))
                            (java.nio.file.Files/isRegularFile p
                              (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS])))))
          (iterator-seq (.iterator paths)))))

(defn scan! [root seen deliver!]
  (doseq [path (candidates root)]
    (let [file (.toFile ^java.nio.file.Path path)
          version [(.length file) (.lastModified file)]]
      (when (not= version (get @seen path))
        (try
          (when (> (.length file) 8388608)
            (throw (ex-info "Meeting file too large" {:reason :limit})))
          (let [meeting (transcript/jigasi (json/read-value file json/keyword-keys-object-mapper))]
            (when (seq (:parts meeting)) (deliver! meeting))
            (swap! seen assoc path version))
          (catch Exception e
            ;; A partial JSON document will be retried when the writer
            ;; changes it. Never print participant data or parser messages.
            (when (or (not (contains? @seen path)) (not= version (:failed (get @seen path))))
              (log/warn ::pending "A transcript of a meeting could not be delivered yet" {:reason (or (:reason (ex-data e)) (class e))}))
            (swap! seen assoc path {:failed version})))))))

(defn- recording
  "What the recorder left in `directory`, or nil. The last thing it does there is to
   write `finished`, see deploy/meet/finished.sh. The name of the video has the
   conference and when it began."
  [^java.io.File directory]
  (when (.isFile (io/file directory "finished"))
    (some (fn [^java.io.File file]
            (when-let [[_ conference begun] (re-matches #"([a-f0-9-]{36})_(\d{4}(?:-\d\d){5})\.mp4" (.getName file))]
              (when (java.nio.file.Files/isRegularFile (.toPath file) (into-array [java.nio.file.LinkOption/NOFOLLOW_LINKS]))
                {:conference conference :file file
                 :at (-> (java.time.LocalDateTime/parse begun (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd-HH-mm-ss"))
                         (.toInstant java.time.ZoneOffset/UTC) .toEpochMilli)})))
          (.listFiles directory))))

(defn collect!
  "Hand over each finished recording below `root` and delete it there, so that the room's
   Memory has the only one. What cannot be delivered is tried again after a minute."
  [^java.io.File root seen deliver!]
  (doseq [^java.io.File directory (.listFiles root)
          :when (and (.isDirectory directory) (not (java.nio.file.Files/isSymbolicLink (.toPath directory)))
                     (< 60000 (- (System/currentTimeMillis) (get-in @seen [directory :at] 0))))]
    (try
      (when-let [found (recording directory)]
        (deliver! found)
        (run! io/delete-file (.listFiles directory))
        (io/delete-file directory)
        (swap! seen dissoc directory))
      (catch Exception e
        (let [reason (or (:reason (ex-data e)) (class e))]
          (when (not= reason (get-in @seen [directory :reason]))
            (log/warn ::recording "The recording of a call could not be delivered yet" {:reason reason}))
          (swap! seen assoc directory {:reason reason :at (System/currentTimeMillis)}))))))

(defn watch!
  "Look every five seconds for what the transcriber and the recorder finished, each in
   its directory if there is one. A long video holds up nothing else."
  [path deliver! expire! & [recordings deliver-recording!]]
  (if-not expire!
    (reify java.io.Closeable (close [_]))
    (let [root (some-> path io/file .toPath)
          seen (atom {})
          recordings (some-> recordings io/file)
          worker (java.util.concurrent.Executors/newScheduledThreadPool 2)]
      (when (and recordings (not (and (.isDirectory recordings) (.canWrite recordings))))
        (throw (ex-info "SIMMIS_RECORDINGS_DIR must be the private directory of the recorder, and writable" {})))
      (when (and root (not (.isDirectory (.toFile root))))
        (throw (ex-info "SIMMIS_TRANSCRIPTS_DIR must be a private Jigasi output directory" {})))
      (.scheduleWithFixedDelay worker
        ^Runnable (fn []
                    (try (expire!) (when root (scan! root seen deliver!))
                         (catch Exception e
                           (log/error ::inbox "The transcripts of meetings cannot be read" {:reason (class e)}))))
        0 5 java.util.concurrent.TimeUnit/SECONDS)
      (when recordings
        (.scheduleWithFixedDelay worker
          ^Runnable (fn [] (try (collect! recordings seen deliver-recording!)
                                (catch Exception e
                                  (log/error ::recordings "The recordings of calls cannot be read" {:reason (class e)}))))
          0 5 java.util.concurrent.TimeUnit/SECONDS))
      worker)))
