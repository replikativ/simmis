(ns is.simm.desktop.mail
  "A private read-only folder. The importer publishes a bounded file outside
   file Memories. Only the signed-in person's desktop can subscribe to its contents."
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

(defn- offer [db actor {:keys [id] :as source}]
  (let [{:keys [revision connected? generation]} (org/mail-connection db (parse-uuid actor) id)]
    (assoc (select-keys source [:address :folder :provider])
           :selection (str id) :generation generation :revision (some-> revision str) :connected? (boolean connected?))))

(defn settings [{:keys [mail organization]} actor]
  (when-let [sources (get-in mail [:sources actor])]
    (mapv (partial offer @organization actor) sources)))

(defn- source [mail actor selection]
  (some #(when (= selection (str (:id %))) %) (get-in mail [:sources actor])))

(defn- current [{:keys [mail organization]} actor selection]
  (some->> (source mail actor selection) (offer @organization actor)))

(defn memories
  "Project only connected offers into the owner's desktop directory. Keep
   addresses out of the file catalog consumed by Git, MCP and room agents."
  [offers]
  (for [{:keys [selection generation address folder provider connected?]} offers :when connected?]
    {:id selection :generation generation :title (str address " · " folder)
     :capabilities [:conversations :search :attachments] :provider provider
     :permission "read" :read-only? true :private? true}))

(defn snapshot-revisions [mail actor browsers]
  (let [cache @(:cache mail)]
    (into {} (for [[pane request] (take 3 (when (map? browsers) browsers))
                   :when (:conversations? request)]
               [pane (get-in cache [[actor (:memory request)] :snapshot :revision])]))))

(defn observe
  "Under the host fence. Subscribe only to the selected folder."
  [{:keys [mail] :as host} actor {:keys [memory generation] :as request} previous]
  (let [{:keys [connected? revision] :as offer} (current host actor memory)
        cache (:cache mail)
        k [actor memory]
        entry (get @cache k)
        snapshot (:snapshot entry)]
    (if-not (and connected? (true? (:conversations? request)) (pos-int? generation) (= generation (:generation offer))
                 (every? #{:memory :generation :conversations? :thread :query :revision} (keys request)))
      {:error :denied}
      (cond
        (not= revision (:connection entry))
        (do (swap! cache assoc k {:connection revision :last-read (System/currentTimeMillis)})
            ((:refresh! mail) k)
            {:error :loading})
        :else
        (do (swap! cache assoc-in [k :last-read] (System/currentTimeMillis))
            (cond
              (not (contains? entry :snapshot)) {:error :loading}
              (and snapshot (= previous (:revision snapshot))) {:unchanged? true}
              :else (page snapshot request)))))))

(defn change! [{:keys [mail organization] :as host} actor {:keys [selection revision connect]}]
  (let [prior (current host actor selection)]
    (if (and prior (boolean? connect) (= revision (:revision prior)) (not= connect (:connected? prior)))
      (do
        (org/change! organization (parse-uuid actor)
                     {:op :select-mail :command (random-uuid) :source (parse-uuid selection)
                      :connect connect :revision (some-> revision parse-uuid)})
        (swap! (:cache mail) dissoc [actor selection])
        ((:wake! mail) actor)
        {:changed true})
      {:error :stale})))

(defrecord Mailbox [sources cache wake! refresh! worker]
  java.io.Closeable
  (close [_] (.shutdownNow worker) (reset! cache {})))

(defn- offers [[actor selections]]
  (check (and (string? actor) (= actor (str (parse-uuid actor)))
              (vector? selections) (seq selections)
              (apply distinct? (map (juxt :provider :address :folder) selections))))
  [actor (mapv (fn [{:keys [address folder provider file] :as selection}]
                 (fmt/selection! selection)
                 (check (and (string? file) (.isAbsolute (java.io.File. file))))
                 (assoc selection :id (hasch/uuid [actor address folder provider file])))
               selections)])

(defn- refresh! [{:keys [fence mail] :as host} [actor selection :as k]]
  (let [{:keys [cache wake!]} mail
        active (fn []
                 (let [{:keys [connected? revision]} (current host actor selection)]
                   (when connected? revision)))
        connection (locking fence
                     (when-let [{:keys [last-read connection]} (get @cache k)]
                       (if (and (<= (- (System/currentTimeMillis) last-read) 120000)
                                (= connection (active)))
                         connection
                         (do (swap! cache dissoc k) nil))))]
    (when connection
      (let [snapshot (try (load-folder (source mail actor selection)) (catch Exception _ nil))]
        ;; Disconnect or suspension during I/O must win over publication.
        (locking fence
          (let [entry (get @cache k)]
            (when (and (= connection (:connection entry) (active))
                       (or (not (contains? entry :snapshot))
                           (not= (:revision snapshot) (get-in entry [:snapshot :revision]))))
              (swap! cache assoc-in [k :snapshot] snapshot)
              (wake! actor))))))))

(defn service [host config wake!]
  (let [sources (into {} (map offers) config)
        cache (atom {})
        worker (Executors/newSingleThreadScheduledExecutor)
        refresh (partial refresh! (assoc host :mail {:sources sources :cache cache :wake! wake!}))]
    (when (seq sources)
      (.scheduleWithFixedDelay worker ^Runnable #(run! refresh (keys @cache)) 30 30 TimeUnit/SECONDS))
    (->Mailbox sources cache wake! #(.execute worker ^Runnable (partial refresh %)) worker)))
