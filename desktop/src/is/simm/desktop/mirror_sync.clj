(ns is.simm.desktop.mirror-sync
  "Standing approval for one private mirror. Persist only opaque identifiers,
   deadlines and progress. Resolve the current selection again at each run."
  (:require [is.simm.desktop.incident :as incident]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent ExecutorService]))

(def interval (* 15 60 1000))
(def lifetime (* 7 24 60 60 1000))

(defn service [{:keys [fence private-root credential-key organization-id external-accounts wake!] :as host}
               now refresh!]
  (let [{:keys [read! write!]} (private/snapshot private-root credential-key "mirror-sync.sealed"
                                                (str "mirror-sync/v1/" organization-id))
        tasks (atom nil)
        retry-at (atom 0)
        failures (atom {})
        ;; Hints only bring forward an existing approval. Keep a separate
        ;; queue so an event during a scan cannot invalidate its lease.
        hints (atom {})
        running (atom #{})
        stopped (atom false)]
    (letfn [(recover! []
              (when (and (nil? @tasks) (<= @retry-at (now)))
                (try
                  (let [saved (or (read!) {})]
                    (reset! tasks saved)
                    (swap! failures select-keys (keys saved))
                    (doseq [actor (when (pos? @retry-at) (set (map :owner (vals saved))))] (wake! actor)))
                  (catch Exception e
                    (incident/report! :mirror-schedule-read nil e)
                    (reset! retry-at (+ (now) 30000))))))
            (save! [id value]
              (when-not @tasks (throw (ex-info "Schedule storage unavailable" {})))
              (let [updated (if value (assoc @tasks id value) (dissoc @tasks id))]
                (try
                  (write! (not-empty updated))
                  (reset! tasks updated)
                  (swap! failures dissoc id)
                  (catch Exception e
                    (incident/report! :mirror-schedule-write nil e)
                    ;; A failure can occur either side of the atomic rename.
                    ;; Block every writer until the durable roster is known.
                    (let [actor (:owner (or value (get @tasks id)))]
                      (reset! tasks nil)
                      (swap! failures assoc id (+ (now) 30000))
                      (recover!)
                      (wake! actor))
                    (throw e)))))
            (selection [owner id revision]
              (some #(when (and (= id (:id %)) (= revision (:revision %))) %)
                    ((:selections external-accounts) owner)))
            (valid? [id {:keys [owner revision until] :as task}]
              (and task (not @stopped) (= task (get @tasks id)) (< (now) until)
                   (selection owner id revision)))
            (due [id {:keys [approval next earliest]}]
              (max (get @failures id 0)
                   (if (= approval (get @hints id)) (or earliest 0) next)))
            (notify! [provider subjects]
              (locking fence
                (when-not @stopped
                  (doseq [[id {:keys [approval] :as task}] @tasks
                          :let [{:keys [target]} (valid? id task)]
                          :when (and (= provider (:provider target))
                                     (contains? subjects (:subject ((:current external-accounts) target))))]
                    (let [before (due id task)]
                      (swap! hints assoc id approval)
                      (when (< (due id task) before) (wake! (:owner task))))))))
            (change! [actor live? {:keys [id revision stop confirm] :as data}]
              (cond
                (and (string? stop) (= #{:id :revision :action :stop} (set (keys data))))
                (locking fence
                  (let [task (get @tasks id)]
                    (if (and (live?) (= actor (:owner task)) (= revision (:revision task))
                             (= stop (:approval task)))
                      (do (save! id nil) (wake! actor) {:changed true})
                      {:error :changed})))
                (= #{:id :revision :action} (set (keys (dissoc data :confirm))))
                (review/personal! host actor confirm
                  #(when (and @tasks (live?) (not @stopped) (not (valid? id (get @tasks id))))
                     (when-let [{:keys [label target selection]} (selection actor id revision)]
                       {:id id :revision revision
                        :display (merge (select-keys target [:provider :address])
                                        {:action "mirror-sync-v1" :label label :selection selection
                                         :minutes 15 :days 7})}))
                  (fn [_]
                    (save! id {:owner actor :revision revision :approval (str (random-uuid))
                               :next (now) :until (+ (now) lifetime)})
                    (wake! actor)
                    {:changed true}))
                :else {:error :denied}))
            (tick! [id]
              (when-let [[task item]
                         (locking fence
                           (when-let [task (and (not @stopped) (get @tasks id))]
                             (if-let [item (valid? id task)]
                               (when (<= (due id task) (now))
                                 (let [claimed (assoc task :next (+ (now) interval) :earliest (+ (now) 30000))]
                                   (save! id claimed)
                                   (swap! hints dissoc id)
                                   [claimed item]))
                               (do (save! id nil) nil))))]
                (let [allowed? #(locking fence (boolean (valid? id task)))
                      result (try (refresh! item allowed?) (catch Exception _ nil))]
                  (locking fence
                    (when (valid? id task)
                      (save! id (cond
                                  (:head result) (assoc task :last-success (now) :failed? false :failures 0)
                                  (= :busy (:error result)) (assoc task :next (+ (now) 30000))
                                  :else (-> task (assoc :failed? true) (update :failures (fnil inc 0)))))
                      (wake! (:owner task)))))))
            (dispatch! [submit!]
              ;; Reserve at most two background slots. The oldest due
              ;; selection gets the next free slot, including after restart.
              ;; Snapshot each deadline once. Hints can change while sorting.
              (doseq [[id _] (sort-by second
                               (locking fence
                                 (recover!)
                                 (into [] (for [[id task] @tasks
                                                :let [deadline (min (due id task) (:until task))]
                                                :when (<= (max deadline (get @failures id 0)) (now))]
                                            [id deadline]))))
                      :while (and (not @stopped) (< (count @running) 2))
                      :when (not (contains? @running id))]
                (swap! running conj id)
                (submit! (fn []
                           (try (tick! id)
                                (catch Exception _ nil)
                                (finally (swap! running disj id)))))))]
      (locking fence (recover!))
      {:change! change! :notify! notify!
       :status (fn [actor {:keys [id revision]}]
                 (locking fence
                   (if-let [roster @tasks]
                     (let [task (get roster id)
                           retry (get @failures id)]
                       (when (and (= actor (:owner task)) (= revision (:revision task)) (< (now) (:until task)))
                         (cond-> (assoc (select-keys task [:approval :until :last-success :failed? :failures])
                                         :next (due id task))
                           retry (assoc :storage-error? true))))
                     {:unavailable? true})))
       :tick! (fn
                ([] (dispatch! (fn [f] (f))))
                ([submit!] (dispatch! submit!)))
       :stopped stopped :stop! #(locking fence (reset! stopped true))})))

(defn start! [host ^ExecutorService executor]
  (when-let [{:keys [stopped tick!]} (get-in host [:mirrors :sync])]
    (.execute executor
              ^Runnable (fn []
                          (try
                            (while (not @stopped)
                              (tick! #(.execute executor ^Runnable %))
                              (Thread/sleep 5000))
                            (catch InterruptedException _ nil)))))
  host)
