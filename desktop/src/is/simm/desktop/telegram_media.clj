(ns is.simm.desktop.telegram-media
  "The sound of a voice message, for the transcriber of this host."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as bot])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.time Duration]))

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn audio [token id]
  (let [{:keys [file_path file_size]} (bot/api-call token "getFile" {:file_id id})]
    (when (and (string? file_path) (re-matches #"voice/[a-zA-Z0-9_-]+[.](oga|ogg|opus)" file_path)
               (pos-int? file_size) (<= file_size 4194304))
      (let [request (-> (HttpRequest/newBuilder (URI/create (str "https://api.telegram.org/file/bot" token "/" file_path)))
                        (.timeout (Duration/ofSeconds 20)) .build)
            response (.send ^HttpClient @client request (HttpResponse$BodyHandlers/ofInputStream))]
        (with-open [in ^java.io.InputStream (.body response)]
          (when (= 200 (.statusCode response))
            (let [bytes (.readNBytes in (inc file_size))]
              (when (= file_size (alength bytes)) bytes))))))))
