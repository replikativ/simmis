(ns is.simm.desktop.programs
  "Python and Node for the agents of a room, on the files of its Memories.

   They run in Dvergr's jail (`dvergr.intake.jail`): a program sees the Memory that it
   is started in as the Run has it, and no keys. A server with a keeper (`keep-in!`) runs them
   in machines, in which they go on: for the next command, for the next Run in the workspace,
   and with a copy of their own in a fork. They reach outside what the owner of the room
   chose. On other servers bubblewrap runs each program once, without a network, and packages
   come from their registries in a step of its own.

   They run on the server that everybody shares. So an admin allows them first, and
   then the owner of a room chooses some. What a Run started is remembered until its
   changes are proposed, see `ran`."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [dvergr.agent.workspace :as ws]
            [dvergr.intake.jail :as jail]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.organization :as organization]
            [org.replikativ.spindel.core :as sp])
  (:import [java.io File IOException]))

(def ^:private kits
  {"python" {:needs "python3" :commands ["python3" "python" "pip" "pip3" "pytest" "ruff" "mypy"]
             :note "python, pip and pytest"}
   "node" {:needs "node" :commands ["node" "npm" "npx"]
           :note "node, npm and npx"}})

(defn- works? [& command]
  (try (zero? (:exit (apply shell/sh command))) (catch IOException _ false)))

(defonce ^:private keeper (atom nil))

(defn keep-in!
  "Run the programs of all rooms in machines, nil to end that. `k` has

     :settings   (fn [world options]), the `:run` and `:once` of Dvergr's settings (`jail/register!`).
                 The option `:network` is a function that answers what its programs may reach now, a
                 policy of `dvergr.intake.network`
     :session    (fn [world]), what its programs stand at now, a value
     :continue!  (fn [world session]), lets those of a world go on from there
     :save!      (fn [world name]), keeps what they stand at for after a restart
     :load!      (fn [world name]), lets those of a world go on from there, if there is anything
     :forget!    (fn [name]), gives that up
     :end!       (fn [world]), ends the programs of its room and forks
     :memory     bytes that they may hold in a room without a limit

   and provides the capacities `:programs` and `:program-files`, what they hold in memory
   and on disk (`dvergr.room.capacity`)."
  [k]
  (reset! keeper k)
  nil)

(def ^:private installed
  "Machines have the programs of this server too."
  (delay (into [] (comp (filter (fn [[_ {:keys [needs]}]] (.canExecute (File. "/usr/bin" ^String needs)))) (map key))
               (sort-by key kits))))

(def ^:private in-bubblewrap
  (delay (if (works? "bwrap" "--unshare-all" "--ro-bind" "/" "/" "true") @installed [])))

(defn keeps?
  "Whether programs go on after a command on this server."
  []
  (some? @keeper))

(defn offered
  "What this server can run, by name."
  []
  (if @keeper @installed @in-bubblewrap))

(def ^:private limits
  "One program may take this much, where systemd can hold it to that."
  (delay (when (works? "systemd-run" "--user" "--scope" "--quiet" "true")
           {:mem-max "4G" :tasks-max 512 :cpu-quota "400%"})))

(defn available
  "The names of what agents can run in a room now."
  [{:keys [organization room-id]}]
  (filterv (organization/programs @organization (access/id room-id)) (offered)))

