(ns is.simm.desktop.programs
  "Python, Node and Clojure for the agents of a room, on the files of its Memories.

   They run in Dvergr's jail (`dvergr.intake.jail`): a program sees the Memory that it
   is started in as the Run has it, and no keys. They run in machines of the server's keeper
   (`keep-in!`), in which they go on: for the next command, for the next Run in the workspace,
   and with a copy of their own in a fork. They reach outside what the owner of the room
   chose. A server without a keeper runs none.

   They are the programs of this server, or those of an image (`images`) that the operator of the server
   added and the owner of the room chose.

   They run on the server that everybody shares. So an admin allows them first, and
   then the owner of a room chooses some. What a Run started is remembered until its
   changes are proposed, see `ran`."
  (:require [clojure.string :as str]
            [dvergr.agent.workspace :as ws]
            [dvergr.intake.jail :as jail]
            [is.simm.desktop.machine :as machine]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.organization :as organization]
            [jsonista.core :as json]
            [org.replikativ.spindel.core :as sp])
  (:import [java.io File]
           [java.nio.file Files LinkOption Path]))

(def ^:private kits
  {"python" {:needs ["python3"] :commands ["python3" "python" "pip" "pip3" "pytest" "ruff" "mypy"]
             :note "python, pip and pytest"}
   "node" {:needs ["node"] :commands ["node" "npm" "npx"]
           :note "node, npm and npx"}
   "clojure" {:needs ["clojure" "clj-nrepl-eval"] :commands ["clojure" "java" "bb" "clj-nrepl-eval"]
              :note "clojure, java, bb and clj-nrepl-eval"}})

