(ns is.simm.desktop.external-accounts
  "Host-owned account permissions. Adapters identify and check their own
   accounts. A caller must separately authorize the work and its audience."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review]))

(defn- check [ok]
  (when-not ok (throw (ex-info "External account unavailable" {}))))

(defn- slot [{:keys [person provider address permission]}]
  (str (hasch/uuid [person provider address permission])))

(defn- store [root key organization-id offer]
  (let [id (slot offer)
        {:keys [read! write!]} (private/snapshot root key (str "connection-" id ".sealed")
                                                (str "connection/v1/" organization-id "/" id))
        ;; Keep only the public binding and revision in memory between uses.
        current (atom (dissoc (read!) :credential))]
    (assoc offer :id id :read! read! :current current
           :save! (fn [grant]
                    (try (write! grant)
                         (reset! current (dissoc grant :credential))
                         (catch Exception e (reset! current nil) (throw e)))))))

(defn service
  "Each trusted adapter offers one permission with a versioned :binding,
   a browser sign-in (:begin, :callback-state, :complete!) and :open! for verified use.
   Network calls and human decisions never hold the host fence."
  [{:keys [fence organization reviewers origin organization-id wake!] :as host}
   root key offers]
  (when (seq offers)
    (check (and root key organization-id (.startsWith ^String (or origin "") "https://")
                (apply distinct? (map slot offers))
                (every? #(contains? reviewers (:person %)) offers)))
    (let [entries (into {} (for [offer offers] [(slot offer) (store root key organization-id offer)]))
          pending (atom {})
          redirect (str origin "/connections/callback")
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
                  (let [g (grant (get entries (slot target)))]
                    (when (= (:subject target) (:subject g)) (:revision g)))))
              (open! [entry rev allowed?]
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
                      ((:save! entry) nil)
                      (wake! (:person entry)))
                    (check (valid?))
                    (:transport result))))
              (settings [actor]
                (locking fence
                  (not-empty
                   (mapv (fn [entry]
                           (let [g (grant entry)]
                             (cond-> (select-keys entry [:id :label :address :description])
                               g (assoc :revision (:revision g)))))
                         (filter #(= actor (:person %)) (vals entries))))))
              (change! [actor live? {:keys [id action revision] :as data}]
                (let [{:keys [person begin save!] :as entry} (get entries id)]
                  (check (and (= actor person) (live?)
                              (= (set (keys data)) (if (= action :connect) #{:action :id} #{:action :id :revision}))))
                  (case action
                    :connect
                    (review/decide! host actor
                      #(when (and (live?) (not (grant entry)))
                         {:epoch (epoch actor) :id id
                          :display (assoc (select-keys entry [:label :address :description])
                                          :action "external-account-v1")})
                      (fn [{:keys [epoch]}]
                        (let [cookie (str (random-uuid))
                              state (str (random-uuid))
                              {:keys [url challenge]} (begin redirect state)]
                          (swap! pending assoc actor {:cookie cookie :state state :entry entry :epoch epoch
                                                      :challenge challenge :live? live? :until (+ (now) 300000)})
                          {:url url :cookie cookie})))
                    :remove
                    (locking fence
                      (check (and revision (live?) (= revision (:revision (grant entry)))))
                      (save! nil)
                      (wake! actor)
                      {:changed true})
                    :check (do (open! entry revision live?) {:checked revision}))))
              (finish! [cookie query]
                (try
                  (let [[actor {:keys [state entry challenge live? until] generation :epoch}]
                        (locking fence
                          (when (seq cookie)
                            (some (fn [[actor attempt]]
                                    ;; A late redirect carries the newest browser cookie.
                                    (when (and (= cookie (:cookie attempt))
                                               (= (:state attempt) ((get-in attempt [:entry :callback-state]) query)))
                                      (swap! pending update actor dissoc :cookie :challenge)
                                      [actor attempt]))
                                  @pending)))
                        valid? #(locking fence
                                  (and actor (= state (get-in @pending [actor :state]))
                                       (< (now) until) (live?) (= generation (epoch actor)) (not (grant entry))))]
                    (check actor)
                    (try
                      (check (valid?))
                      (let [{:keys [subject credential]}
                            ((:complete! entry) redirect state challenge query valid?)]
                        (locking fence
                          (check (and subject credential (valid?)))
                          ((:save! entry) {:revision (str (random-uuid)) :binding (:binding entry)
                                           :epoch generation :subject subject :credential credential})
                          (wake! actor)
                          true))
                      (finally
                        (locking fence
                          (when (= state (get-in @pending [actor :state])) (swap! pending dissoc actor))))))
                  (catch Exception _ false)))]
        (doseq [entry (vals entries) :when (and @(:current entry) (not (grant entry)))]
          ((:save! entry) nil))
        {:settings settings :change! change! :finish! finish! :revision revision
         ;; A host-selected consumer can bind the verified identity during
         ;; review, even if it has no previously imported copy to match.
         :current (fn [target]
                    (locking fence
                      (some-> (get entries (slot target)) grant (select-keys [:subject :revision]))))
         :transport (fn [target rev allowed?]
                      (check (and rev (= rev (revision target))))
                      (open! (get entries (slot target)) rev allowed?))}))))