(defn networks
  "What the owner of a room can choose for its programs on this server, see `organization/networks`."
  [db]
  (cond->> organization/networks
    (not (organization/any-site? db)) (remove #{"any"})
    ;; without a machine only packages are installed
    (not (keeps?)) (filter #{"off" "packages"})
    true vec))

(defn network
  "What the programs of a room may reach now, a policy of `dvergr.intake.network`."
  [{:keys [organization room-id] :as host}]
  (let [{:keys [reach sites]} (organization/network @organization (access/id room-id))]
    (if (or (= "off" reach) (empty? (available host)))
      {}
      (cond-> {:packages? true}
        (keeps?) (merge (case reach "sites" (when (seq sites) {:hosts (set sites)}) "any" {:hosts :any} nil))))))

(defn kept?
  "Whether the programs of this room go on after a command."
  [host]
  (boolean (and (keeps?) (seq (available host)))))

(defn default-memory
  "Bytes that the programs of a room may hold when nobody set a limit, or nil."
  []
  (:memory @keeper))

(defn- place
  "The name that the programs in the workspace of an agent are saved as."
  [{:keys [room-id]} endpoint]
  (str room-id "_" (name endpoint)))

(defn forget-saved!
  "The next workspace of this agent starts without programs."
  [host endpoint]
  (when-let [{:keys [forget!]} @keeper] (forget! (place host endpoint)))
  nil)

(defn end!
  "End what the programs of an open room left running."
  [{:keys [control state] :as host}]
  (when-let [{:keys [end!]} @keeper]
    (end! (:ctx control))
    (run! #(forget-saved! host (:actor %)) (vals (:roster @state))))
  nil)

(defn go-on!
  "Let the programs of the last workspace of this agent go on in `workspace`, once, when the
   server was restarted since."
  [host workspace endpoint]
  (when-let [{:keys [load!]} (when (kept? host) @keeper)]
    (let [world (:ctx (ws/room-of workspace))]
      (when-not (sp/get-in-world world [::went-on])
        (sp/update-in-world! world [::went-on] (constantly true))
        (load! world (place host endpoint)))))
  nil)

(defn note
  "What an agent should know about them, or nil."
  [host]
  (when-let [names (seq (available host))]
    (str "In the shell you also have " (str/join ", and " (map (comp :note kits) names)) ". "
         "Change into the directory of the project first, under /memories/<id>: a program sees only that Memory. "
         (if (kept? host)
           (str "They run in a machine of this workspace. What you start with & keeps running there, for your next commands and after this answer. "
                "machine <command> runs any other program there, such as machine ps, machine kill or machine cat for files outside of the project: your other shell commands do not see the machine. "
                "All programs of the room share its memory. End what you no longer need. ")
           "Each program is over when its command ends. ")
         (let [{:keys [packages? hosts]} (network host)]
           (str (cond (= :any hosts) "They reach any public site by https. "
                      hosts (str "Outside they reach only these sites, by https: " (str/join ", " (sort hosts)) ". ")
                      :else "They have no network. ")
                (when hosts "What they send there is really sent, also when this Run fails. ")
                (if packages?
                  (str "Install packages with "
                       (str/join " or " (keep {"python" "pip install -r requirements.txt" "node" "npm install"} names))
                       ", which reads what the project declares. ")
                  "Packages cannot be installed. ")
                "The owner of the room can change this. "))
         "After your last edit run the tests again. Reviewers see what ran on exactly the files that you propose.\n")))

(def ^:private remembered 40)

(defonce ^:private runs
  ;; Run id -> what `ran` returns, oldest first.
  (atom {}))

(defn- finished! [run {:keys [command exit duration-ms system tree background?]}]
  ;; What still runs has shown nothing yet.
  (when-let [[_ memory] (when-not background? (re-matches #"simmis-memory-(.+)" (str system)))]
    (swap! runs update run
           #(vec (take-last remembered (conj (or % []) {:command (str/join " " command) :exit exit :ms duration-ms
                                                        :memory memory :tree tree}))))))

(defn ran
  "The programs that a Run started in a Memory, oldest first: `:command`, `:exit`
   code, `:ms` and the `:tree` that each left, content ids by path."
  [run memory]
  (filterv #(= memory (:memory %)) (get @runs run)))

(defonce ^:private sessions
  ;; Run id -> what its programs stood at after the last command.
  (atom {}))

(defn hand-over!
  "Let the programs of a finished Run go on in the `workspace` that took in its files, also
   after a restart."
  [host run workspace endpoint]
  (when-let [session (get @sessions run)]
    (when-let [{:keys [continue! save!]} @keeper]
      (let [world (:ctx (ws/room-of workspace))]
        (continue! world session)
        (save! world (place host endpoint)))))
  nil)

(defn forget! [run] (run! #(swap! % dissoc run) [runs sessions]) nil)

(defn serve
  "Let the Runs of a host start programs while `f` runs. `allowed` gets a Run
   (`memory-fs/run-of`) and returns the `:names` of what it may start, whether they are
   `:kept?`, a function `:network` that says what they reach now, and the assignment's `:run` that it belongs to, or nil when the Run is not
   the host's."
  [allowed f]
  (let [id (keyword "is.simm.desktop.programs" (str "host-" (random-uuid)))]
    (jail/register! id (fn [{:keys [world]}]
                         (let [{:keys [run-id] :as asking} (some-> world memory-fs/run-of) k @keeper]
                           (when-let [{:keys [run names kept? network]} (some-> asking allowed)]
                             (merge (when (:packages? (when network (network))) {:packages {}})
                                    (if kept? ((:settings k) world {:network network}) @limits)
                                    {:commands (into (if (and kept? (seq names)) ["machine" "nohup"] []) (mapcat (comp :commands kits)) names)
                                     :on-exit (fn [result]
                                                (when (and kept? (= run run-id)) (swap! sessions assoc run ((:session k) world)))
                                                (finished! run result))})))))
    (try (f) (finally (jail/unregister! id)))))
