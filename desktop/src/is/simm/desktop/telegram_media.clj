(ns is.simm.desktop.telegram-media
  "Only selected voice notes and explicit draft requests reach these adapters."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as bot])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util.concurrent Semaphore TimeUnit]))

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

(defn assistant
  "An operator-provided, isolated local reply agent. No arguments, inherited
   configuration or conversation history. Only plain text comes back."
  [executable]
  (when executable
    (when-not (and (.isAbsolute (java.io.File. ^String executable))
                   (.canExecute (java.io.File. ^String executable)))
      (throw (ex-info "Expected an absolute executable path for the reply agent" {})))
    (let [slot (Semaphore. 1)]
      (fn [text]
        (when (.tryAcquire slot)
          (try
            (let [builder (doto (ProcessBuilder. ^java.util.List [executable])
                            (.directory (java.io.File. "/"))
                            (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
                  _ (.clear (.environment builder))
                  child (.start builder)
                  result (promise)]
              (try
                (Thread/startVirtualThread
                  (fn []
                    (try
                      (with-open [out (.getOutputStream child)]
                        (.write out (.getBytes ^String text "UTF-8")))
                      (with-open [in (.getInputStream child)]
                        (let [bytes (.readNBytes in 16385)]
                          (deliver result (when (<= (alength bytes) 16384)
                                            (str/trim (String. bytes "UTF-8"))))))
                      (catch Exception _ (deliver result nil)))))
                (when (and (.waitFor child 30 TimeUnit/SECONDS) (zero? (.exitValue child)))
                  (deref result 1000 nil))
                (finally (.destroyForcibly child))))
            (finally (.release slot))))))))
