(ns is.simm.desktop.telegram-media
  "Files from a Telegram group and to it. Telegram gives a bot files of up to 20 MB, and takes 50 MB."
  (:require [babashka.http-client :as http]
            [clojure.string :as str]
            [dvergr.channels.telegram :as bot]
            [dvergr.http :as dvergr-http]
            [jsonista.core :as json]))

(def max-fetched 20971520)
(def max-sent 52428800)

(defn attached
  "The file of a message, or nil: its `:id`, `:size`, its `:name` if it has one, and what it is."
  [msg]
  (some (fn [[k label]]
          (when-let [found (if (= :photo k) (last (:photo msg)) (get msg k))]
            (when (string? (:file_id found))
              {:id (:file_id found) :size (:file_size found) :name (:file_name found) :label label
               :spoken? (contains? #{:voice :video_note} k) :sound? (contains? #{:voice :video_note :audio :video} k)})))
        [[:photo "Picture"] [:voice "Voice message"] [:video_note "Video message"] [:audio "Audio"] [:video "Video"]
         ;; An animation comes as a document, too.
         [:document "File"]]))

(defn fetch
  "The `:bytes` of a file and its `:extension`, or nil if it is too large. Other failures throw."
  [token id]
  (let [{:keys [file_path]} (bot/api-call token "getFile" {:file_id id})]
    (when-not (and (string? file_path) (re-matches #"[A-Za-z0-9_/.-]+" file_path) (not (str/includes? file_path "..")))
      (throw (ex-info "Telegram gave no address of a file" {})))
    ;; The address has the token in it, so no failure may show it.
    (let [{:keys [status body]} (try (http/get (str "https://api.telegram.org/file/bot" token "/" file_path)
                                               {:client @dvergr-http/default :as :stream :throw false :timeout 120000})
                                     (catch InterruptedException e (throw e))
                                     (catch Exception e (throw (ex-info "Telegram did not send a file" {:error (class e)}))))]
      (with-open [in ^java.io.InputStream body]
        (when (not= 200 status) (throw (ex-info "Telegram did not send a file" {:error_code status})))
        (let [bytes (.readNBytes in (inc max-fetched))]
          (when (<= (alength bytes) max-fetched)
            {:bytes bytes :extension (second (re-find #"(\.[A-Za-z0-9]{1,8})$" file_path))}))))))

(defn- way
  "How Telegram shows a file of this name."
  [name size]
  (case (some-> (re-find #"\.([^./]+)$" name) second str/lower-case)
    ("jpg" "jpeg" "png" "webp") (if (<= size 10485760) ["sendPhoto" "photo"] ["sendDocument" "document"])
    "mp4" ["sendVideo" "video"]
    ("ogg" "oga" "opus") ["sendVoice" "voice"]
    ("mp3" "m4a") ["sendAudio" "audio"]
    ["sendDocument" "document"]))

(defn send!
  "Send a file with these parameters. Answers and fails as `bot/api-call` does."
  [token params name size in]
  (let [[method field] (way name size)
        {:keys [status body]} (try (http/post (str "https://api.telegram.org/bot" token "/" method)
                                              {:client @dvergr-http/default :throw false :timeout 300000 :as :string
                                               :multipart (conj (vec (for [[k v] params]
                                                                       {:name (clojure.core/name k) :content (if (map? v) (json/write-value-as-string v) (str v))}))
                                                                {:name field :content in :file-name name})})
                                   (catch InterruptedException e (throw e))
                                   (catch Exception e (throw (ex-info "Telegram took no file" {:error (class e)}))))
        {:keys [ok result description parameters error_code]} (try (json/read-value body json/keyword-keys-object-mapper) (catch Exception _ nil))]
    (if ok result
      (throw (ex-info (str "Telegram API error: " description)
                      {:method method :error_code (or error_code status) :retry_after (:retry_after parameters) :description description})))))
