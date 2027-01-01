(ns is.simm.desktop.external-accounts
  "Host-owned account permissions. Adapters identify and check their own
   accounts. A caller must separately authorize the work and its audience."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.connector-activity :as activity]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review]))

(defn- check [ok]
  (when-not ok (throw (ex-info "External account unavailable" {}))))

(defn- slot [{:keys [person provider address permission]}]
  (str (hasch/uuid [person provider address permission])))

(defn- snapshot [root key organization-id offer]
  (let [id (slot offer)
        path (str "connection-" id ".sealed")]
    (private/snapshot root key path (str "connection/v1/" organization-id "/" id))))

(defn- store [offer {:keys [read! write!]}]
  (let [id (slot offer)
        ;; Keep only the public binding and revision in memory between uses.
        current (atom (dissoc (read!) :credential))]
    (assoc offer :id id :read! read! :current current
           :save! (fn [grant]
                    (try (write! grant)
                         (reset! current (dissoc grant :credential))
                         (catch Exception e (reset! current nil) (throw e)))))))

(defn- expandable [offer {:keys [read! write!]}]
  ;; One encrypted snapshot per host offer. Address discovery and grant
  ;; persistence are atomic. Keep credentials off the in-memory roster.
  (let [entry (fn [address]
                (let [item ((:for-address offer) address)]
                  (store (assoc item :personal? true)
                         {:read! #(get (read!) address)
                          :write! (fn [grant]
                                    (let [all (or (read!) {})]
                                      (write! (not-empty (if grant (assoc all address grant)
                                                             (dissoc all address))))))})))]
    (assoc offer :id (slot offer) :entry entry :addresses #(keys (read!)))))

(defn- personal-service
  "Each trusted adapter offers one permission with a versioned :binding,
   a browser sign-in (:begin, :callback-state, :complete!) and :open! for verified use.
   Network calls and human decisions never hold the host fence."
  [{:keys [fence organization reviewers origin organization-id wake!] :as host}
   root key offers]
  (when (seq offers)
    (check (and root key organization-id (.startsWith ^String (or origin "") "https://")
                (apply distinct? (map slot offers))
                (every? #(or (:for-address %) (contains? reviewers (:person %))) offers)))
    (let [storage #(snapshot root key organization-id %)
          templates (mapv #(expandable % (storage %)) (filter :for-address offers))
          initial (concat (for [o offers :when (not (:for-address o))] (store o (storage o)))
                          (for [t templates address ((:addresses t))] ((:entry t) address)))
          entries (atom (into {} (map (juxt :id identity)) initial))
          _ (check (= (count initial) (count @entries)))
          pending (atom {})
          callback #(str "/connections/callback/" (name (:provider %)))
          now #(System/currentTimeMillis)]
      (letfn [(epoch [actor]
                (let [db @organization id (parse-uuid actor)]
                  (when (org/can? db id :signed-in :organization) (org/epoch db id))))
              (grant [{:keys [person binding current]}]
                (when current
                  (let [g @current]
                    (when (and (:revision g) (= binding (:binding g)) (= (:epoch g) (epoch person))) g))))
              (revision [target]
                (locking fence
                  (let [g (grant (get @entries (slot target)))]
                    (when (= (:subject target) (:subject g)) (:revision g)))))
              (retire! [entry]
                ((:save! entry) nil)
                (when (:personal? entry) (swap! entries dissoc (:id entry))))
              (replace! [entry previous next]
                (try
                  ((:save! entry) next)
                  (catch Exception failure
                    ;; Atomic replacement can fail before or after the rename.
                    ;; Accept only the two verified states of this same grant.
                    (let [saved ((:read! entry))]
                      (when (or (= previous saved) (= next saved))
                        (reset! (:current entry) (dissoc saved :credential))))
                    (wake! (:person entry))
                    (throw failure))))
              (renew! [entry rev allowed?]
                (let [valid? #(locking fence (and (allowed?) rev (= rev (:revision (grant entry)))))
                      {:keys [subject credential]} (locking fence
                                                     (check (valid?))
                                                     (let [g ((:read! entry))]
                                                       (check (= @(:current entry) (dissoc g :credential)))
                                                       g))
                      result ((:open! entry) credential valid?)]
                  (locking fence
                    ;; Retirement belongs to the grant even if its caller
                    ;; just left. Never retire a replacement revision.
                    (when (and (= rev (:revision (grant entry)))
                               (or (:retired? result) (not= subject (:subject result))))
                      (retire! entry)
                      (wake! (:person entry)))
                    ;; A token rotation belongs to the grant, even if the tab
                    ;; closed. Preserve edits made while the provider replied.
                    (when-let [replacement (:credential result)]
                      (when (= rev (:revision (grant entry)))
                        (let [latest ((:read! entry))]
                          (check (= (grant entry) (dissoc latest :credential)))
                          (replace! entry latest (assoc latest :credential replacement)))))
                    (check (valid?))
                    (:transport result))))
              (open! [entry rev allowed?]
                (check entry)
                ;; Serialize token renewal for one permission, outside the fence.
                (locking (:current entry) (renew! entry rev allowed?)))
              (settings [actor]
                (locking fence
                  (not-empty
                    (vec (for [entry (concat (vals @entries) templates)
                               :when (= actor (:person entry))
                               :let [g (grant entry)]
                               :when (or g (not (:personal? entry)))]
                           (cond-> (select-keys entry [:id :label :address :description :permission])
                             (:for-address entry) (assoc :add? true)
                             (not (contains? reviewers actor)) (assoc :password? true)
                             g (assoc :revision (:revision g))
                             (and g (:picker? entry)) (assoc :picker? true)))))))
              (personal-calendars [actor]
                (locking fence
                  (vec (for [entry (vals @entries)
                             :when (and (= actor (:person entry)) (= :calendar-read (:permission entry))
                                        (:personal-calendar entry))
                             :let [g (grant entry)] :when g]
                         {:account (:id entry) :revision (:revision g)
                          :calendar (:personal-calendar entry) :calendar-list? (:calendar-list? entry)
                          :connection (select-keys entry [:person :provider :address])}))))
              (picker [actor id rev]
                (locking fence
                  (let [entry (get @entries id)]
                    (when (and rev (:picker? entry) (= actor (:person entry))
                               (= rev (:revision (grant entry))))
                      entry))))
              (selections [actor]
                (locking fence
                  (vec (for [e (vals @entries) :when (and (:picker? e) (= actor (:person e)))
                             :let [g (grant e)] item (:mirrors g)]
                         (assoc item :account (:id e) :revision (:revision g)
                                :target (select-keys e [:person :permission :provider :address]))))))
              (edit! [actor id rev f]
                (locking fence
                  (let [entry (picker actor id rev)
                        _ (check entry)
                        g ((:read! entry))]
                    (check (= (grant entry) (dissoc g :credential)))
                    (replace! entry g (update g :mirrors (fnil f [])))
                    (wake! actor)
                    {:changed true})))
              (change! [actor live? {:keys [id action revision address confirm] :as data}]
                (let [data (if (= :connect action) (dissoc data :confirm) data)
                      template (some #(when (= id (:id %)) %) templates)
                      {:keys [person begin] :as entry}
                      (if template
                        (do (check (and (= actor (:person template)) (= action :connect)
                                        (string? address) (<= 1 (count address) 254)))
                            (locking fence
                              (check (live?))
                              ;; A suspension can end a grant without a host restart.
                              (doseq [old (vals @entries)
                                      :when (and (:personal? old) (= actor (:person old))
                                                 @(:current old) (not (grant old)))]
                                (retire! old))
                              ((:entry template) address)))
                        (get @entries id))
                      available? #(and (not (grant entry))
                                       (if template
                                         (and (not (contains? @entries (:id entry)))
                                              (< (count (filter (fn [e]
                                                                  (and (:personal? e)
                                                                       (= (:provider e) (:provider template))
                                                                       (= (:permission e) (:permission template))))
                                                                (vals @entries))) 32))
                                         (not (:personal? entry))))]
                  (check (and (= actor person) (live?)
                              (= (set (keys data)) (cond template #{:action :id :address}
                                                       (= action :connect) #{:action :id}
                                                       :else #{:action :id :revision}))))
                  (case action
                    :connect
                    (review/personal! host actor confirm
                       #(when (and (live?) (available?))
                         {:epoch (epoch actor) :id id
                          :display (assoc (select-keys entry [:label :address :description])
                                          :action "external-account-v1")})
                      (fn [{:keys [epoch]}]
                        (let [cookie (str (random-uuid))
                              state (str (random-uuid))
                              {:keys [url challenge]} (begin (str origin (callback entry)) state)]
                          (swap! pending assoc actor {:cookie cookie :state state :entry entry :epoch epoch
                                                      :challenge challenge :live? live? :available? available? :until (+ (now) 300000)})
                          {:url url :cookie cookie})))
                    :remove
                    (locking fence
                      (check (and revision (live?) (= revision (:revision (grant entry)))))
                      (retire! entry)
                      (wake! actor)
                      {:changed true})
                    :check (do (open! entry revision live?) {:checked revision}))))
              (finish! [path cookie query]
                (try
                  (let [[actor {:keys [state entry challenge live? available? until] generation :epoch}]
                        (locking fence
                          (when (seq cookie)
                            (some (fn [[actor attempt]]
                                    ;; A late redirect carries the newest browser cookie.
                                    (when (and (= cookie (:cookie attempt))
                                               (= path (callback (:entry attempt)))
                                               (= (:state attempt) ((get-in attempt [:entry :callback-state]) query)))
                                      (swap! pending update actor dissoc :cookie :challenge)
                                      [actor attempt]))
                                  @pending)))
                        valid? #(locking fence
                                  (and actor (= state (get-in @pending [actor :state]))
                                       (< (now) until) (live?) (= generation (epoch actor)) (available?)))]
                    (check actor)
                    (try
                      (check (valid?))
                      (let [{:keys [subject credential]}
                            ((:complete! entry) (str origin path) state challenge query valid?)]
                        (locking fence
                          (check (and subject credential (valid?)))
                          ((:save! entry) {:revision (str (random-uuid)) :binding (:binding entry)
                                           :epoch generation :subject subject :credential credential})
                          (swap! entries assoc (:id entry) entry)
                          (wake! actor)
                          true))
                      (finally
                        (locking fence
                          (when (= state (get-in @pending [actor :state])) (swap! pending dissoc actor))))))
                  (catch Exception _ false)))]
        (doseq [entry (vals @entries) :when (and @(:current entry) (not (grant entry)))]
          (retire! entry))
        {:personal-calendars personal-calendars
         :selections selections :edit-selections! edit!
         :picker (when (or (seq templates) (some :picker? offers))
                   (fn [actor id rev]
                     (some-> (picker actor id rev) (select-keys [:person :provider :permission :address]))))
         :calendar-writer (fn [actor id revision]
                            (locking fence
                              (let [entry (get @entries id)
                                    g (grant entry)]
                                (when (and revision (= revision (:revision g)) (= actor (:person entry))
                                           (= :calendar-write (:permission entry)))
                                  (assoc (select-keys entry [:person :provider :address :permission])
                                         :subject (:subject g))))))
         :settings settings :change! change! :finish! finish! :revision revision
         ;; A host-selected consumer can bind the verified identity during
         ;; review, even if it has no previously imported copy to match.
         :current (fn [target]
                    (locking fence
                      (some-> (get @entries (slot target)) grant (select-keys [:subject :revision]))))
         :transport (fn [target rev allowed?]
                      (check (and rev (= rev (revision target))))
                      (open! (get @entries (slot target)) rev allowed?))}))))

(defn offers-for [offers person]
  (keep (fn [offer]
          (if-let [build (:for-person offer)]
            (build person)
            (when (= person (:person offer)) offer))) offers))

(defn service
  "Load the encrypted roster separately for each person, including people
   who join after startup. The OAuth callback is routed by its one-use cookie."
  [{:keys [fence organization origin organization-id] :as host} root key offers]
  (when (seq offers)
    (check (and root key organization-id (.startsWith ^String (or origin "") "https://")
                (apply distinct? (map slot offers))))
    (let [services (atom {})
          ensure! (fn [actor]
                    (locking fence
                      (or (get @services actor)
                          (when (and (string? actor) (parse-uuid actor)
                                     (org/can? @organization (parse-uuid actor) :signed-in :organization))
                            (when-let [service (personal-service host root key (offers-for offers actor))]
                              (swap! services assoc actor service)
                              service)))))
          call (fn [actor k & args]
                 (when-let [f (get (ensure! actor) k)] (apply f args)))]
      (doseq [person (distinct (keep :person offers))]
        (check (ensure! person)))
      {:settings #(call % :settings %)
       :calendar-writer #(call %1 :calendar-writer %1 %2 %3)
       :personal-calendars #(call % :personal-calendars %)
       :selections #(call % :selections %)
       :change! (fn [actor live? data]
                  (let [change #(or (call actor :change! actor live? data) {:error :denied})]
                    (case (:action data)
                      :connect (activity/measure! :connect change)
                      :check (activity/measure! :connection-check change)
                      :remove (activity/measure! :disconnect change)
                      (change))))
       :finish! (fn [path cookie query]
                  (:connected?
                    (activity/measure! :callback
                      #(if (some (fn [s] ((:finish! s) path cookie query)) (vals @services))
                         {:connected? true}
                         {:connected? false :error :denied}))))
       :picker #(call %1 :picker %1 %2 %3)
       :edit-selections! #(call %1 :edit-selections! %1 %2 %3 %4)
       :current #(call (:person %) :current %)
       :revision #(call (:person %) :revision %)
       :transport #(call (:person %1) :transport %1 %2 %3)})))
