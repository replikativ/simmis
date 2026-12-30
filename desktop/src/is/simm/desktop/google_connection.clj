(ns is.simm.desktop.google-connection
  "Google adapter. Temporary Gmail checks and durable account permissions
   have separate clients, callbacks and lifetimes."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.google-calendar :as calendar]
            [is.simm.desktop.drive-import :as drive]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.mail-format :as fmt :refer [check]]
            [is.simm.desktop.trusted-review :as review]
            [is.simm.desktop.organization :as org]
            [jsonista.core :as json])
  (:import [java.net HttpURLConnection URI URLDecoder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest SecureRandom]
           [java.util Base64]
           [java.util.concurrent ScheduledExecutorService TimeUnit]))

(def ^:private scopes ["openid" "email" "https://www.googleapis.com/auth/gmail.readonly"])

(defn- form [params]
  (str/join "&" (for [[k v] params] (str (name k) "=" (google/encode v)))))

(defn- check-exchange! [status refresh? error-stream]
  (when (and refresh? (= 400 status) error-stream)
    (with-open [in ^java.io.InputStream error-stream]
      (let [body (.readNBytes in 16385)]
        (when (and (<= (alength body) 16384)
                   (= "invalid_grant" (:error (json/read-value body json/keyword-keys-object-mapper))))
          (throw (ex-info "Google authorization ended" {:reason :invalid-grant}))))))
  (check (= 200 status)))

(defn- exchange! [params]
  (let [^HttpURLConnection conn (.openConnection (.toURL (URI. "https://oauth2.googleapis.com/token")))
        bytes (.getBytes ^String (form params) StandardCharsets/UTF_8)]
    (try
      (doto conn
        (.setInstanceFollowRedirects false)
        (.setUseCaches false)
        (.setConnectTimeout 10000)
        (.setReadTimeout 10000)
        (.setRequestMethod "POST")
        (.setRequestProperty "Content-Type" "application/x-www-form-urlencoded")
        (.setDoOutput true)
        (.setFixedLengthStreamingMode (alength bytes)))
      (with-open [out (.getOutputStream conn)] (.write out bytes))
      (check-exchange! (.getResponseCode conn) (= "refresh_token" (:grant_type params)) (.getErrorStream conn))
      (with-open [in (.getInputStream conn)]
        (let [body (.readNBytes in 16385)]
          (check (<= (alength body) 16384))
          (json/read-value body json/keyword-keys-object-mapper)))
      (finally (.disconnect conn)))))

