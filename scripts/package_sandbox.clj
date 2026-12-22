;; Build-only, offline acquisition from an already fetched checkout. Run:
;;   clojure -M scripts/package_sandbox.clj /path/to/dvergr-sandbox
;; Never add that checkout's root (and user.clj) to a host/runtime classpath.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[is.simm.documents.starter-bundle :as bundle])

(defn git-bytes [checkout & args]
  (let [process (.start (doto (ProcessBuilder. (into ["git" "--no-replace-objects" "-C" checkout] args))
                          (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT)))
        bytes (with-open [input (.getInputStream process)]
                (.readNBytes input (inc bundle/max-resource-bytes)))]
    (when (> (alength bytes) bundle/max-resource-bytes)
      (.destroyForcibly process)
      (.waitFor process)
      (throw (ex-info "Git output exceeds bundle bound" {})))
    (when-not (zero? (.waitFor process)) (throw (ex-info "Pinned Git source unavailable" {:args args})))
    bytes))

(let [[checkout remote pin output] *command-line-args*
      _ (when-not (#{1 4} (count *command-line-args*))
          (throw (ex-info "Expected checkout [upstream full-commit output.edn]" {})))
      commit (or pin bundle/commit)
      _ (when-not (and (re-matches #"[a-f0-9]{40}" commit)
                       (or (nil? remote) (re-matches #"https://[A-Za-z0-9._/-]+" remote)))
          (throw (ex-info "Expected HTTPS upstream and full pinned Git commit" {})))
      actual (str/trim (bundle/decode-utf8 (git-bytes checkout "rev-parse" (str commit "^{commit}"))))
      _ (when-not (= actual commit) (throw (ex-info "Unexpected source commit" {})))
      rows (str/split (bundle/decode-utf8 (git-bytes checkout "ls-tree" "-r" "-z" commit)) #"\u0000")
      files (into (sorted-map)
                  (keep (fn [row]
                          (let [[header path] (str/split row #"\t" 2)
                                [mode kind] (str/split header #" ")]
                            (when (bundle/allowed-path? path)
                              (when-not (and (= mode "100644") (= kind "blob"))
                                (throw (ex-info "Starter accepts only regular non-executable files" {:path path})))
                              [path (bundle/decode-utf8 (git-bytes checkout "show" (str commit ":" path)))])))) rows)
      _ (when-not (or remote (every? #(contains? files %) ["LICENSE" "AGENTS.md" "README.md" "user.clj"
                                                "dvergr/intake/core.clj" "dvergr/intake/schema.clj" "dvergr/mail/inbox.clj"]))
          (throw (ex-info "Pinned starter is incomplete" {})))
      packaged (bundle/assemble files (or remote bundle/upstream) actual)
      destination (if output (.getAbsoluteFile (io/file output)) (io/file "starter" bundle/resource))]
  (io/make-parents destination)
  (spit destination (str (pr-str packaged) "\n") :encoding "UTF-8")
  (when output
    (let [config (assoc (select-keys packaged [:upstream :commit :digest]) :file (str destination))]
      (bundle/read-configured! (pr-str config))
      (println "SIMMIS_ROOM_TEMPLATE" (pr-str config))))
  (println "Packaged" (count files) "files from" actual)
  (println "Review and pin manifest digest:" (:digest packaged)))
