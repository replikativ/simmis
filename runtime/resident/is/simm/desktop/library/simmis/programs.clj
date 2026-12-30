(ns simmis.programs
  "One foreground command through the Run's own shell. No extra execution rights."
  (:require [clojure.string :as str]
            [simmis.machine :as machine]))

;; Dvergr binds the shell after installing the library and rebinds it in
;; each helper. Always look up the calling interpreter's own capabilities.
(defn- capability [sym]
  (or (resolve sym) (throw (ex-info (str "Unavailable in this workspace: " sym) {}))))

(defn- relative? [path]
  (and (string? path) (not (str/blank? path))
       (not-any? #{"" "." ".."} (str/split path #"/" -1))))

(defn manifest
  "Return relative paths mapped to {:bytes n :sha256 hex}, or nil without a regular file. Reads this Run's current files."
  [dir paths]
  (when-not (and (string? dir) (str/starts-with? dir "/memories/")
                 (relative? (subs dir (count "/memories/"))) (vector? paths) (every? relative? paths))
    (throw (ex-info "Use /memories/<id> or a subdirectory and a vector of relative paths" {})))
  (let [file? (capability 'babashka.fs/regular-file?)
        read-bytes (capability 'babashka.fs/read-all-bytes)]
    (into {} (for [path (distinct paths)
                   :let [file (str dir "/" path)]]
               [path (when (file? file) (machine/fingerprint (read-bytes file)))]))))

(defn- missing [files]
  (into [] (keep (fn [[path info]] (when-not info path))) files))

(defn run
  "Run {:dir \"/memories/<id>\" :argv [\"blender\" \"--version\"] :inputs [] :outputs []}. Check :status, :exit and :unchanged. Inspect with (simmis.library/source 'simmis.programs).
   Start :argv with the executable. For shell command machine cat /tmp/result use [\"cat\" \"/tmp/result\"]. Optional :in supplies text.
   The files are observations, not a limit on access. Room capacity is shared.
   A failed command can leave files. A zero exit does not validate their contents."
  [{:keys [dir argv in inputs outputs] :or {inputs [] outputs []} :as job}]
  (when-not (and (map? job) (every? #{:dir :argv :in :inputs :outputs} (keys job))
                 (vector? argv) (every? string? argv) (not (str/blank? (first argv)))
                 (or (nil? in) (string? in)) (vector? inputs) (vector? outputs))
    (throw (ex-info "Expected :dir, an :argv vector of strings and optional :inputs, :outputs and :in" {})))
  (if-let [start (machine/status)]
    (let [before (manifest dir (into inputs outputs))
          input (select-keys before inputs)
          absent (missing input)
          request {:dir dir :argv argv :inputs input :before (select-keys before outputs) :start start}]
      (if (seq absent)
        (assoc request :status :missing-input :missing absent)
        (let [shell (capability 'babashka.process/shell)
              start-ms (machine/monotonic-ms)
              result (shell (cond-> {:dir dir} in (assoc :in in)) (into ["machine"] argv))
              end-ms (machine/monotonic-ms)
              after (manifest dir outputs)
              absent (missing after)]
          (merge request result
                 {:status (cond (not= 0 (:exit result)) :failed
                                (seq absent) :missing-output
                                :else :completed)
                  :elapsed-ms (when (and start-ms end-ms) (- end-ms start-ms))
                  :end (machine/status) :outputs after :missing absent
                  :unchanged (into [] (filter #(and (after %) (= (before %) (after %)))) (keys after))}))))
    {:status :unavailable}))
