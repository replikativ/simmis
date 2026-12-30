(ns is.simm.desktop.mirror-sync
  "Standing approval for one private mirror. Persist only opaque identifiers,
   deadlines and progress. Resolve the current selection again at each run."
  (:require [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent ExecutorService]))

(def interval (* 15 60 1000))
(def lifetime (* 7 24 60 60 1000))

(defn service [{:keys [fence private-root credential-key organization-id external-accounts wake!] :as host}
               now refresh!]
  (let [{:keys [read! write!]} (private/snapshot private-root credential-key "mirror-sync.sealed"
                                                (str "mirror-sync/v1/" organization-id))
        tasks (atom (or (read!) {}))
        stopped (atom false)]
    (letfn [(save! [id value]
              (let [updated (if value (assoc @tasks id value) (dissoc @tasks id))]
                (try
                  (write! (not-empty updated))
                  (reset! tasks updated)
                  (catch Exception e
                    (reset! tasks {})
                    (reset! tasks (or (read!) {}))
                    (throw e)))))
            (selection [owner id revision]
              (some #(when (and (= id (:id %)) (= revision (:revision %))) %)
                    ((:selections external-accounts) owner)))
            (valid? [id {:keys [owner revision until] :as task}]
              (and task (not @stopped) (= task (get @tasks id)) (< (now) until)
                   (selection owner id revision)))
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
                  #(when (and (live?) (not @stopped) (not (valid? id (get @tasks id))))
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
                               (when (<= (:next task) (now))
                                 (let [claimed (assoc task :next (+ (now) interval))]
                                   (save! id claimed)
                                   [claimed item]))
                               (do (save! id nil) nil))))]
                (let [allowed? #(locking fence (boolean (valid? id task)))
                      result (try (refresh! item allowed?) (catch Exception _ nil))]
                  (locking fence
                    (when (valid? id task)
                      (save! id (cond
                                  (:head result) (assoc task :last-success (now) :failed? false)
                                  (= :busy (:error result)) (assoc task :next (+ (now) 30000))
                                  :else (assoc task :failed? true)))
                      (wake! (:owner task)))))))]
      {:change! change!
       :status (fn [actor {:keys [id revision]}]
                 (let [task (get @tasks id)]
                   (when (and (= actor (:owner task)) (= revision (:revision task)) (< (now) (:until task)))
                     (select-keys task [:approval :until :next :last-success :failed?]))))
       :tick! (fn []
                (doseq [[id task] @tasks :when (or (<= (:next task) (now)) (<= (:until task) (now)))]
                  (try (tick! id) (catch Exception _ nil))))
       :stopped stopped :stop! #(locking fence (reset! stopped true))})))

(defn start! [host ^ExecutorService executor]
  (when-let [{:keys [stopped tick!]} (get-in host [:mirrors :sync])]
    (.execute executor
              ^Runnable (fn []
                          (try
                            (while (not @stopped)
                              (tick!)
                              (Thread/sleep 5000))
                            (catch InterruptedException _ nil)))))
  host)
