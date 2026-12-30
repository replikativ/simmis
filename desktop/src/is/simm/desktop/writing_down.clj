(ns is.simm.desktop.writing-down
  "Turn a sound or video file of a Memory into a page beside it."
  (:require [clojure.string :as str]))

(def ^:private playable #"(?i)(.*)\.(mp3|m4a|aac|ogg|oga|opus|wav|flac|mp4|m4v|mov|webm|ogv)")

(defn page-path [path] (some-> (re-matches playable (str path)) second (str " transcript.md")))

(defn page "What is said in a file, with the time of each stretch." [path chunks]
  (str "# What is said in " (last (str/split path #"/")) "\n\n"
       "Written down by a program from `" path "`. Words can be wrong, and it does not say who speaks.\n"
       (str/join (for [{:keys [start-seconds text]} chunks :when (not (str/blank? text))
                       :let [s (long start-seconds)]]
                   (str "\n**" (quot s 60) ":" (format "%02d" (mod s 60)) "** " (str/trim text) "\n")))))

(defn write!
  "Answers the path of the page. One that exists is left as it is. Call it
   without the admission lock: a long file takes minutes. What the person may do is checked again when the page is saved.
   `transcribe` takes bytes and answers stretches of text with their start."
  [{:keys [fence transcribe-file]} invoke! {:keys [path] :as data}]
  (let [scope (select-keys data [:room :memory :generation])
        target (page-path path)
        ask #(invoke! :files (merge scope %))]
    (cond
      (not (and target transcribe-file)) {:error :invalid}
      (:document (ask {:path target})) {:path target}
      :else
      (let [{:keys [document error]} (ask {:path path :download true})]
        (if-not (:base64 document)
          {:error (or error :missing)}
          (let [{:keys [chunks error]} (transcribe-file (.decode (java.util.Base64/getDecoder) ^String (:base64 document)))]
            (cond
              error {:error error}
              (not-any? (comp not str/blank? :text) chunks) {:error :silent}
              :else
              (locking fence
                ;; Meanwhile somebody may have deleted, hidden or replaced the file.
                (let [now (ask {:path path :download true})
                      reply (if (not= (:base64 document) (get-in now [:document :base64])) {:error (or (:error now) :missing)}
                              (invoke! :save-file
                                     (merge scope {:command (str (random-uuid)) :path target :basis (:head (ask {}))
                                                   :create-only true
                                                   :base64 (.encodeToString (java.util.Base64/getEncoder)
                                                                            (.getBytes ^String (page path chunks) "UTF-8"))})))]
                  (if (:error reply) reply {:path target}))))))))))
