(ns is.simm.desktop.mail-format
  "The only data that can cross from an offline mail copy to the desktop."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]))

(def max-bytes (* 4 1024 1024))
(def max-messages 50)
(def max-private-window 200)
(def max-attachment (* 512 1024))

(defn check [ok]
  (when-not ok (throw (ex-info "Invalid mail selection" {:reason :invalid}))))

(defn text? [s n] (and (string? s) (<= (count s) n)))

(defn window [source]
  (let [n (get source :window max-messages)]
    (check (and (pos-int? n) (<= max-messages n max-private-window)))
    n))

(defn selection! [{:keys [address folder provider account google-account] :as source}]
  (window source)
  ;; A missing label must never turn a folder request into a mailbox request.
  (check (and (text? address 254) (seq address)
              (if (= "gmail" provider)
                (and (string? google-account) (seq google-account)
                     (= google-account (str (parse-uuid google-account))))
                (not (contains? source :google-account)))
              (if (contains? source :account)
                (and (true? account) (= "gmail" provider) (not (contains? source :folder)))
                (and (#{"gmail" "briefkasten"} provider) (text? folder 255) (seq folder))))))

(defn- attachment [{:keys [name data]}]
  (check (and (text? name 200) (or (nil? data) (string? data))))
  {:name name :data data})

(defn text-message
  "Bound visible text without reading or decoding any attachment."
  [{:keys [id thread subject from to date text] :as m}]
  (check (and (text? id 160) (seq id) (text? thread 160) (seq thread)
              (text? subject 512) (text? from 512) (text? to 1024)
              (nat-int? date) (text? text 32768)))
  (assoc (select-keys m [:id :thread :subject :from :to :date :text])
         :partial? (true? (:partial m))))

(defn- message [{:keys [attachments] :as m}]
  (check (and (vector? attachments) (<= (count attachments) 32)))
  (let [row (text-message m)
        files (mapv attachment attachments)
        sizes (for [{:keys [data]} files :when data]
                (alength (.decode (java.util.Base64/getDecoder) ^String data)))]
    (check (<= (reduce + 0 sizes) max-attachment))
    (assoc row :attachments files)))

(defn validate [selection {:keys [messages observed] :as snapshot}]
  (selection! selection)
  (let [fields [:address :folder :provider :account :google-account]]
    (check (and (= (select-keys selection fields) (select-keys snapshot fields))
                (pos-int? observed) (vector? messages) (<= (count messages) (window selection))
                (= (count messages) (count (set (map :id messages))))))
    (mapv message messages)))

(defn read-copy
  "Bound the read before parsing. Return only the fields the reader can use."
  [{:keys [file] :as selection}]
  (with-open [in (io/input-stream (io/file file))]
    (let [bytes (.readNBytes in (inc max-bytes))
          _ (check (<= (alength bytes) max-bytes))
          snapshot (json/read-value bytes json/keyword-keys-object-mapper)]
      {:messages (validate selection snapshot)
       :observed (:observed snapshot)
       :history-id (:history-id snapshot)
       :partial? (true? (:partial snapshot))})))