(defn- kits-in
  "The names of those whose programs are in one of `directories`."
  [directories]
  ;; a link in an image may name a place that exists only there, so none is followed
  (let [there? (fn [program] (some #(Files/exists (Path/of (str %) (into-array String [program])) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
                                   directories))]
    (into [] (comp (filter #(every? there? (:needs (val %)))) (map key)) (sort-by key kits))))

(defn- read-image
  "An image from its directory, which has its files in `root` and in `image.json` what Docker says
   about it (deploy/unpack-image.sh)."
  [^File directory]
  (let [{id "Id" {env "Env" labels "Labels"} "Config"} (json/read-value (File. directory "image.json"))
        root (.toRealPath (.toPath (File. directory "root")) (make-array LinkOption 0))
        env (into {} (map #(str/split % #"=" 2)) env)]
    {:id (.getName directory)
     :title (get labels "org.opencontainers.image.title" (.getName directory))
     :description (get labels "org.opencontainers.image.description" "")
     ;; Operator hints only. Do not put arbitrary image descriptions or ENV in prompts.
     :commands (into [] (comp (filter #(re-matches #"[a-zA-Z0-9][a-zA-Z0-9._+-]{0,47}" %))
                              (distinct) (take 16))
                     (str/split (get labels "is.simm.commands" "") #"\s+"))
     :digest id :root (str root) :env env
     :programs (kits-in (map #(str root %) (str/split (get env "PATH" "/usr/local/bin:/usr/bin:/bin") #":")))}))

(defn- read-images [directory]
  (->> (some-> directory File. .listFiles)
       (filter #(.isFile (File. ^File % "image.json")))
       (sort-by #(.getName ^File %))
       (mapv read-image)))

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
     :spent      (fn []), what the programs of each room used since the keeper was opened, by
                 account: `:cpu-us`, `:byte-seconds` of memory, `:sent` and `:received`, and the
                 bytes that they take on `:disk` now
     :memory     bytes that they may hold in a room without a limit
     :images     the directory of the images, if there are any. They are read now, and not again

   and provides the capacities `:programs` and `:program-files`, what they hold in memory
   and on disk (`dvergr.room.capacity`)."
  [k]
  (reset! keeper (some-> k (update :images read-images)))
  nil)

(def ^:private installed
  "Machines have the programs of this server too."
  (delay (kits-in ["/usr/bin"])))

(defn images
  "What the owner of a room can choose from: the programs of this server, whose `:id` is empty, and
   the images that were added. Each has the names of its `:programs`."
  []
  (when-let [{:keys [images]} @keeper]
    (cond->> images
      (seq @installed) (into [{:id "" :title "Standard" :description "The programs of this server" :programs @installed}]))))

(defn image
  "The one of `images` that a room has now, or nil when the server does not have it any more."
  [{:keys [organization room-id]}]
  (let [id (organization/image @organization (access/id room-id))]
    (some #(when (= id (:id %)) %) (images))))

(defn offered?
  "Whether a room can have these programs, from the image that is named or else from the one it has."
  [db {:keys [room programs image]}]
  (let [id (or image (organization/image db (access/id room)))
        found (some #(when (= id (:id %)) %) (images))]
    ;; a room can always give up its programs
    (or (and (nil? image) (empty? programs))
        (and (some? found) (every? (set (:programs found)) programs)))))

(defn available
  "The names of what agents can run in a room now."
  [{:keys [organization room-id] :as host}]
  (filterv (organization/programs @organization (access/id room-id)) (:programs (image host))))

(defn- settings
  "What Dvergr needs to run the programs of `image` in `world`."
  [{:keys [settings]} world network {:keys [root env digest]}]
  (cond-> (settings world (cond-> {:network network} root (assoc :base {:rootfs root :env env})))
    root (assoc :toolchain digest)))

(defn networks
  "What the owner of a room can choose for its programs, see `organization/networks`."
  [db]
  (cond->> organization/networks
    (not (organization/any-site? db)) (remove #{"any"})
    true vec))

(defn network
  "What the programs of a room may reach now, a policy of `dvergr.intake.network`."
  [{:keys [organization room-id] :as host}]
  (let [{:keys [reach sites]} (organization/network @organization (access/id room-id))]
    (if (or (= "off" reach) (empty? (available host)))
      {}
      (cond-> {:packages? true}
        (= "any" reach) (assoc :hosts :any)
        (and (= "sites" reach) (seq sites)) (assoc :hosts (set sites))))))

(defn runs?
  "Whether agents can run programs in this room now."
  [host]
  (boolean (seq (available host))))

(defn default-memory
  "Bytes that the programs of a room may hold when nobody set a limit, nil on a server without a keeper."
  []
  (:memory @keeper))

(defn spent
  "What the programs of rooms used, by account, see `keep-in!`."
  []
  (if-let [f (:spent @keeper)] (f) {}))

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
  (when-let [{:keys [load!]} (when (runs? host) @keeper)]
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
         "In clojure_eval (require '[simmis.machine :as m] '[simmis.programs :as p]) then (m/status). "
         "Use (p/run {:dir \"/memories/<id>\" :argv [\"cat\" \"/tmp/result\"]}) with optional :inputs and :outputs. "
         "Start :argv with the executable. p/run already adds machine. Check :exit and :outputs even when the Run finishes. "
         "In the shell change into the project directory first, under /memories/<id>. A program sees only that Memory. "
         "They run in a machine of this workspace. What you start with & keeps running there, for your next commands and after this answer. "
         "In the shell use machine <command> for other programs there, such as machine ps, machine kill or machine cat /tmp/result. "
         (when-let [commands (seq (:commands (image host)))]
           (str "The room image lists these commands for machine: " (str/join ", " commands) ". "))
         "All programs of the room share its memory. End what you no longer need. "
         (let [{:keys [packages? hosts]} (network host)]
           (str (cond (= :any hosts) "They reach any public site by https. "
                      hosts (str "Outside they reach only these sites, by https: " (str/join ", " (sort hosts)) ". ")
                      :else "They have no network. ")
                (when hosts "What they send there is really sent, also when this Run fails. ")
                (if packages?
                  (str "Install packages with "
                       (str/join " or " (keep {"python" "pip install -r requirements.txt" "node" "npm install" "clojure" "clojure -P"} names))
                       ", which reads what the project declares. ")
                  "Packages cannot be installed. ")
                "The owner of the room can change this. "))
         (when (some #{"clojure"} names)
           (str "For Clojure keep one nREPL server per project instead of starting Java for each command: clojure -J-Xmx1g -M:nrepl --port 7888 & "
                "and then clj-nrepl-eval -p 7888 with the code as its argument or on its input. It keeps its session. "
                "After you edited a file, load it with (require 'the.namespace :reload). The alias :nrepl works in every project, add those of the project to it, such as -M:test:nrepl. "
                "Libraries from Git need the site github.com. "))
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
   (`memory-fs/run-of`) and returns the `:names` of what it may start, the `:image` that has them, a function `:network` that says
   what they reach now, and the assignment's `:run` that it belongs to, or nil when the Run is not the host's."
  [allowed f]
  (let [id (keyword "is.simm.desktop.programs" (str "host-" (random-uuid)))]
    (jail/register! id (fn [{:keys [world]}]
                         (let [{:keys [run-id] :as asking} (some-> world memory-fs/run-of) k @keeper]
                           (when-let [{:keys [run names network image]} (some-> asking allowed)]
                             ;; none is an answer too: Dvergr must not run them in a way of its own
                             (if (and k (seq names))
                               (let [opts (assoc (settings k world network image)
                                                 :commands (into ["machine" "nohup"] (mapcat (comp :commands kits)) names))]
                                 (merge (when (:packages? (network)) {:packages {}})
                                        opts
                                        {::machine/report #(machine/snapshot world k names image network opts)
                                         :on-exit (fn [result]
                                                    (when (= run run-id) (swap! sessions assoc run ((:session k) world)))
                                                    (finished! run result))}))
                               {:commands []})))))
    (try (f) (finally (jail/unregister! id)))))

(defn checker
  "Use the home room's account for disposable checks. Recheck the grant
   after preparing files. Never use a Run's persistent machine or proxy."
  [desk]
  (when desk
    {:programs (set (available desk))
     :once (fn [kit]
             (when-let [k @keeper]
               (when (some #{kit} (available desk))
                 (:once (settings k (get-in desk [:control :ctx]) (constantly {}) (image desk))))))}))
