(ns is.simm.desktop.machine-checks
  "Run a command of main on a disposable checkout. Only the room's machine
   provider can supply :once. There is no host command or workspace fallback."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files])
  (:import [java.io ByteArrayOutputStream]
           [java.nio.file Files Path FileVisitResult SimpleFileVisitor]
           [java.nio.file.attribute FileAttribute]))

(def ^:private commands
  {"python" ["python" "/usr/bin/python3"]
   "python3" ["python" "/usr/bin/python3"]
   "pytest" ["python" "/usr/bin/python3" "-m" "pytest"]
   "node" ["node" "/usr/bin/node"]
   "npm" ["node" "/usr/bin/npm"]})

(defn program [{:keys [command]}]
  (when (vector? command) (first (commands (first command)))))

(defn valid? [{:keys [command timeout-ms required] :or {timeout-ms 30000} :as spec}]
  (and (every? #{:runner :command :timeout-ms :required} (keys spec))
       (boolean? required) (program spec) (<= (count command) 64)
       (every? #(and (string? %) (not (str/includes? % "\u0000"))) command)
       (integer? timeout-ms) (<= 100 timeout-ms 60000)))

(defn- checkout! [^Path root {:keys [files read executable]}]
  (let [total (volatile! 0)]
    (when (<= (count files) 5000)
      (every?
       (fn [path]
         (files/check-path! path)
         (let [^bytes content (read path)
               target (.resolve root ^String path)]
           (when (<= (vswap! total + (alength content)) (* 64 1024 1024))
             (Files/createDirectories (.getParent target) (make-array FileAttribute 0))
             (Files/write target content (make-array java.nio.file.OpenOption 0))
             (or (not (contains? executable path)) (.setExecutable (.toFile target) true)))))
       (keys files)))))

(defn- discard! [root]
  ;; The guest may have left links behind. Never follow them during cleanup.
  (Files/walkFileTree root
    (proxy [SimpleFileVisitor] []
      (visitFile [path _] (Files/delete path) FileVisitResult/CONTINUE)
      (postVisitDirectory [path error]
        (when error (throw error))
        (Files/delete path)
        FileVisitResult/CONTINUE))))

(defn- result [exit timeout-ms output]
  (let [[status message]
        (case exit
          0 [:passed nil]
          124 [:timeout (str "Machine check exceeded " timeout-ms " ms.")]
          137 [:error "Machine check was killed. Check the room memory limit."]
          122 [:error "Machine check reached a storage limit."]
          (126 127) [:error "The test program could not start."]
          130 [:error "Machine check interrupted."]
          [:failed (str "Command exited with " exit ".")])]
    (cond-> {:status status :exit exit}
      message (assoc :report (let [text (str message "\n" output)]
                               (subs text 0 (min 4096 (count text))))))))

(defn run [machine {:keys [command timeout-ms] :or {timeout-ms 30000} :as spec} views]
  (let [kit (program spec)
        unavailable {:status :unavailable :report (str "Enable " kit " in the Memory's home room on a server with machines.")}]
    (cond
      (not (contains? (:programs machine) kit)) unavailable
      (:preview? machine) {:status :pending :report "Will run on acceptance against the current Memory."}
      :else
      (let [root (Files/createTempDirectory "simmis-check-" (make-array FileAttribute 0))]
        (try
          (if-not (checkout! root (second @views))
            {:status :error :report "Machine checks support up to 5000 files and 64 MiB of source."}
            (if-let [once ((:once machine) kit)]
              (let [out (ByteArrayOutputStream.)
                    argv (into (vec (rest (commands (first command)))) (rest command))
                    exit (once {:binds [[(str root) "/project"]] :dir "/project"
                                :env {"HOME" "/tmp" "CI" "true" "LANG" "C.UTF-8"}
                                :timeout-ms timeout-ms :out out :err out} argv)]
                (result exit timeout-ms (.toString out "UTF-8")))
              unavailable))
          (finally (discard! root)))))))
