(ns is.simm.desktop.operations
  "One local workspace. The supervisor binds subjects and the intake owner.
   Clients cannot select a tenant, wallet, interpreter, source or writer."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]
            [clojure.string :as str]
            [dvergr.discourse :as d]
            [dvergr.room.delivery :as delivery]
            [dvergr.resource :as r]
            [dvergr.room.ownership :as own]
            [hasch.core :as hasch]
            [is.simm.desktop.directory :as directory]
            [is.simm.memory :as memory]
            [is.simm.intake.host :as intake]
            [is.simm.rooms.journal :as journal]))

(def text-field {:type "string" :minLength 1 :maxLength 4000})
(def id-field {:type "string" :format "uuid"})
(defn object [properties required]
  {:type "object" :properties properties :required required :additionalProperties false})

(def study
  (json/read-value (io/resource "is/simm/desktop/warehouse.json")
                   (json/object-mapper {:decode-key-fn true})))

(defn- evidence [{:keys [scenario budget study-id]}]
  (when (= study-id (:sha256 study))
    (first (for [s (:states study) :when (= scenario (:name s))
                 p (:plans s) :when (== budget (:budget p))]
             (assoc p :baseline (:reference-budget s) :draws (:draws study))))))

(def ^:private operations
  {:create-room ["Create a private room with its own Memory. Optional parent groups rooms without sharing access." :admin
                 {:command id-field :parent text-field :title (assoc text-field :maxLength 80)
                  :basis {:type "integer" :minimum 0}} [:command :title :basis]]
   :link-memory ["Attach read-only, detach or select a private room's default Memory." :admin
                 {:command id-field :destination text-field :memory text-field
                  :mode {:type "string" :enum ["attach" "detach" "default"]}
                  :basis {:type "integer" :minimum 0}} [:command :destination :memory :mode :basis]]
   :document ["Read a checklist via a current room attachment." :read
              {:memory text-field :generation {:type "integer" :minimum 1}} [:room :memory :generation]]
   :list ["Observe enquiries and their history." :read {:after {:type "integer" :minimum 0}} []]
   :assess ["Submit a fictional enquiry or a correction for metered assessment." :assess
            {:event id-field :case id-field :revision id-field
             :fields (object (zipmap [:name :contact :summary] (repeat (assoc text-field :minLength 0))) [])} [:event :fields]]
   :decide ["Record a human intake decision. No mail is sent." :decide
            {:command id-field :case id-field :revision id-field
             :decision {:type "string" :enum ["approved" "rejected"]}} [:command :case :revision :decision]]
   :workspace ["Read the team conversation, checklist, proposals and evidence." :read {} []]
   :receipt ["Check your own team command after an interruption." :read {:command id-field} [:command]]
   :post ["Post to the shared team room." :contribute {:command id-field :text text-field} [:command :text]]
   :propose ["Propose a complete replacement for the current checklist." :contribute
             {:command id-field :text text-field :basis {:type "integer" :minimum 0}} [:command :text :basis]]
   :study ["Read the recorded synthetic warehouse study." :read {} []]
   :experiment ["Save a candidate from the study, optionally branching from a prior candidate." :contribute
                {:command id-field :study-id text-field :parent id-field
                 :scenario {:type "string" :enum (mapv :name (:states study))}
                 :budget {:type "integer" :minimum 0}} [:command :study-id :scenario :budget]]
   :resolve ["Approve or reject a pending proposal. No campaign is launched." :decide
             {:command id-field :proposal id-field :decision {:type "string" :enum ["approved" "rejected"]}}
             [:command :proposal :decision]]
   :import ["Assess the pinned synthetic email once." :assess {} []]
   :access ["Change the demo colleague's workspace membership." :admin
            {:command id-field :enabled {:type "boolean"} :basis {:type "integer" :minimum 0}}
            [:command :enabled :basis]]})