(defn configuration [origin file]
  (when file
    (let [{:keys [client-id client-secret] :as config}
          (try (edn/read-string (slurp (io/file file))) (catch Exception _ nil))]
      (when-not (and origin (map? config) (= #{:client-id :client-secret} (set (keys config)))
                     (every? #(and (string? %) (not (str/blank? %))) [client-id client-secret]))
        (throw (ex-info "Gmail requires SIMMIS_URL and an OAuth client file" {})))
      {:client-id client-id :exchange! #(exchange! (assoc % :client_secret client-secret))
       :reader google/gmail-token-reader :now #(System/currentTimeMillis)
       :refresh! (requiring-resolve 'is.simm.desktop.mail-import/refresh-gmail!)
       :verify! (requiring-resolve 'is.simm.desktop.mail-import/verify-gmail)})))

(defn- base64 [^bytes bytes]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes))

(defn- pkce []
  (let [bytes (byte-array 32)]
    (.nextBytes (SecureRandom.) bytes)
    (base64 bytes)))

(defn- authorize [client-id redirect state verifier required access]
  (str "https://accounts.google.com/o/oauth2/v2/auth?"
       (form {:client_id client-id :redirect_uri redirect :response_type "code"
              :scope (str/join " " required) :access_type access :include_granted_scopes "false"
              :prompt "select_account consent" :state state :code_challenge_method "S256"
              :code_challenge (base64 (.digest (MessageDigest/getInstance "SHA-256")
                                               (.getBytes ^String verifier StandardCharsets/US_ASCII)))})))

(defn- parameters [query]
  (check (and (string? query) (<= (count query) 8192)))
  (reduce (fn [m field]
            (let [[k v] (map #(URLDecoder/decode ^String % StandardCharsets/UTF_8)
                             (str/split field #"=" 2))]
              (check (and v (not (contains? m k))))
              (assoc m k v)))
          {} (str/split query #"&")))

(defn- checked-token [required {:keys [access_token expires_in scope token_type refresh_token]}]
  ;; Use the exchange response, never scopes supplied in a browser redirect.
  (check (and (= "Bearer" token_type) (nil? refresh_token)
              (string? access_token) (re-matches #"[!-~]+" access_token)
              (pos-int? expires_in) (string? scope)))
  (when-not (= (set required) (into #{} (replace {"https://www.googleapis.com/auth/userinfo.email" "email"})
                                     (str/split scope #" +")))
    (throw (ex-info "Unexpected Google permission" {:reason :scope-changed})))
  [access_token (* 1000 (min 900 expires_in))])

(defn standing-token
  "Operator provisioned offline credential. Never promote the online browser grant."
  [file required allowed?]
  (let [{:keys [client-id client-secret refresh-token] :as data} (private/credential file)]
    (check (and (= #{:client-id :client-secret :refresh-token} (set (keys data)))
                (every? #(and (string? %) (not (str/blank? %))) (vals data))
                (allowed?)))
    (first (checked-token required (exchange! {:client_id client-id :client_secret client-secret
                                               :refresh_token refresh-token :grant_type "refresh_token"})))))

(defn standing-reader [file allowed?]
  (let [fetch (google/gmail-token-reader (standing-token file scopes allowed?))]
    (fn [& args] (check (allowed?)) (apply fetch args))))

(defn service
  "All state changes and grant lookups hold the host fence. Only the
   pinned transport and copy processing run outside it. One attempt per
   person, one independent grant per selected Memory."
  [{:keys [mail fence organization reviewers origin]}
   {:keys [client-id exchange! reader now verify! refresh!]}]
  (let [entries (atom {})
        redirect (str origin "/google/callback")
        deadlines ^ScheduledExecutorService (:deadlines mail)]
    (letfn [(remove! [[actor folder :as key]]
              (when-let [{:keys [close! grant]} (get @entries key)]
                (swap! entries dissoc key)
                (swap! (:withdrawals mail) dissoc close!)
                (when grant (mail/withdraw! mail actor (str folder)))
                ((:wake! mail) actor)))
            (lookup [[actor folder :as key]]
              (when-let [{:keys [live? until connection] :as entry} (get @entries key)]
                (if (and (< (now) until) (live?)
                         (= connection (org/mail-connection @organization (parse-uuid actor) folder)))
                  entry
                  (do (remove! key) nil))))
            (current [owner folder]
              (locking fence (:grant (lookup [(str owner) folder]))))
            (sweep! []
              (locking fence (run! lookup (keys @entries))))
            (change! [actor live? {:keys [selection revision action] :as data}]
              (let [folder (when (string? selection) (parse-uuid selection))
                    key [actor folder]
                    source (some #(when (= folder (:id %)) %) (get-in mail [:sources actor]))
                    connection (when folder (org/mail-connection @organization (parse-uuid actor) folder))
                    prior (lookup key)]
                (check (and (= #{:selection :revision :action} (set (keys data)))
                            (contains? reviewers actor) (= "gmail" (:provider source))
                            (:connected? connection) (= revision (str (:revision connection)))))
                (case action
                  :remove (do (remove! key) {:changed true})
                  :connect
                  (let [state (str (random-uuid))
                        cookie (str (random-uuid))
                        verifier (pkce)
                        close! #(remove! key)]
                    (check (nil? (:grant prior)))
                    (doseq [[[who _ :as k] entry] @entries :when (and (= actor who) (not (:grant entry)))]
                      (remove! k))
                    (swap! entries assoc key {:state state :cookie cookie :verifier verifier :close! close!
                                              :live? live? :until (+ (now) 300000) :connection connection
                                              :source (select-keys source [:address :provider :folder :account :google-account :window])})
                    (swap! (:withdrawals mail) assoc close! [actor (str folder)])
                    ((:wake! mail) actor)
                    {:url (authorize client-id redirect state verifier scopes "online") :cookie cookie}))))
            (claim! [cookie state]
              (locking fence
                (when (and (seq cookie) (seq state))
                  (when-let [key (some (fn [[k e]] (when (and (= cookie (:cookie e)) (= state (:state e))) k))
                                       @entries)]
                    (when-let [attempt (lookup key)]
                      (swap! entries update key dissoc :cookie :verifier)
                      [key attempt])))))
            (finish! [cookie query]
              (try
                (let [{:strs [code state error iss]} (parameters query)
                      [key {:keys [verifier source]}] (claim! cookie state)
                      pending? #(= state (:state (lookup key)))
                      start (now)]
                  (check key)
                  (try
                    (check (and (not error) (seq code) (or (nil? iss) (= iss "https://accounts.google.com"))))
                    (let [[token lifetime] (checked-token scopes (exchange! {:client_id client-id :redirect_uri redirect
                                                                  :grant_type "authorization_code" :code code
                                                                  :code_verifier verifier}))
                          until (+ start lifetime)
                          fetch (reader token)
                          valid? #(and (pending?) (< (now) until))
                          account (google/gmail-account
                                   (fn [& args] (locking fence (check (valid?))) (apply fetch args))
                                   (:address source))]
                      (locking fence
                        (check (and (valid?) (= account (:google-account source))))
                        (swap! entries update key
                               #(-> % (dissoc :state)
                                    (assoc :until until :fetch fetch
                                           :grant {:revision (random-uuid) :google-account account
                                                   :permissions #{:gmail-read :mailbox-history}
                                                   :max-age-ms 60000 :expires-at until :purge-by until})))
                        ((:wake! mail) (first key))
                        true))
                    (finally (locking fence (when (pending?) (remove! key))))))
                (catch Exception _ false)))
            (requests [revision allowed? source refresh?]
              (let [key (some (fn [[k e]] (when (= revision (get-in e [:grant :revision])) k)) @entries)
                    matching? #(= revision (get-in @entries [key :grant :revision]))]
                (fn [& args]
                  (let [fetch (locking fence
                                (check (and (allowed?) (matching?)))
                                (let [entry (lookup key)]
                                  (check (= source (cond-> (:source entry) (not refresh?) (dissoc :window))))
                                  (:fetch entry)))]
                    (try (apply fetch args)
                         (catch Exception e
                           ;; A missing message, interrupted read or history gap
                           ;; closes that verifier. Only a rejected grant retires
                           ;; other selections sharing the same credential.
                           (when (= :grant-denied (:reason (ex-data e)))
                             (locking fence (when (matching?) (remove! key))))
                           (throw e)))))))
            (verify [revision allowed? source ids cursor]
              (verify! (requests revision allowed? source false) allowed? source ids cursor))
            (refresh [revision allowed? source file commit!]
              (refresh! (requests revision allowed? source true) source file commit!))]
      (.scheduleWithFixedDelay deadlines ^Runnable sweep! 1 1 TimeUnit/SECONDS)
      {:now now :current current :verify! verify :refresh! (when refresh! refresh)
       :change! change! :finish! finish! :sweep! sweep!
       :status (fn [actor folder]
                 (when (contains? reviewers actor)
                   (let [{:keys [grant state]} (lookup [actor folder])]
                     (cond grant {:until (:expires-at grant)} state {:pending true} :else {}))))})))

(defn refresh!
  "Review one replacement of a host-selected private copy. Fetch and stage
   outside the fence. Recheck authority at each request and at publication."
  [{:keys [mail gmail-connector] :as host} actor active? {:keys [selection revision] :as data}]
  (let [{:keys [current now] update-copy! :refresh!} gmail-connector
        offer (some #(when (= selection (str (:id %))) %) (get-in mail [:sources actor]))
        source (select-keys offer [:provider :address :folder :account :google-account :window])
        prepare (fn []
                  (when (and update-copy! (:refresh offer) (active?)
                             (= #{:selection :revision} (set (keys data))))
                    (let [grant (current actor (:id offer))
                          connection (org/mail-connection @(:organization host) (parse-uuid actor) (:id offer))]
                      (when (and grant (= revision (str (:revision connection))))
                        {:grant (:revision grant)
                         :display {:action "gmail-refresh-v1" :source (dissoc source :google-account)
                                   :limit (fmt/window source) :storage "private-plaintext-file"}}))))
        plan (review/decide! host actor prepare identity)]
    (if (:error plan)
      plan
      (let [until (+ (now) 120000)
            live? #(and (< (now) until) (active?))]
        (try
          (update-copy! (:grant plan) live? source (:file offer)
                        (partial mail/publish-copy! host actor selection source
                                 #(and (live?) (= plan (prepare)))))
          (catch Exception _ {:error :unavailable}))))))

(defn mail-target [actor {:keys [address google-account]} permission]
  {:person actor :provider :google :permission permission :address address :subject google-account})

(def ^:private permissions
  {:mail-read     ["Read Gmail, including mailbox history" "gmail.readonly"]
   :mail-send     ["Send email through Gmail" "gmail.send"]
   :calendar-read ["Read events on accessible calendars" "calendar.events.readonly"]
   :drive-read    ["Read and download accessible Drive files" "drive.readonly"]})

(defn- account-description [{:keys [person permission client-id client-secret] :as config}]
  (check (and (= #{:person :permission :client-id :client-secret} (set (keys config)))
              (contains? permissions permission)
              (string? person) (= person (str (parse-uuid person)))
              (every? #(and (string? %) (not (str/blank? %))) [client-id client-secret])))
  {:person person :provider :google :label "Google" :permission permission
   :description (first (get permissions permission))})

(defn- account-offer [{:keys [address permission client-id client-secret] :as config}]
  (let [details (account-description (dissoc config :address))
        scope (second (get permissions permission))
        required ["openid" "email" (str "https://www.googleapis.com/auth/" scope)]
        exchange #(exchange! (assoc % :client_id client-id :client_secret client-secret))
        verify (fn [response valid?]
                 (let [[token] (checked-token required response)
                       request (google/gmail-token-reader token)
                       fetch (fn [& args] (check (valid?)) (apply request args))
                       subject (if (= permission :mail-read)
                                 (google/gmail-account fetch address)
                                 (google/identity-key fetch address))]
                   (when (#{:drive-read :calendar-read} permission)
                     (check (valid?))
                     (google/workspace-check! token permission))
                   {:subject subject
                    :transport (case permission
                                 :drive-read (drive/transport token valid?)
                                 :calendar-read (calendar/transport token valid?)
                                 :mail-read fetch
                                 :mail-send (fn [thread message]
                                              ((requiring-resolve 'is.simm.desktop.mail-send/gmail!) token thread message))
                                 nil)}))]
    (check (and (string? address) (re-matches #"[^\s@]+@[^\s@]+" address)))
    (assoc details :address address :binding [client-id required]
           :accepts-calendar? (when (= permission :calendar-read) calendar/team-calendar?)
           :begin (fn [redirect state]
                    (let [verifier (pkce)]
                      {:url (authorize client-id redirect state verifier required "offline") :challenge verifier}))
           :callback-state #(get (parameters %) "state")
           :complete! (fn [redirect expected verifier query valid?]
                        (let [{:strs [code state error iss]} (parameters query)]
                          (check (and (= expected state) (not error) (seq code)
                                      (or (nil? iss) (= iss "https://accounts.google.com")) (valid?)))
                          (let [{:keys [refresh_token] :as response}
                                (exchange {:redirect_uri redirect :grant_type "authorization_code"
                                           :code code :code_verifier verifier})]
                            (check (and (string? refresh_token) (re-matches #"[!-~]+" refresh_token)))
                            {:subject (:subject (verify (dissoc response :refresh_token) valid?))
                             :credential refresh_token})))
           :open! (fn [credential valid?]
                    (check (valid?))
                    (try
                      (let [{:keys [refresh_token] :as reply}
                            (exchange {:refresh_token credential :grant_type "refresh_token"})]
                        (when (contains? reply :refresh_token)
                          (check (and (string? refresh_token) (re-matches #"[!-~]+" refresh_token))))
                        (cond-> (verify (dissoc reply :refresh_token) valid?)
                          refresh_token (assoc :credential refresh_token)))
                      (catch clojure.lang.ExceptionInfo e
                        (if (#{:identity :scope-changed :invalid-grant} (:reason (ex-data e)))
                          {:retired? true}
                          (throw e))))))))

(defn- configured-offer [config]
  (if (= :drive-read (:permission config))
    (assoc (account-description config)
           :accepts-import? drive/accepts?
           :for-address #(assoc (account-offer (assoc config :address %)) :picker? true))
    (account-offer config)))

(defn client [{:keys [permission client-id client-secret] :as config}]
  (check (and (= #{:permission :client-id :client-secret} (set (keys config)))
              (contains? permissions permission)
              (every? #(and (string? %) (not (str/blank? %))) [client-id client-secret])))
  {:provider :google :permission permission
   :for-person
   (fn [person]
     (let [settings (assoc config :person person)]
       (if (= permission :drive-read)
         (configured-offer settings)
         (assoc (account-description settings)
                :accepts-calendar? (when (= permission :calendar-read) calendar/team-calendar?)
                :for-address #(account-offer (assoc settings :address %))))))})
