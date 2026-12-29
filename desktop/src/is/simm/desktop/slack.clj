(ns is.simm.desktop.slack
  "One reviewed, temporary window on an operator-designated public channel."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.bot-token :as bot-token]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [jsonista.core :as json])
  (:import [java.net HttpURLConnection URI]
           [java.util.concurrent ExecutorService]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Slack unavailable" {}))))

(defn- request [token method]
  (let [^HttpURLConnection conn (.openConnection (.toURL (URI. (str "https://slack.com/api/" method))))]
    (try
      (doto conn
        (.setInstanceFollowRedirects false)
        (.setUseCaches false)
        (.setConnectTimeout 5000)
        (.setReadTimeout 8000)
        (.setRequestMethod (if (= "auth.test" method) "POST" "GET"))
        (.setRequestProperty "Authorization" (str "Bearer " token)))
      (check (= 200 (.getResponseCode conn)))
      (with-open [in (.getInputStream conn)]
        (let [data (.readNBytes in 1048577)]
          (check (<= (alength data) 1048576))
          (json/read-value data json/keyword-keys-object-mapper)))
      (finally (.disconnect conn)))))

(defn- ready [reason]
  {:phase :ready :reason reason :version (str (random-uuid))})

(defn configuration [reviewers {:keys [workspace channel room token-file] :as config}]
  (when config
    (when-not (and (= 1 (count reviewers)) (= #{:workspace :channel :room :token-file} (set (keys config)))
                   (string? room) (parse-uuid room)
                   (string? workspace) (re-matches #"T[A-Z0-9]{2,30}" workspace)
                   (string? channel) (re-matches #"C[A-Z0-9]{2,30}" channel)
                   (string? token-file) (.isAbsolute (io/file token-file)))
      (throw (ex-info "SIMMIS_SLACK needs a paired owner, room UUID, workspace and channel IDs and absolute token-file" {})))
    (assoc config :room (parse-uuid room) :owner (parse-uuid (ffirst reviewers))
           :handle (str workspace " / " channel) :provider "Slack" :live? true
           :request request :freshness-ms 90000 :state (atom (ready nil)) :next-read (atom 0) :now #(System/currentTimeMillis))))

(defn- reader [{:keys [token-file request]}]
  (let [token (bot-token/read-token token-file)]
    (check (and token (re-matches #"xoxb-[a-zA-Z0-9-]{12,500}" token)))
    (fn [method]
      (let [response (request token method)]
        (check (true? (:ok response)))
        response))))

(defn- identify [{:keys [channel workspace]} fetch]
  (let [{:keys [team_id bot_id]} (fetch "auth.test")]
    (check (and (= workspace team_id) (string? bot_id) (re-matches #"B[A-Z0-9]+" bot_id)))
    (let [c (:channel (fetch (str "conversations.info?channel=" channel)))]
      (check (and (= channel (:id c)) (true? (:is_channel c)) (true? (:is_member c))
                  (every? #(false? (get c %)) [:is_private :is_archived :is_shared])
                  (= workspace (:context_team_id c))
                  (not-any? c [:is_im :is_mpim :is_ext_shared :is_org_shared :is_pending_ext_shared :is_frozen])
                  (every? #(empty? (get c %)) [:pending_shared :pending_connected_team_ids :connected_team_ids])
                  (every? #(= workspace %) (concat (:shared_team_ids c) (:internal_team_ids c)))
                  (string? (:name c)) (re-matches #"[a-z0-9_-]{1,80}" (:name c))))
      {:title (str "#" (:name c)) :bot bot_id})))

(defn- end! [{:keys [external notify!] :as host} reason]
  (source/withdraw! host reason)
  (reset! (:state external) (ready reason))
  (notify!))

(defn change! [{:keys [external organization fence notify!] :as host} actor {:keys [action path] :as data} active?]
  (let [{:keys [owner room state now]} external
        allowed? #(and (= actor (str owner)) (active?) (= #{:action :path} (set (keys data)))
                       (= path {:room (str room) :version (:version @state)}))
        audience #(when (and (allowed?) (= :ready (:phase @state)))
                    (try (org/room-audience @organization owner room)
                         (catch clojure.lang.ExceptionInfo _ nil)))]
    (case action
      :pair
      (if-let [basis (locking fence (audience))]
        (let [match (try (identify external (reader external)) (catch Exception _ nil))]
          (locking fence
            (cond
              (not= basis (audience)) {:error :denied}
              (nil? match) {:error :unavailable}
              :else (let [start (now)]
                      (reset! state (assoc match :phase :matched :version (str (random-uuid))
                                           :audience basis :active? active? :until (+ start 120000)
                                           :expires (+ start 1800000)))
                      (notify!)
                      {:changed true :room (str room)}))))
        {:error :denied})
      :cancel (locking fence
                (if (and (allowed?) (= :matched (:phase @state)))
                  (do (end! host :ended) {:changed true})
                  {:error :denied}))
      {:error :denied})))

(defn- message [{:keys [workspace channel]} cutoff {:keys [type user text ts thread_ts edited] :as row}]
  (when (and (= type "message") (not-any? row [:subtype :bot_id :app_id :hidden])
             (empty? (:files row))
             (or (nil? thread_ts) (= ts thread_ts))
             (string? user) (re-matches #"[UW][A-Z0-9]+" user)
             (string? ts) (re-matches #"[0-9]{10}\.[0-9]{6}" ts)
             (string? text) (<= (count text) 4096) (not (str/blank? text)))
    (let [time (parse-long (str (subs ts 0 10) (subs ts 11 14)))]
      (when (> time cutoff)
        {:id (str (hasch/uuid [workspace channel ts])) :time time :author user :text text :edited? (some? edited)}))))

(defn- refresh! [{:keys [external fence notify!] :as host} binding]
  (let [{:keys [now channel owner state next-read freshness-ms stopping]} external
        current? #(and (not @stopping) (= (:path binding) (:path @state)) (source/admitted host owner))
        identity (select-keys binding [:title :bot])
        read! (reader external)
        fetch (fn [method]
                (locking fence (check (current?)))
                (read! method))]
    (check (= identity (identify external fetch)))
    (let [start (now)
          cutoff (- start 86400000)]
      (reset! next-read (+ start 65000))
      (let [rows (:messages (fetch (str "conversations.history?channel=" channel "&limit=15&oldest=" (quot cutoff 1000))))]
        (check (and (vector? rows) (<= (count rows) 15) (= identity (identify external fetch))))
        (locking fence
          (check (and (current?) (< (now) (+ start freshness-ms))))
          (swap! state assoc :rows (into [] (keep (partial message external cutoff)) (reverse rows))
                 :fresh-until (+ start freshness-ms))
          (notify!))))))

(defn- tick! [{:keys [external fence] :as host} ^ExecutorService executor busy]
  ;; Withdrawal must invalidate every reader even if a provider call stalls.
  (locking fence
    (let [{:keys [now owner state next-read]} external
          binding @state]
      (case (:phase binding)
        :matched (when-not (source/current? host binding) (end! host :ended))
        :bound
        (cond
          (not (source/admitted host owner)) (end! host :ended)
          (and (>= (now) @next-read) (compare-and-set! busy false true))
          (.submit executor ^Runnable
                   (fn []
                     (try (refresh! host binding)
                          (catch Exception _
                            (locking fence
                              (when (= (:path binding) (:path @state)) (end! host :failed))))
                          (finally (reset! busy false))))))
        nil))))

(defn settings [{:keys [external organization]} actor]
  (let [{:keys [owner room state handle]} external
        {:keys [phase version reason]} @state]
    (when (and (= actor (str owner))
               (try (org/room-audience @organization owner room)
                    (catch clojure.lang.ExceptionInfo _ nil)))
      {:provider "Slack" :room (str room) :handle handle :phase phase :version version :reason reason})))

(defn start! [host ^ExecutorService executor _]
  (let [stop (atom false)
        busy (atom false)
        host (assoc-in host [:external :stopping] stop)]
    (.submit executor ^Runnable
             (fn []
               (try (while (not @stop)
                      (Thread/sleep 500)
                      (tick! host executor busy))
                    (catch InterruptedException _ nil)
                    (finally (source/withdraw! host)))))
    host))