(def room-ops #{:document :workspace :post :propose :resolve :receipt})

(def catalog
  (reduce #(assoc-in %1 [%2 2 :room] {:type "string" :minLength 1 :maxLength 64})
          (assoc operations :rooms ["List accessible rooms." :read {} []]) room-ops))

(defn- valid? [{:keys [type format enum properties required minimum minLength maxLength]} v]
  (case type
    "object" (and (map? v) (every? #(contains? v %) required)
                  (every? (fn [[k value]] (when-let [spec (properties k)] (valid? spec value))) v))
    "string" (and (string? v) (or (= 0 minLength) (not (str/blank? v))) (<= (count v) (or maxLength 4000))
                  (or (not= format "uuid") (= v (str (parse-uuid v))))
                  (or (nil? enum) (some #{v} enum)))
    "integer" (and (integer? v) (<= minimum v Long/MAX_VALUE))
    "boolean" (boolean? v)
    false))

(defn tools [allowed?]
  (for [[op [description action props required]] catalog :when (allowed? action)]
    {:name (str "simmis_" (name op)) :description description
     :inputSchema (object props required)}))

(defn- fold [state {:keys [op command proposal decision enabled text position] :as row}]
  (let [s (-> state (assoc :position position) (assoc-in [:receipts command] row))]
    (case op
      (:create-room :link-memory) (update s :catalog directory/change row)
      :access (assoc s :enabled enabled :generation position)
      :propose (assoc-in s [:pending command] row)
      :experiment (-> s (assoc-in [:experiments command] row) (assoc-in [:pending command] row))
      :resolve (let [candidate (get-in s [:pending proposal])]
                 (cond-> (update s :pending dissoc proposal)
                   (= :experiment (:op candidate)) (assoc-in [:experiments proposal :review] row)
                   (and (= :propose (:op candidate)) (= decision :approved)) (assoc :page (:text candidate) :basis position)))
      s)))

(def initial {:position 0 :generation 0 :enabled true :basis 0 :pending {}
              :page "Confirm contact details and a preferred callback time before review."})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- record! [{:keys [state notify!] :as host} actor {:keys [op command basis proposal decision] :as cmd}]
  (let [s @state
        request (assoc cmd :actor actor)
        prior (get-in s [:receipts command])]
    (if prior
      (do (require! (= request (dissoc prior :position :evidence :native)) :conflict)
          (own/transact! (:conn host) (:ticket host) [])
          {:receipt prior})
      (do
        (case op
          (:create-room :link-memory) nil ; directory/change validates before append
          :propose (require! (= basis (:basis s)) :stale)
          :experiment (require! (and (evidence cmd)
                                     (or (nil? (:parent cmd))
                                         (get-in s [:experiments (:parent cmd)]))) :invalid)
          :access (require! (= basis (:generation s)) :stale)
          :resolve (let [candidate (get-in s [:pending proposal])]
                     (require! (and candidate (or (= :experiment (:op candidate)) (= decision :rejected) (= (:basis s) (:basis candidate)))) :stale)))
        (try {:receipt (journal/record! host fold (cond-> request
                                                   (= op :create-room) (assoc :native (str (random-uuid)))
                                                   (= op :experiment) (assoc :evidence (evidence cmd))))}
             (finally (notify!)))))))

(defn- message [control command]
  (first (d/messages control {:thread-root-id (hasch/uuid [::post command]) :limit 1})))

(defn- post! [{:keys [control notify!]} actor {:keys [command text]}]
  (let [id (hasch/uuid [::post command])
        prior (message control command)
        sender (keyword actor)]
    (if prior
      (require! (= [sender text] [(:from prior) (:content prior)]) :conflict)
      (do (d/post! control (assoc (d/message sender :team text) :id id :thread-root-id id))
          (notify!)))
    {:receipt {:command command :message (str id)}}))

(def mail {:source "demo-mail/inbox/001" :revision "1"
           :fields {:name "Priya Example" :contact "priya@example.invalid"
                    :summary "I live in Toronto. Could we schedule a consultation about extending my work permit? I prefer an afternoon call."}})

(defn- mail-id [owner] (str (hasch/uuid [::source owner (:source mail) (:revision mail)])))

(defn- observe [{:keys [state control run owner people]}]
  (let [s @state]
    (cond-> (assoc (select-keys s [:page :basis :generation :enabled])
           :journal-position (:position s) :chat-limit 50
           :pending (->> (:pending s) vals (filter #(= :propose (:op %))) (sort-by :position) vec)
           :experiments (vec (sort-by :position > (vals (:experiments s))))
           :people people
           :recent (vec (take-last 12 (sort-by :position (remove #(#{:create-room :link-memory} (:op %)) (vals (:receipts s))))))
           :chat (into [] (comp (filter #(= :team (:to %)))
                                (map (fn [{:keys [from id content]}]
                                       {:author (get people (name from)) :id (str id) :text content})))
                       (d/messages control {:limit 50})))
      run (assoc :mail (assoc mail :case (mail-id owner))
                 :units (str (get (r/run-balance control run) intake/unit 0M))))))

(defn can? [{:keys [owner people state delivery]} actor action]
  (and (not @(:closed? delivery)) (contains? people actor)
       (if (= owner actor)
         (contains? #{:read :assess :decide :contribute :admin} action)
         (and (:enabled @state) (contains? #{:read :contribute} action)))))

(defn- basic-rooms [host actor]
  (cond-> []
    (can? host actor :read) (conj "team")
    (and (:studio host) (can? (:studio host) actor :read)) (conj "studio")))

(defn- room-host [host id]
  (case id
    "team" host
    "studio" (:studio host)
    (when-let [lookup (:lookup host)] (lookup id))))

(defn directory-version [host]
  (when-let [studio (:studio host)]
    (when (can? studio (:owner host) :read) (:version (:catalog @(:state studio))))))

(defn- directory-view [host actor]
  (let [admin? (and (can? host actor :admin) (some? (directory-version host)))
        catalog (or (when admin? (some-> host :studio :state deref :catalog))
                    (directory/seed (:owner host)))
        rooms (into (basic-rooms host actor)
                    (filter #(when-let [room (room-host host %)] (can? room actor :read)))
                    (:created catalog))
        scope (directory/scope catalog actor rooms
                               (if admin? 0 (:generation @(:state host))) admin?)]
    {:catalog catalog :scope scope :visible rooms :admin? admin?}))

(defn- describe [host actor]
  (let [{:keys [catalog scope visible admin?]} (directory-view host actor)]
    (directory/describe catalog scope visible admin?)))

(defn- document [host actor {:keys [room memory generation]}]
  (let [{:keys [catalog scope]} (directory-view host actor)
        basis (memory/admit catalog scope room [memory :main] :read)]
    (require! (= generation (:generation basis)) :stale)
    (assoc (select-keys @(:state (room-host host (get-in catalog [:memories memory :source]))) [:page :basis])
           :room room :memory memory :generation generation)))

(defn- execute! [{:keys [dispatch! owner state] :as host} actor op args]
  (locking state
    (try
      (let [[_ action props required] (get catalog op)]
        (require! (and action (can? host actor action)) :denied)
        (let [args (cond-> args
                     (#{:approved :rejected} (:decision args)) (update :decision name))]
          (require! (valid? (object props required) args) :invalid)
          (let [cmd (cond-> (assoc args :op op) (:decision args) (update :decision keyword))
                id (mail-id owner)]
            (case op
              :rooms (describe host actor)
              :document (document host actor cmd)
              :workspace (observe host)
              :receipt (let [prior (get-in @state [:receipts (:command cmd)])]
                         {:recorded (if prior (= actor (:actor prior))
                                        (= (keyword actor) (:from (message (:control host) (:command cmd)))))})
              :post (do (require! (not (contains? (:receipts @state) (:command cmd))) :conflict)
                        (post! host actor cmd))
              :study study
              (:experiment :propose :resolve :access :create-room :link-memory)
              (do (require! (nil? (message (:control host) (:command cmd))) :conflict)
                  (record! host actor cmd))
              :import (let [view (dispatch! owner {:op :list})]
                        (if (or (:error view) (some #(= id (:case %)) (:cases view))) view
                            (dispatch! owner {:op :assess :event id :fields (:fields mail)})))
              :assess (do (require! (not= id (:event cmd)) :invalid)
                          (dispatch! actor cmd))
              :decide (dispatch! actor cmd)
              :list (dispatch! owner cmd)))))
      (catch Exception e {:error (or (:reason (ex-data e)) :unavailable)}))))

(defn invoke! [host actor op args]
  ;; The team monitor orders all admissions with membership changes. The
  ;; selected room owns its journal, receipts, policy and Dvergr message log.
  (locking (:state host)
    (let [admin-op? (#{:create-room :link-memory} op)
          target (cond admin-op? (:studio host)
                       (= :document op) host
                       (= "team" (get args :room "team")) host
                       (some? (directory-version host)) (room-host host (:room args)))]
      (if (and (map? args) target (can? host actor :read)
               (or (not (contains? args :room)) (room-ops op)))
        (let [result (execute! target actor op (if (= :document op) args (dissoc args :room)))]
          (if (and (= op :create-room) (:receipt result))
            (try
              ((:install! host) (:command args) (:title args))
              ((:notify! target))
              result
              (catch Exception _ {:error :unavailable}))
            result))
        {:error :denied}))))

(defn with-workspace [control run owner people dispatch! notify! serve]
  (let [conn (get-in control [:store :conn])
        workflow (hasch/uuid [::workspace owner])]
    (journal/install! conn)
    (own/install! conn)
    (let [ticket (own/acquire! conn workflow (hasch/uuid [::workspace 1]) (own/active @conn workflow))
          state (atom initial)
          delivery (delivery/owner state)
          desk {:ticket ticket :workflow workflow :conn conn}]
      (try
        (reset! state (reduce fold (cond-> initial
                                     (= :desktop-studio (:id control))
                                     (assoc :catalog (directory/seed owner) :page "Record the hypothesis, baseline and evidence for each experiment.")
                                     (and (nil? run) (not= :desktop-studio (:id control)))
                                     (assoc :page "Record the room’s working notes here."))
                              (journal/events desk)))
        (serve (assoc desk :control control :run run :owner owner :people people
                      :state state :delivery delivery
                      :dispatch! dispatch! :notify! notify!))
        (finally (delivery/close! delivery #(journal/release! desk)))))))
