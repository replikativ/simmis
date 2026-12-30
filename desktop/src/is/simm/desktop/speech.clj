(ns is.simm.desktop.speech
  "Sound and video files as text, from the speech program of the calls, see `deploy/meet/speech/server.py`."
  (:require [clojure.string :as str]
            [jsonista.core :as json])
  (:import [java.net URI]
           [java.net.http HttpClient WebSocket WebSocket$Listener]
           [java.nio ByteBuffer]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def ^:private piece 524288)
(def ^:private silent-minutes "How long the program may say nothing. It may have calls to write down first." 10)

(defn address
  "The configured address of the program, or nil."
  [url]
  (when-let [url (not-empty url)]
    (when-not (re-matches #"wss?://[^/\s]+" url)
      (throw (ex-info "SIMMIS_SPEECH_URL must be a ws address without a path, such as ws://127.0.0.1:8011" {})))
    url))

(defn- listener [^LinkedBlockingQueue heard]
  (let [text (StringBuilder.)]
    (reify WebSocket$Listener
      (onText [_ socket part last?]
        (.append text part)
        (when last?
          (.put heard (json/read-value (str text) json/keyword-keys-object-mapper))
          (.setLength text 0))
        (.request socket 1)
        nil)
      (onClose [_ _ _ _] (.put heard {:error "closed"}) nil)
      (onError [_ _ _] (.put heard {:error "closed"})))))

(defn sentences
  "What is said in the bytes of a file, as [{:start-seconds :text}], in any of its languages. With
   `:now?` somebody waits for it. Throws with the `:reason` `:sound` if there is no sound to be read."
  [url ^bytes bytes & {:keys [now?]}]
  (let [heard (LinkedBlockingQueue.)
        ^WebSocket socket (.get (.buildAsync (.newWebSocketBuilder (HttpClient/newHttpClient))
                                             (URI/create (str url (if now? "/now" "/file"))) (listener heard))
                                20 TimeUnit/SECONDS)]
    (try
      (doseq [at (range 0 (alength bytes) piece)]
        (.get (.sendBinary socket (ByteBuffer/wrap bytes at (min piece (- (alength bytes) at))) true) 60 TimeUnit/SECONDS))
      (.get (.sendText socket "end" true) 60 TimeUnit/SECONDS)
      (loop [found []]
        (let [{:keys [error done start text]} (.poll heard silent-minutes TimeUnit/MINUTES)]
          (cond
            done found
            error (throw (ex-info "The speech program could not write a file down" {:reason (if (= "sound" error) :sound :unavailable) :error error}))
            (nil? start) (throw (ex-info "The speech program does not answer" {:reason :unavailable}))
            :else (recur (cond-> found (not (str/blank? text)) (conj {:start-seconds start :text (str/trim text)}))))))
      (finally (.abort socket)))))

(defn paragraphs
  "The sentences, half a minute of them together."
  [sentences]
  (reduce (fn [found {:keys [start-seconds text] :as row}]
            (if (and (seq found) (< (- start-seconds (:start-seconds (peek found))) 30))
              (update-in found [(dec (count found)) :text] str " " text)
              (conj found row)))
          [] sentences))
