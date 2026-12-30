(ns is.simm.desktop.room-mirrors
  "A room can read one approved revision through a controlled Memory.
   The organization only retains an opaque attachment. Restart ends consent."
  (:require [is.simm.desktop.mirror-store :as store]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent CompletableFuture TimeUnit]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Mirror selection unavailable" {}))))

(defn- available [rows] (filterv (complement :skipped) rows))

(defn- inspect! [{:keys [external-accounts fence] :as host}
                 {:keys [item head grant]} permitted? index]
  (let [{:keys [id target selection revision]} item
        until (+ (System/currentTimeMillis) 60000)
        allowed? #(locking fence
                    (and (< (System/currentTimeMillis) until) (permitted?)
                         (= grant ((:current external-accounts) target))))
        source ((:transport external-accounts) (assoc target :subject (:subject grant)) revision allowed?)
        scan (partial (:mirror! source) selection)]
    (store/inspect host [id grant] scan #(check (allowed?)) head
                   (when (some? index) #(get (available %) index)))))

(defn service [{:keys [external-accounts organization fence wake!] :as host} heads]
  (let [links (atom {})
        pending (atom {})
        observations (atom {})
        wake-readers! (fn [audience] (run! #(wake! (str %)) (:readers audience)))
        now #(System/currentTimeMillis)]
    (letfn [(expire! [owner review]
              ;; Do not keep a private file list in an abandoned review.
              (.execute (CompletableFuture/delayedExecutor 60 TimeUnit/SECONDS)
                        ^Runnable (fn []
                                    (locking fence
                                      (when (= review (get-in @pending [owner :review]))
                                        (swap! pending dissoc owner))))))
            (connected? [{:keys [item grant owner]}]
              (and (= grant ((:current external-accounts) (:target item)))
                   (some #{item} ((:selections external-accounts) owner))))
            (admitted? [actor {:keys [id audience generation] :as link}]
              (try
                (and link (= link (get @links id))
                     (contains? (:readers audience) (parse-uuid actor))
                     (= generation (:generation (org/mirror-path @organization (parse-uuid actor) id audience)))
                     (connected? link))
                (catch Exception _ false)))
            (retained? [{:keys [id owner] :as link}]
              (locking fence
                (if (admitted? owner link)
                  true
                  (do (swap! links dissoc id) false))))
            (prepare [owner live? item {:keys [room head id revision] :as request}]
              (check (and (= #{:action :room :head :id :revision} (set (keys request)))
                          (string? head) (= revision (:revision item)) (= head (get @heads id))))
              (let [person (parse-uuid owner)
                    room-id (parse-uuid room)
                    db @organization
                    audience (org/room-audience db person room-id)
                    grant ((:current external-accounts) (:target item))
                    plan {:owner owner :item item :head head :grant grant :audience audience}
                    valid? #(and (live?) (= head (get @heads id)) (connected? plan)
                                 (org/recheck-audience! @organization person room-id audience))
                    files (available (:files (inspect! host plan valid? nil)))
                    until (+ (now) 60000)
                    display {:valid-until until :action "share-mirror-v1" :room (org/title db room-id) :room-id room
                             :readers (mapv #(select-keys % [:name :handle]) (org/room-people db room-id))
                             :account (select-keys (:target item) [:provider :address])
                             :label (:label item) :head head :files (mapv #(dissoc % :id) files)}
                    review (str (random-uuid))]
                (locking fence
                  (check (and (seq files) (valid?)))
                  (swap! pending assoc owner (assoc plan :display display :review review :until until))
                  (expire! owner review)
                  {:head head :review review :display display})))
            (approve! [owner live? item {:keys [confirm review] :as data}]
              (check (= #{:action :id :revision :review} (set (keys (dissoc data :confirm)))))
              (let [{:keys [audience head until] :as plan}
                    (locking fence
                      (let [plan (get @pending owner)]
                        (check (and plan (= review (:review plan)) (= item (:item plan))
                                    (= (:revision item) (:revision data))))
                        (swap! pending dissoc owner)
                        plan))
                    {:keys [room]} audience
                    person (parse-uuid owner)]
                (review/personal! host owner confirm
                  #(when (and (live?) (< (now) until) (connected? plan) (= head (get @heads (:id item)))
                              (org/recheck-audience! @organization person room audience)
                              (not-any? (fn [link]
                                          (and (= item (:item link)) (= room (get-in link [:audience :room]))
                                               (admitted? owner link))) (vals @links)))
                     plan)
                  (fn [_]
                    (let [id (random-uuid)]
                      (org/change! organization person {:op :attach-mirror :room room :command id})
                      (let [basis (org/mirror-path @organization person id audience)]
                        (swap! links assoc id (assoc (select-keys plan [:item :grant :head :owner :audience])
                                                     :id id :generation (:generation basis)))
                        (wake-readers! audience)
                        {:shared (str id)}))))))
            (read! [actor live? {:keys [room id index] :as data}]
              (let [link (get @links (parse-uuid id))
                    valid? #(and (live?) (admitted? actor link))]
                (check (and (= #{:room :action :id} (set (keys (dissoc data :index))))
                            (or (nil? index) (nat-int? index))
                            (= room (str (get-in link [:audience :room]))) (valid?)))
                (let [mirror (get-in link [:item :id])
                      result (try (inspect! host link valid? index)
                                  (catch Exception e
                                    (locking fence (swap! observations dissoc mirror))
                                    (throw e)))
                      reply (assoc (select-keys result [:name :size :text])
                                   :shared-view id :label (get-in link [:item :label])
                                   :files (mapv #(select-keys % [:name :folders]) (available (:files result))))]
                  (locking fence
                    (check (valid?))
                    (swap! heads assoc mirror (:head link))
                    ;; Never revive an already encoded response after a
                    ;; failed recheck, even if the provider recovers.
                    (let [observed (or (get @observations mirror) (random-uuid))]
                      (swap! observations assoc mirror observed)
                      (with-meta reply {::observation observed}))))))
            (remove! [actor live? {:keys [room id] :as data}]
              (locking fence
                (let [key (parse-uuid id)
                      {:keys [owner audience]} (get @links key)]
                  (check (and (live?) (= #{:action :room :id} (set (keys data))) (= actor owner)
                              (= room (str (:room audience)))))
                  (org/change! organization (parse-uuid actor)
                               {:op :detach :room (:room audience) :memory key :command (random-uuid)})
                  (swap! links dissoc key)
                  (wake-readers! audience)
                  {:changed true})))]
      {:account-changed! (fn [actor]
                           (doseq [{:keys [owner audience] :as link} (vals @links)
                                   :when (and (= actor owner) (not (retained? link)))]
                             (wake-readers! audience)))
       :rooms (fn [actor]
                (not-empty
                 (reduce (fn [result {:keys [audience id owner] :as link}]
                           (if (and (contains? (:readers audience) (parse-uuid actor))
                                    (retained? link) (admitted? actor link))
                             (update result (str (:room audience)) (fnil conj [])
                                     (cond-> {:id (str id) :owner? (= actor owner)}
                                       (= actor owner) (assoc :label (get-in link [:item :label]))))
                             result)) {} (sort-by :id (vals @links)))))
       :selection-id (fn [id] (get-in @links [(parse-uuid id) :item :id]))
       :prepare! prepare :approve! approve! :read! read! :remove! remove!
       :current? (fn [actor reply]
                   (let [{:keys [head item] :as link} (get @links (parse-uuid (:shared-view reply)))
                         observed (::observation (meta reply))]
                     (and observed (= observed (get @observations (:id item)))
                          (= head (get @heads (:id item))) (admitted? actor link))))
       :invalidate! (fn [id] (swap! observations dissoc id))
       :changed! (fn [item head]
                   (locking fence
                     (doseq [[id link] @links
                             :when (and (= item (:item link)) (not= head (:head link)))]
                       (swap! links dissoc id)
                       (wake-readers! (:audience link)))))})))
