(ns is.simm.desktop.notebook
  "Private document SCI. A stable command records admission before execution.
   An interrupted admission never implies permission to evaluate again."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.room.ownership :as own]
            [dvergr.sandbox :as sandbox]
            [hasch.core :as hasch])
  (:import [com.vladsch.flexmark.parser Parser]
           [com.vladsch.flexmark.ast FencedCodeBlock]))

(def ^:private parser (delay (.build (Parser/builder))))

(defn units [path text]
  (let [unit (fn [offset code]
               {:offset offset :id (str (hasch/uuid [path offset code])) :code code})]
    (cond
      (re-find #"(?i)\.(clj|cljc|bb)$" path) [(unit 0 text)]
      (re-find #"(?i)\.(md|markdown)$" path)
      (into [] (keep (fn [node]
                       (when (and (instance? FencedCodeBlock node)
                                  (contains? #{"clojure" "clj"} (str/trim (str (.getInfo ^FencedCodeBlock node))))
                                  (pos? (.length (.getClosingMarker ^FencedCodeBlock node))))
                         (assoc (unit (.getStartOffset ^FencedCodeBlock node)
                                      (str (.getContentChars ^FencedCodeBlock node)))
                                :end (.getEndOffset ^FencedCodeBlock node)))))
            (.getDescendants (.parse ^Parser @parser text)))
      :else [])))

(def ^:private schema
  [{:db/ident :notebook/id :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one
    :db/unique :db.unique/value}
   {:db/ident :notebook/request :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :notebook/actor :db/valueType :db.type/string :db/cardinality :db.cardinality/one :db/index true}
   {:db/ident :notebook/result :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :notebook/source :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])

(defn- check [v reason]
  (when-not v (throw (ex-info (name reason) {:reason reason}))))

(defn- installed? [db] (d/entity db [:db/ident :notebook/id]))

(defn- record [desk row]
  (let [command (str (:notebook/id row))]
    (merge {:command command}
           (edn/read-string (:notebook/source row))
           (if-let [result (:notebook/result row)]
             (edn/read-string result)
             {:status (if (= command (:command @(:notebook desk))) :running :interrupted)}))))

(defn history [{:keys [conn] :as desk} actor]
  (let [db @conn]
    (if (installed? db)
      (mapv #(record desk (d/entity db (:e %)))
            (take 5 (take-while #(and (= :notebook/actor (:a %)) (= actor (:v %)))
                                (d/rseek-datoms db :avet :notebook/actor actor Long/MAX_VALUE))))
      [])))

(defn lookup [{:keys [conn] :as desk} actor command]
  (let [db @conn
        row (when (installed? db) (d/entity db [:notebook/id (parse-uuid command)]))]
    (if (= actor (:notebook/actor row))
      {:recorded true :execution (record desk row)}
      {:recorded false})))

(defn- evaluate [room actor code authorize!]
  (try
    (let [r (binding [*print-level* 8 *print-length* 100]
              (sandbox/eval-document! room actor code
                                      {:authorize! authorize! :timeout-ms 3000
                                       :output-limit 4000 :realize? true}))]
      (cond-> (assoc (select-keys r [:value :stdout :stderr :session-quarantined?
                                     :value-truncated? :stdout-truncated? :stderr-truncated?])
                     :status (if (:success r) :complete :failed))
        (:error r) (assoc :message (apply str (take 500 (get-in r [:error :message]))))))
    (catch Exception _ {:status :failed :message "Document session unavailable."})))

(defn submit! [{:keys [control conn ticket notebook notify!] :as desk} actor
               {:keys [command] :as request} resolve! authorize!]
  (locking notebook
    (let [id (parse-uuid command)
          digest (hasch/uuid [actor request])
          prior (when (installed? @conn) (d/entity @conn [:notebook/id id]))]
      (if prior
        (check (= digest (:notebook/request prior)) :conflict)
        (let [_ (check (nil? (:command @notebook)) :busy)
              {:keys [code] :as source} (resolve!)]
          (check (and (string? code) (not (str/blank? code)) (<= (count code) 32768)) :invalid)
          (own/transact! conn ticket
                         (conj (if (installed? @conn) [] schema)
                               {:notebook/id id :notebook/request digest :notebook/actor actor
                                :notebook/source (pr-str (assoc source :created (System/currentTimeMillis)))}))
          (swap! notebook assoc :command command)
          (let [worker (future
                         (try
                           (let [result (evaluate control actor code authorize!)]
                             (own/transact! conn ticket
                                            [{:db/id [:notebook/id id] :notebook/result (pr-str result)}]))
                           ;; Durable admission with no result is interrupted.
                           ;; A retry can inspect it, never re-enter the session.
                           (catch Exception _ nil)
                           (finally
                             (swap! notebook dissoc :command)
                             (notify!))))]
            (swap! notebook assoc :worker worker))
          (notify!)))
      {:receipt {:command command}})))
