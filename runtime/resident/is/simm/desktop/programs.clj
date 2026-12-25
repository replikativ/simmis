(ns is.simm.desktop.programs
  "Python and Node for the agents of a room, on the files of its Memories.

   Each program runs once and is over, in Dvergr's jail (`dvergr.intake.jail`): it
   sees the Memory that it is started in as the Run has it, and has no network and
   no keys. Packages come from their registries in a step of its own.

   They run on the server that everybody shares. So an admin allows them first, and
   then the owner of a room chooses some. What a Run started is remembered until its
   changes are proposed, see `ran`."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [dvergr.intake.jail :as jail]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.organization :as organization])
  (:import [java.io File IOException]))

(def ^:private kits
  {"python" {:needs "python3" :commands ["python3" "python" "pip" "pip3" "pytest" "ruff" "mypy"]
             :note "python, pip and pytest"}
   "node" {:needs "node" :commands ["node" "npm" "npx"]
           :note "node, npm and npx"}})

(defn- works? [& command]
  (try (zero? (:exit (apply shell/sh command))) (catch IOException _ false)))

(defonce ^:private elsewhere (atom nil))

(defn run-in!
  "Run the programs of this server in `place` instead of in bubblewrap, nil for
   bubblewrap again: `{:offered names :settings (fn [world] settings)}`, where the
   settings are Dvergr's (`jail/register!`) and have a `:run`."
  [place]
  (reset! elsewhere place)
  nil)

(def ^:private in-bubblewrap
  (delay (if (works? "bwrap" "--unshare-all" "--ro-bind" "/" "/" "true")
           (into [] (comp (filter (fn [[_ {:keys [needs]}]] (.canExecute (File. "/usr/bin" ^String needs)))) (map key))
                 (sort-by key kits))
           [])))

(defn offered
  "What this server can run, by name. Nothing without bubblewrap or another place."
  []
  (if-let [place @elsewhere] (:offered place) @in-bubblewrap))

(def ^:private limits
  "One program may take this much, where systemd can hold it to that."
  (delay (when (works? "systemd-run" "--user" "--scope" "--quiet" "true")
           {:mem-max "4G" :tasks-max 512 :cpu-quota "400%"})))

(defn available
  "The names of what agents can run in a room now."
  [{:keys [organization room-id]}]
  (filterv (organization/programs @organization (access/id room-id)) (offered)))

(defn note
  "What an agent should know about them, or nil."
  [host]
  (when-let [names (seq (available host))]
    (str "In the shell you also have " (str/join ", and " (map (comp :note kits) names)) ". "
         "Change into the directory of the project first, under /memories/<id>: a program sees only that Memory. "
         "It has no network. Install packages with "
         (str/join " or " (keep {"python" "pip install -r requirements.txt" "node" "npm install"} names))
         ", which reads what the project declares. "
         "After your last edit run the tests again. Reviewers see what ran on exactly the files that you propose.\n")))

(def ^:private remembered 40)

(defonce ^:private runs
  ;; Run id -> what `ran` returns, oldest first.
  (atom {}))

(defn- finished! [run {:keys [command exit duration-ms system tree]}]
  (when-let [[_ memory] (re-matches #"simmis-memory-(.+)" (str system))]
    (swap! runs update run
           #(vec (take-last remembered (conj (or % []) {:command (str/join " " command) :exit exit :ms duration-ms
                                                        :memory memory :tree tree}))))))

(defn ran
  "The programs that a Run started in a Memory, oldest first: `:command`, `:exit`
   code, `:ms` and the `:tree` that each left, content ids by path."
  [run memory]
  (filterv #(= memory (:memory %)) (get @runs run)))

(defn forget! [run] (swap! runs dissoc run) nil)

(defn serve
  "Let the Runs of a host start programs while `f` runs. `allowed` gets a Run
   (`memory-fs/run-of`) and returns the `:names` of what it may start and the
   assignment's `:run` that it belongs to, or nil when the Run is not the host's."
  [allowed f]
  (let [id (keyword "is.simm.desktop.programs" (str "host-" (random-uuid)))]
    (jail/register! id (fn [{:keys [world]}]
                         (when-let [{:keys [run names]} (some-> world memory-fs/run-of allowed)]
                           (merge (if-let [place @elsewhere] ((:settings place) world) (assoc @limits :packages {}))
                                  {:commands (into [] (mapcat (comp :commands kits)) names)
                                   :on-exit (partial finished! run)}))))
    (try (f) (finally (jail/unregister! id)))))
