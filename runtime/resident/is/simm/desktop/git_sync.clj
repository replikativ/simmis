(ns is.simm.desktop.git-sync
  "Configured remotes and public GitHub imports share a worker. The room admission monitor
   orders changes of authority, review decisions and local publication."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.git.http :as http]
            [geschichte.git.push :as push]
            [is.simm.desktop.comparison :as comparison]
            [is.simm.desktop.git-exchange :as exchange]
            [is.simm.desktop.files :as files])
  (:import [java.net URI]
           [java.util.concurrent Executors ExecutorService]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- send-request [request]
  (http/send-http (assoc request :timeout-ms 30000 :http-body-idle-timeout-ms 15000)))

(defn destination [getenv {:keys [url branch authorization-env push?] :as config}]
  (let [uri (try (URI. url) (catch Exception _ (check false :invalid)))
        ref (str "refs/heads/" branch)]
    (check (and (every? #{:url :branch :authorization-env :push?} (keys config))
                (= "https" (.getScheme uri)) (.getHost uri)
                (not-any? some? [(.getUserInfo uri) (.getQuery uri) (.getFragment uri)])
                (string? branch) (push/ref? ref)
                (or (nil? push?) (boolean? push?))
                (or (nil? authorization-env)
                    (re-matches #"SIMMIS_GIT_AUTH_[A-Z0-9_]+" authorization-env))) :invalid)
    {:url url :ref ref :push? (true? push?)
     :send (fn [request]
             (let [auth (when authorization-env (getenv authorization-env))]
               (when authorization-env (check (not (str/blank? auth)) :unavailable))
               (send-request (cond-> request auth (assoc-in [:headers "Authorization"] auth)))))}))

(defn- public-source [repository branch]
  ;; Construct the entire destination here. A public import never uses a
  ;; configured transport, including one for the same GitHub account.
  (let [[_ owner repo] (when (string? repository)
                         (re-matches #"https://github[.]com/([a-zA-Z0-9-]{1,39})/([a-zA-Z0-9_.-]{1,100}?)(?:[.]git)?/?"
                                     (str/trim repository)))
        ref (if branch (str "refs/heads/" branch) "HEAD")]
    (check (and owner (not (#{"." ".."} repo))
                (or (nil? branch) (and (string? branch) (push/ref? ref)))) :invalid)
    {:github? true :url (str "https://github.com/" owner "/" repo ".git") :ref ref :push? false}))

(defn configured []
  (when-let [path (System/getenv "SIMMIS_GIT_REMOTES")]
    (let [entries (edn/read-string (slurp path))]
      (check (and (map? entries) (every? string? (keys entries))) :invalid)
      (update-vals entries #(destination (fn [k] (System/getenv k)) %)))))

(defn with-service [remotes f]
  (with-open [executor (Executors/newSingleThreadExecutor)]
    (let [service {:remotes remotes :executor executor :jobs (atom {}) :closed? (atom false)}]
      (try (f service)
           (finally (reset! (:closed? service) true))))))

(defn- tracked [live]
  ;; Reload only the reviewed public address. Never inherit operator credentials
  ;; or write access, even if the host configuration changed on restart.
  (when-let [{:keys [url ref] :as saved} (exchange/connection live)]
    (check (push/ref? ref) :invalid)
    (let [source (public-source url (subs ref 11))]
      (check (= url (:url source)) :invalid)
      (assoc saved :push? false :send send-request))))

(defn view [{:keys [jobs remotes]} memory authority path live]
  (let [job (when jobs (get @jobs memory))
        visible (when (= authority (:authority job)) job)
        remote (or (tracked live) (get remotes memory) (when (:result visible) (:source visible)))]
    (when remote
      (let [result (:result visible)
            note (when path (some #(when (= path (:path %)) %) (:changes result)))]
        (cond-> (merge (select-keys remote [:url :ref :push? :github? :keep :connection :last-tip]) {:status :idle}
                       (select-keys result [:status :direction :basis :tip :old :revision :reason :review :new :ref]))
          (:changes result) (assoc :changes (mapv #(dissoc % :before :after) (:changes result)))
          (and note (contains? note :before))
          (assoc :detail (assoc note :comparison (comparison/project note))))))))

(defn- perform! [live remote request verify! lock]
  (let [fence! (fn [checkpoint publish!]
                 (locking lock
                   (verify!)
                   (locking live
                     (check (= checkpoint (d/commit-id @live)) :stale)
                     (publish!))))]
    (try
      (locking lock (verify!))
      (let [result (exchange/exchange! live remote request fence!)]
        (if (= :review (:status result))
          (locking lock
            (verify!)
            (assoc result :review (str (random-uuid))))
          result))
      (catch Exception e
        (let [reason (:reason (ex-data e))]
          {:status :failed
           :reason (if (#{:denied :behind :conflict :managed :record :referenced :invalid :stale :limit
                          :missing :special :remote-changed :rewritten} reason) reason :unavailable)})))))

(defn submit!
  "Called under lock. A review token belongs to one Memory, grant and actor.
   A restart forgets outstanding reviews and cannot redispatch a push."
  [{:keys [jobs executor remotes closed?]} {:keys [actor command memory mode review repository branch keep connection]}
   {:keys [lock authorize! lookup notify!]}]
  (let [authority (authorize!)
        live (lookup memory)
        previous (get @jobs memory)
        linked (tracked live)
        configured (or linked (get remotes memory))
        _ (check (if (= mode "github") (nil? configured)
                   (and (nil? repository) (nil? branch) (nil? keep))) :invalid)
        _ (check (= (= mode "disconnect") (some? connection)) :invalid)
        source (cond (= mode "github") (assoc (public-source repository branch) :keep (true? keep))
                     review (:source previous))
        remote (or configured (when source (assoc source :send send-request)))
        job {:authority authority :command command :mode mode :review review :source source :connection connection}
        expected (when review (:result previous))
        direction (case mode ("pull" "github") :pull "push" :push (:direction expected))]
    (if (= command (:command previous))
      (check (= job (dissoc previous :result)) :conflict)
      (do
        (check (not= :working (get-in previous [:result :status])) :busy)
        (check (if (#{"apply" "discard"} mode)
                 (and review (= authority (:authority previous)) (= :review (:status expected))
                      (= review (:review expected)))
                 (and (nil? review) (#{"pull" "push" "github" "disconnect"} mode))) :stale)
        (check (or remote (= mode "disconnect")) :denied)
        (when (= direction :push) (check (:push? remote) :denied))
        (case mode
          "disconnect" (do (exchange/disconnect! live connection)
                           (swap! jobs assoc memory job))
          "discard" (swap! jobs assoc memory job)
          (let [_ (when source (check (= "empty" (files/head live)) :stale))
                verify! #(check (and (not @closed?) (= authority (authorize!))) :denied)
                request {:actor actor :command command :direction direction
                         :expected (some-> expected (dissoc :review))}
                work (fn []
                       (let [result (perform! live remote request verify! lock)]
                         (locking lock
                           (swap! jobs assoc-in [memory :result] result)
                           (notify!))))]
            (swap! jobs assoc memory (assoc job :result {:status :working :direction direction}))
            (.execute ^ExecutorService executor ^Runnable work)))
        (notify!)))
    {:receipt {:command command}}))
