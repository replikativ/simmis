(ns is.simm.desktop.mail
  "A private read-only folder. The importer publishes a bounded file outside
   Memories. Only the signed-in person's desktop can subscribe to its contents."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.mail-format :as fmt :refer [check text? max-bytes]]
            [jsonista.core :as json])
  (:import [java.nio.file Files Path]
           [java.util.concurrent Executors TimeUnit]))

(defn load-folder [{:keys [file] :as selection}]
  (with-open [in (Files/newInputStream (Path/of ^String file (make-array String 0))
                                       (make-array java.nio.file.OpenOption 0))]
    (let [bytes (.readNBytes in (inc max-bytes))
          _ (check (<= (alength bytes) max-bytes))
          {:keys [observed partial] :as snapshot} (json/read-value bytes json/keyword-keys-object-mapper)
          rows (fmt/validate selection snapshot)]
      {:revision (str (hasch/uuid bytes)) :observed observed :partial? (true? partial)
       :threads (->> rows (group-by :thread) vals
                     (map #(vec (sort-by (juxt :date :id) %)))
                     (sort-by (comp :date peek) >) vec)})))

(defn- page [{:keys [threads revision] :as snapshot} {:keys [thread query] :as request}]
  (cond
    (nil? snapshot) {:error :unavailable}
    (not (and (or (nil? thread) (text? thread 160)) (text? (or query "") 128))) {:error :invalid}
    (and thread (not= revision (:revision request))) {:error :changed}
    :else
    (let [needle (str/lower-case (str/trim (or query "")))
          matches? (fn [m] (some #(str/includes? (str/lower-case (m %)) needle) [:subject :from :to :text]))
          selected (when thread (some #(when (= thread (:thread (peek %))) %) threads))]
      (cond-> (select-keys snapshot [:observed :partial? :revision])
        (and thread (nil? selected)) (assoc :error :changed)
        selected (assoc :messages selected)
        (nil? thread)
        (assoc :rows (vec (for [ms threads :when (or (empty? needle) (some matches? ms))
                                :let [last-message (peek ms)]]
                            (assoc (select-keys last-message [:thread :subject :from :date])
                                   :count (count ms)
                                   :excerpt (subs (:text last-message) 0 (min 120 (count (:text last-message))))
                                   :attached? (boolean (some (comp seq :attachments) ms))))))))))

(defn settings [{:keys [mail organization]} actor]
  (when-let [source (get-in mail [:sources actor])]
    (let [{:keys [revision] :as conn} (org/mail-connection @organization (parse-uuid actor))]
      (assoc (select-keys source [:address :folder :provider])
             :selection (str (:id source)) :revision (some-> revision str)
             :connected? (= (:id source) (:source conn))))))

(defn observe
  "Called under the host fence. Only an open Mail tab keeps a folder in memory."
  [{:keys [mail] :as host} actor request previous]
  (let [{:keys [connected? revision]} (settings host actor)
        cache (:cache mail)
        entry (get @cache actor)
        snapshot (:snapshot entry)]
    (when connected?
      (cond
        (not= revision (:connection request)) {:error :changed}
        (not= revision (:connection entry))
        (do (swap! cache assoc actor {:connection revision :last-read (System/currentTimeMillis)})
            ((:refresh! mail) actor)
            {:error :loading})
        :else
        (do (swap! cache assoc-in [actor :last-read] (System/currentTimeMillis))
            (cond
              (not (contains? entry :snapshot)) {:error :loading}
              (and snapshot (= previous (:revision snapshot))) {:unchanged? true}
              :else (page snapshot request)))))))

(defn change! [{:keys [mail organization] :as host} actor {:keys [selection revision connect]}]
  (let [current (settings host actor)]
    (if (and current (boolean? connect) (= selection (:selection current)) (= revision (:revision current))
             (not= connect (:connected? current)))
      (do
        (org/change! organization (parse-uuid actor)
                     {:op :select-mail :command (random-uuid)
                      :source (when connect (parse-uuid selection)) :revision (some-> revision parse-uuid)})
        (swap! (:cache mail) dissoc actor)
        ((:wake! mail) actor)
        {:changed true})
      {:error :stale})))

(defrecord Mailbox [sources cache wake! refresh! worker]
  java.io.Closeable
  (close [_] (.shutdownNow worker) (reset! cache {})))

(defn- source [[actor {:keys [address folder provider file] :as selection}]]
  (fmt/selection! selection)
  (check (and (string? actor) (= actor (str (parse-uuid actor)))
              (string? file) (.isAbsolute (java.io.File. file))))
  [actor (assoc selection :id (hasch/uuid [actor address folder provider file]))])

(defn- refresh! [{:keys [fence mail] :as host} actor]
  (let [{:keys [cache sources wake!]} mail
        connection (locking fence
                     (when-let [{:keys [last-read connection]} (get @cache actor)]
                       (if (and (<= (- (System/currentTimeMillis) last-read) 120000)
                                (= connection (:revision (settings host actor))))
                         connection
                         (do (swap! cache dissoc actor) nil))))]
    (when connection
      (let [snapshot (try (load-folder (sources actor)) (catch Exception _ nil))]
        ;; Disconnect or suspension during I/O must win over publication.
        (locking fence
          (let [entry (get @cache actor)]
            (when (and (= connection (:connection entry) (:revision (settings host actor)))
                       (or (not (contains? entry :snapshot))
                           (not= (:revision snapshot) (get-in entry [:snapshot :revision]))))
              (swap! cache assoc-in [actor :snapshot] snapshot)
              (wake! actor))))))))

(defn service [host config wake!]
  (let [sources (into {} (map source) config)
        cache (atom {})
        worker (Executors/newSingleThreadScheduledExecutor)
        refresh (partial refresh! (assoc host :mail {:sources sources :cache cache :wake! wake!}))]
    (when (seq sources)
      (.scheduleWithFixedDelay worker ^Runnable #(run! refresh (keys @cache)) 30 30 TimeUnit/SECONDS))
    (->Mailbox sources cache wake! #(.execute worker ^Runnable (partial refresh %)) worker)))
