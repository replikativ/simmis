(ns is.simm.desktop.mail-sync
  "A standing instruction to refresh one private mail copy. The file holds
   only the consent and progress. Credentials remain with the host."
  (:require [is.simm.desktop.google-connection :as google]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.mail-format :as fmt :refer [check]]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent ExecutorService]))

(def interval (* 15 60 1000))
(def lifetime (* 7 24 60 60 1000))

(defn- run-copy! [{:keys [sync file reader]} source allowed? publish!]
  (if (= "gmail" (:provider source))
    ((requiring-resolve 'is.simm.desktop.mail-import/refresh-gmail!)
     (or reader (google/standing-reader (:credential-file sync) allowed?)) source file publish!)
    (do (check (allowed?))
        ((requiring-resolve 'is.simm.desktop.mail-import/refresh-mirror!) sync source file publish!))))

(defn- task [{:keys [mail fence organization reviewers external-accounts] :as host} actor {:keys [id sync provider] :as offer} stopped now]
  (let [selection (str id)
        source (select-keys offer [:provider :address :folder :account :google-account :window])
        gmail? (= provider "gmail")
        target (when (and gmail? (= {:connection true} sync))
                 (google/mail-target actor source :mail-read))
        grant-revision #(when (and target external-accounts) ((:revision external-accounts) target))
        _ (check (and (contains? reviewers actor) (map? sync)
                      (or target
                          (and (= (set (keys sync)) (if gmail? #{:credential-file} #{:directory :name}))
                               (every? #(and (string? %) (seq %)) (vals sync))
                               (.isAbsolute (java.io.File. ^String (if gmail? (:credential-file sync) (:directory sync))))))))
        {:keys [read! write!]} (private/mail-store host "sync" id)
        plan (atom (read!))
        connection #(org/mail-connection @organization (parse-uuid actor) id)
        valid? (fn [p]
                 (and (:id p) (not @stopped) (< (now) (:until p))
                      (or (nil? target) (and (:grant p) (= (:grant p) (grant-revision))))
                      (= (:connection p) (connection))))
        save! (fn [p] (write! p) (reset! plan p) ((:wake! mail) actor))
        run! (or (:refresh-mail! host) run-copy!)]
    {:status (fn [item]
               (if (and (valid? @plan) (= (:revision item) (str (get-in @plan [:connection :revision]))))
                 (select-keys @plan [:id :until :last-success :failed? :next :partial])
                 (if (and target (not (grant-revision))) {:needs-connection? true} {})))
     :prepare (fn [revision]
                (let [c (connection) grant (grant-revision)]
                  (when (and (or (nil? target) grant) (not @stopped) (:connected? c) (= revision (str (:revision c)))
                             (not (valid? @plan)))
                    {:connection c :grant grant :prior (:id @plan)
                     :display {:action "mail-sync-v1" :source (dissoc source :google-account)
                               :minutes 15 :days 7 :limit (fmt/window source) :storage "private-plaintext-file"}})))
     :start! (fn [{:keys [connection grant]}]
               (save! {:id (str (random-uuid)) :connection connection :grant grant :until (+ (now) lifetime) :next (now)})
               {:changed true})
     :cancel! (fn [revision token]
                (if (and token (= token (:id @plan)) (= revision (str (get-in @plan [:connection :revision]))))
                  (do (save! nil) {:changed true})
                  {:error :changed}))
     :tick! (fn []
              (when-let [p (locking fence
                             (cond
                               (not @plan) nil
                               @stopped nil
                               (not (valid? @plan)) (do (save! nil) nil)
                               (<= (:next @plan) (now))
                               (let [p (assoc @plan :next (+ (now) interval))]
                                 (save! p) p)))]
                (let [deadline (+ (now) 120000)
                      allowed? #(locking fence
                                  (and (= p @plan) (valid? p) (< (now) deadline)))
                      result (try
                               (check (allowed?))
                               (let [offer (cond-> offer
                                             target (assoc :reader ((:transport external-accounts) target (:grant p) allowed?)))]
                                 (run! offer source allowed? (partial mail/publish-copy! host actor selection source allowed?)))
                               (catch Exception _ nil))]
                  (locking fence
                    (when (and (= p @plan) (valid? p))
                      (save! (if result
                               (assoc p :last-success (now) :failed? false :partial (:partial result))
                               (assoc p :failed? true))))))))}))

(defn service [{:keys [mail fence] :as host} now]
  (let [stopped (atom false)
        tasks (into {} (for [[actor offers] (:sources mail) offer offers :when (:sync offer)]
                         [[actor (str (:id offer))] (try (task host actor offer stopped now)
                                                      (catch Exception _
                                                        {:status (constantly {:locked? true})
                                                         :tick! (fn [])}))]))]
    (when (seq tasks)
      {:tasks tasks :stopped stopped
       :status (fn [actor source item]
                 (when-let [status (get-in tasks [[actor (str (:id source))] :status])]
                   (status item)))
       :stop! #(locking fence (reset! stopped true))})))

(defn start! [host ^ExecutorService executor]
  (if-let [{:keys [tasks stopped] :as service} (service host #(System/currentTimeMillis))]
    (do
      (doseq [{:keys [tick!]} (vals tasks)]
        (.execute executor
                ^Runnable (fn []
                            (try
                              (while (not @stopped)
                                (try (tick!) (catch Exception _ nil))
                                (Thread/sleep 5000))
                              (catch InterruptedException _ nil)))))
      (assoc host :mail-sync service))
    host))

(defn change! [{:keys [mail-sync fence] :as host} actor active? {:keys [selection revision stop] :as data}]
  (try
    (let [{:keys [prepare start! cancel!]} (get-in mail-sync [:tasks [actor selection]])]
      (cond
        (not prepare) {:error :denied}
        (and stop (= #{:selection :revision :stop} (set (keys data))))
        (locking fence (check (active?)) (cancel! revision stop))
        (= #{:selection :revision} (set (keys data)))
        (review/decide! host actor #(when (active?) (prepare revision)) start!)
        :else {:error :denied}))
    (catch Exception _ {:error :unavailable})))
