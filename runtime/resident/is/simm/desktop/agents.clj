(ns is.simm.desktop.agents
  "Owner-defined local personas, room assignments and human-post attention."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.room.continuation :as continuation]
            [dvergr.room.resident :as resident]
            [hasch.core :as hasch]
            [is.simm.desktop.speaker :as speaker]))

(def source (slurp (io/resource "is/simm/desktop/assistant.sci")))
(def program (continuation/source-id source))
(def policies ["mention" "always" "manual"])
(def personas ["secretary" "researcher" "reviewer"])
(defn personal [actor] (str (hasch/uuid [::personal actor])))
(defn notes [actor] (str (hasch/uuid [::notes actor])))
(defn default-agent [actor]
  {:command (str (hasch/uuid [::var actor])) :basis 0 :handle "var" :name "Vár"
   :persona "secretary" :policy "always"})

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn install! [conn]
  (when-not (dh/entity @conn [:db/ident :simmis.assignment/id])
    (dh/transact conn
      (mapv (fn [[k t]]
              (cond-> {:db/ident k :db/cardinality :db.cardinality/one :db/valueType t}
                (= k :simmis.assignment/id) (assoc :db/unique :db.unique/identity)))
            {:simmis.assignment/id :db.type/uuid :simmis.assignment/actor :db.type/keyword
             :simmis.assignment/agent :db.type/uuid :simmis.assignment/owner :db.type/string
             :simmis.assignment/handle :db.type/string :simmis.assignment/name :db.type/string
             :simmis.assignment/persona :db.type/string :simmis.assignment/program :db.type/uuid
             :simmis.assignment/policy :db.type/string :simmis.assignment/active :db.type/boolean
             :simmis.assignment/removed :db.type/boolean}))))

(defn prepare [{:keys [roster agent-version]} {:keys [op actor handle name persona agent basis] :as row}]
  (check (= basis agent-version) :stale)
  (case op
    :add-agent
    (let [handle (str/lower-case handle)]
      (check (and (re-matches #"[a-z][a-z0-9-]{0,30}" handle)
                  (not (#{"guide" "owner" "colleague" "team" "everyone"} handle))
                  (not (re-find #"[\p{Cntrl}]" name))) :invalid)
      (check (< (count (remove :removed (vals roster))) 16) :invalid)
      (check (not-any? #(and (not (:removed %)) (= (:handle %) (str "@" handle))) (vals roster)) :conflict)
      (assoc row :program program :identity (hasch/uuid [::agent actor handle name persona])))
    :set-agent
    (do (check (and (get roster agent) (not (get-in roster [agent :removed]))) :invalid)
        row)))

(defn- endpoint [id] (keyword (str "agent-" id)))

(defn change [s {:keys [op actor command position agent policy handle name persona identity program]}]
  (let [id (if (= op :add-agent) command agent)]
    (-> s
        (assoc :agent-version position)
        (update-in [:roster id]
                   (fn [prior]
                     (if prior
                       (cond-> (assoc prior :active (boolean (some #{policy} policies)))
                         (= policy "remove") (assoc :removed true)
                         (some #{policy} policies) (assoc :policy policy))
                       {:id id :actor (endpoint id) :identity identity :owner actor :program program
                        :handle (str "@" (str/lower-case handle)) :name name :persona persona
                        :active true :policy policy}))))))

(defn projection [s {:keys [op command agent]}]
  (when (#{:add-agent :set-agent} op)
    (let [id (or agent command)
          a (get-in s [:roster id])]
      [{:simmis.assignment/id (parse-uuid id) :simmis.assignment/agent (:identity a)
        :simmis.assignment/owner (:owner a) :simmis.assignment/program (:program a)
        :simmis.assignment/actor (:actor a) :simmis.assignment/name (:name a)
        :simmis.assignment/persona (:persona a) :simmis.assignment/handle (:handle a)
        :simmis.assignment/active (:active a) :simmis.assignment/removed (boolean (:removed a))
        :simmis.assignment/policy (:policy a)}])))

(defn visible [s]
  (->> (:roster s) vals (remove :removed) (sort-by :handle)
       (mapv #(-> % (dissoc :owner :actor) (update :identity str) (update :program str)))))

(defn members [owner people enabled]
  (mapv (fn [[id label]]
          (let [owner? (= id owner)]
            {:name label :actor id :handle (if owner? "@owner" "@colleague")
             :role (if owner? :owner :contributor) :active (or owner? enabled)}))
        (sort-by val people)))

(defn attention [s members text]
  ;; Only standalone tokens. A manual assignment needs an explicit /ask.
  (let [mentions (into #{} (map (comp str/lower-case second))
                       (re-seq #"(?:^|\s)(@[A-Za-z][A-Za-z0-9-]*)(?=$|[\s,:!?])" text))
        ask (some-> (re-find #"(?i)^\s*/ask\s+(@[a-z][a-z0-9-]*)(?=$|[\s,:])" text) second str/lower-case)
        roster (remove :removed (vals (:roster s)))
        by-handle (into {} (map (juxt :handle identity)) roster)
        parties (group-by :handle (concat roster (filter :active members) [{:handle "@guide" :actor :guide}]))]
    (check (every? #(= 1 (count (parties %))) mentions) :unknown-mention)
    (when (re-find #"(?i)^\s*/ask(?:\s|$)" text) (check (by-handle ask) :invalid))
    (doseq [handle mentions :let [a (by-handle handle)] :when a]
      (check (:active a) :paused))
    {:mentions mentions
     :audience (into #{} (map (comp keyword :actor first parties)) mentions)
     :targets (into #{} (keep (fn [{:keys [actor policy handle active]}]
                                (when (and active (or (= "always" policy) (= handle ask)
                                                      (and (= "mention" policy) (mentions handle))))
                                  actor))) roster)}))

(defn respond! [control parent {:keys [actor program persona active]}]
  (let [id (hasch/uuid [::reply (:id control) (:id parent) actor])]
    (if-let [prior (speaker/lookup-message control id)]
      (check (= [actor :team (:id parent)] ((juxt :from :to :in-reply-to) prior)) :conflict)
      (do
        (check active :paused)
        (check (= program (continuation/source-id source)) :unavailable)
        (let [worker (resident/open! {:source source :timeout-ms 5000
                                      :grant {:room (:id control) :actor actor :operations {}}
                                      :validate-result! #(check (and (string? %) (<= 1 (count %) 1000)) :invalid)})]
          (try
            (let [answer (resident/step! worker {:id (:id parent) :content (:content parent) :persona persona})]
              (d/post! control (assoc (d/reply actor :team answer parent
                                               {:role :assistant :object {:kind ::local :id program}}) :id id)))
            (finally (resident/close! worker))))))))
