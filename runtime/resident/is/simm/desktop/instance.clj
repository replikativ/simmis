(ns is.simm.desktop.instance
  "One running organization: its people, every room of theirs, and their
   Memories. Rooms open the same way whether they existed at the start or are
   created while running."
  (:require [dvergr.room.capacity :as capacity]
            [dvergr.runtime.memory :as memory]
            [hasch.core :as hasch]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.batches :as batches]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.rooms :as rooms]
            [is.simm.desktop.usage :as usage]
            [is.simm.desktop.worlds :as worlds]))

(defn- add-assistant! [host {:keys [id owner home?]} desk]
  (when (and home? (zero? (:agent-version @(:state desk))))
    ;; The registry does not list this room yet, so nobody else can reach it
    ;; and it needs no order with other commands.
    (let [reply (ops/invoke! (assoc host :fence (Object.) :lookup {id desk} :desks (constantly {id desk}))
                             owner :add-agent (assoc (agents/default-agent owner) :room id))]
      (when-not (:receipt reply)
        (throw (ex-info "Personal assistant initialization failed" reply))))))

(defn- start-model!
  "Choose the model a new room starts with, once. The owner's later choice
   stands, and so does Off. A model that is not offered leaves the room without
   one, which the room says when somebody asks an agent."
  [host {:keys [id owner start-model]} desk]
  (when (and start-model (zero? (:model-version @(:state desk) 0))
             (some #{start-model} (get-in desk [:models :routes])))
    (ops/invoke! (assoc host :fence (Object.) :lookup {id desk} :desks (constantly {id desk}))
                 owner :set-room-model
                 {:room id :command (str (hasch/uuid [::start-model id])) :basis 0 :route start-model})))

(defn- show-memory-levels!
  "Show the people of a room when its code runs low on memory, and when it has
   enough again. Returns what ends that."
  [desks]
  (let [key (Object.)]
    (capacity/on-level! key
      (fn [{:keys [room]}]
        (doseq [{:keys [control notify!]} (vals (desks)) :when (= (:id room) (:id control))]
          (notify!))))
    #(capacity/on-level! key nil)))

(defn- count-usage!
  "Write down what the open rooms use of this server. Returns what ends that."
  [organization desks]
  (usage/start! organization
                {:spent programs/spent
                 :rooms (fn []
                          (for [{:keys [control room-id] :as desk} (vals (desks))
                                :let [world (:ctx control) account (capacity/account world)] :when account]
                            {:account account :room (access/id room-id) :person (access/id (access/owner desk))
                             :code (get-in (memory/status world) [:heap :held])}))}))

(defn with-instance
  "Open everything under `path` and call `serve` with the host that
   `operations/invoke!` takes. Options:
   :organization  its database, by default the one of the Dvergr home
   :wake!         called with a person's id when something they see changed
   :wake-post!    optional narrower wake with person and room for plain posts
   :room-dispatch?  share Spindel dispatch across rooms, one account per room
   :draft-checks  approved local checkers by [room-id memory-id path]
   :credit :allowance  what a new instance starts with, in microdollars: the
                  company's credit and what each person may spend of it a month
   :luna? :models :preferences  the models every room may use"
  [path {:keys [organization wake! wake-post! luna? models preferences] :or {wake! (constantly nil)} :as options} serve]
  (let [organization (or organization (organization/open!))
        runtime (atom nil)
        drive! (fn [desk id clock] (when-let [host @runtime] (ops/drive-wiki! host desk id clock)))]
    (credit/start! organization (select-keys options [:credit :allowance]))
    (files/with-stores path {:name-of (partial organization/person-name organization)}
     (fn [file-conn]
      (branches/with-service file-conn (map str (organization/git-memories @organization))
       (fn [branches]
        (let [base {:calendar-gaps (atom nil)
                    :batches (batches/service path)
                    :worlds (worlds/service (str path "/simulations")) :screens (str (java.io.File. (str path) "screens"))
                    :organization organization :fence (Object.) :file-conn file-conn :branches branches
                    :existing-memory #(file-conn % :existing)
                    :model-preparations (java.util.concurrent.Semaphore. 4)
                    :draft-checks (:draft-checks options)
                    :routes (turn/offered luna? models)
                    :template (bootstrap/prepare!) :history-pages (atom [])
                    :notify! #(run! (comp wake! str) (keys (organization/names @organization)))}
              with-desk
              (fn [control {:keys [id memory] :as room} ready!]
                ;; Bound on the thread that opens and owns this room.
                (binding [turn/*live?* luna? turn/*extra-models* (vec models)
                          turn/*preferences* (or preferences {})]
                  (let [wake-members! (fn [wake]
                                        (run! (comp wake :actor) (access/members {:organization organization :room-id id})))]
                    (ops/with-workspace control
                      {:screens (:screens base) :organization organization :branches branches
                       :file-conn file-conn :room room :drive-wiki! drive! :fence (:fence base)
                       :notify! #(wake-members! wake!)}
                      (fn [desk]
                        (let [desk (cond-> (assoc desk :source (bootstrap/ensure! (file-conn memory) id nil))
                                     wake-post! (assoc :notify-post! #(wake-members! (fn [actor] (wake-post! actor id)))))]
                          (add-assistant! base room desk)
                          (start-model! base room desk)
                          (ready! desk)))))))]
          (rooms/with-registry path (assoc base :room-dispatch? (:room-dispatch? options)) with-desk
            (fn [registry]
              (let [host (merge base registry)]
                (doseq [room (organization/rooms @organization)] (ops/open-room! host (:id room)))
                (ops/finish-erasures! host)
                (ops/with-memory-tools host
                  (fn []
                    (reset! runtime host)
                    (let [end! (show-memory-levels! (:desks host)) end-usage! (count-usage! organization (:desks host))]
                      (try (ops/with-experiment-supervision host serve)
                           (finally
                             (end!)
                             (end-usage!)
                             (reset! runtime nil)
                             (try (batches/close! (:batches base))
                                  (finally (worlds/close! (:worlds base)))))))))))))))))))
