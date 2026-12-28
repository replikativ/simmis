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
                                   ;; Whoever may join may ask for a transcript. Jitsi refuses what is not named.
                                   :features {:transcription true}}})]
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

(defn watch! [path deliver! expire!]
  (if-not expire!
    (reify java.io.Closeable (close [_]))
    (let [root (some-> path io/file .toPath)
          seen (atom {})
          worker (java.util.concurrent.Executors/newSingleThreadScheduledExecutor)]
      (when (and root (not (.isDirectory (.toFile root))))
        (throw (ex-info "SIMMIS_TRANSCRIPTS_DIR must be a private Jigasi output directory" {})))
      (.scheduleWithFixedDelay worker
        ^Runnable (fn []
                    (try (expire!) (when root (scan! root seen deliver!))
                         (catch Exception e
                           (log/error ::inbox "The transcripts of meetings cannot be read" {:reason (class e)}))))
        0 5 java.util.concurrent.TimeUnit/SECONDS)
      worker)))
