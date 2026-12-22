(ns is.simm.desktop.access
  "Local organization. The host supplies enrolled accounts and the immutable
   owner. Named relationship changes share the workspace journal transaction."
  (:require [datahike.api :as dh]
            [hasch.core :as hasch]))

(defn install! [conn]
  (when-not (dh/entity @conn [:db/ident :simmis.edge/id])
    (dh/transact conn
      (mapv (fn [[k t]]
              (cond-> {:db/ident k :db/cardinality :db.cardinality/one :db/valueType t}
                (= k :simmis.edge/id) (assoc :db/unique :db.unique/identity)))
            {:simmis.edge/id :db.type/uuid :simmis.edge/subject :db.type/string
             :simmis.edge/relation :db.type/string :simmis.edge/active :db.type/boolean
             :simmis.edge/revision :db.type/long :simmis.edge/grantor :db.type/string}))))

(defn projection [_ {:keys [op actor subject relation enabled position]}]
  (when (= :membership op)
    [{:simmis.edge/id (hasch/uuid [::edge subject relation])
      :simmis.edge/subject subject :simmis.edge/relation relation
      :simmis.edge/active enabled :simmis.edge/revision position :simmis.edge/grantor actor}]))

(defn apply-change [s {:keys [subject relation enabled position]}]
  (assoc-in s [:relationships subject relation] {:active enabled :revision position}))

(defn active? [s subject relation]
  (get-in s [:relationships subject relation :active] (contains? #{"organization" "direct"} relation)))

(defn epoch [s subject]
  (get-in s [:relationships subject "organization" :revision] 0))

(defn revision [s subject]
  (reduce max 0 (map :revision (vals (get-in s [:relationships subject])))))

(defn paths [s subject]
  (when (active? s subject "organization")
    (filterv #(active? s subject %) ["direct" "team"])))

(defn member? [s subject] (boolean (seq (paths s subject))))

(defn organization? [{:keys [state people delivery]} actor]
  (and (not @(:closed? delivery)) (contains? people actor) (active? @state actor "organization")))

(defn can? [{:keys [owner state limited?] :as host} actor action]
  (and (organization? host actor)
       (or (= action :signed-in)
           (and (= action :manage-policy) (= actor (:operator host)))
           (if (= owner actor)
             (if limited?
               (contains? #{:read :contribute :manage-agents} action)
               (contains? #{:read :assess :decide :contribute :admin :manage-agents} action))
             (and (member? @state actor) (contains? #{:read :contribute} action))))))

(defn grant-policy [s]
  (get s :grant-policy {:frozen false :basis 0}))

(defn roster [{:keys [owner people state]}]
  (let [s @state]
    (mapv (fn [[id label]]
            {:subject id :name label :basis (max (revision s id) (:basis (grant-policy s)))
             :frozen (:frozen (grant-policy s))
             :organization (active? s id "organization")
             :direct (active? s id "direct") :team (active? s id "team")})
          (sort-by val (dissoc people owner)))))

(defn validate! [{:keys [owner people]} s {:keys [subject basis enabled]}]
  (when (or (= owner subject) (not (contains? people subject)))
    (throw (ex-info "Unknown or protected subject" {:reason :denied})))
  (when (and enabled (:frozen (grant-policy s)))
    (throw (ex-info "Membership grants paused" {:reason :denied})))
  (when-not (= basis (max (revision s subject) (:basis (grant-policy s))))
    (throw (ex-info "Membership changed" {:reason :stale}))))
