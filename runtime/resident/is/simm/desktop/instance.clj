(ns is.simm.desktop.instance
  "One running organization: its people, every room of theirs, and their
   Memories. Rooms open the same way whether they existed at the start or are
   created while running."
  (:require [is.simm.desktop.access :as access]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.rooms :as rooms]))

(defn- grants
  "The money a room starts with. Configured grants for this room win. Otherwise
   it gets the budget of its kind once, which may be none."
  [{:keys [budgets grants]} {:keys [id home?]}]
  (or (get grants id)
      (let [amount (get budgets (if home? :home :project) 0)]
        (if (pos? amount) [{:id :initial :microdollars amount}] []))))

(defn- add-assistant! [host {:keys [id owner home?]} desk]
  (when (and home? (zero? (:agent-version @(:state desk))))
    ;; The registry does not list this room yet, so nobody else can reach it
    ;; and it needs no order with other commands.
    (let [reply (ops/invoke! (assoc host :fence (Object.) :lookup {id desk} :desks (constantly {id desk}))
                             owner :add-agent (assoc (agents/default-agent owner) :room id))]
      (when-not (:receipt reply)
        (throw (ex-info "Personal assistant initialization failed" reply))))))

(defn with-instance
  "Open everything under `path` and call `serve` with the host that
   `operations/invoke!` takes. Options:
   :organization  its database, by default the one of the Dvergr home
   :wake!         called with a person's id when something they see changed
   :budgets       {:home :project} starting money of new rooms, in microdollars
   :grants        {room-id [{:id :microdollars}]} for particular rooms
   :luna? :models :preferences  the models every room may use"
  [path {:keys [organization wake! luna? models preferences] :or {wake! (constantly nil)} :as options} serve]
  (let [organization (or organization (organization/open!))
        runtime (atom nil)
        drive! (fn [desk id clock] (when-let [host @runtime] (ops/drive-wiki! host desk id clock)))]
    (files/with-stores path
      (fn [file-conn]
        (let [base {:organization organization :fence (Object.) :file-conn file-conn
                    :template (bootstrap/prepare!) :history-pages (atom [])
                    :notify! #(run! (comp wake! str) (keys (organization/names @organization)))}
              with-desk
              (fn [control {:keys [id memory] :as room} ready!]
                ;; Bound on the thread that opens and owns this room.
                (binding [allowance/*grants* (grants options room)
                          turn/*live?* luna? turn/*extra-models* (vec models)
                          turn/*preferences* (or preferences {})]
                  (ops/with-workspace control
                    {:organization organization :room room :drive-wiki! drive! :fence (:fence base)
                     :notify! #(run! (comp wake! :actor) (access/members {:organization organization :room-id id}))}
                    (fn [desk]
                      (let [desk (assoc desk :source (bootstrap/ensure! (file-conn memory) id nil))]
                        (add-assistant! base room desk)
                        (ready! desk))))))]
          (rooms/with-registry path with-desk
            (fn [registry]
              (let [host (merge base registry)]
                (doseq [room (organization/rooms @organization)] (ops/open-room! host (:id room)))
                (ops/with-memory-tools host
                  (fn []
                    (reset! runtime host)
                    (try (serve host) (finally (reset! runtime nil)))))))))))))
