(ns simmis.review
  "Prepare selected text edits for a new review in a fresh helper fork."
  (:require [clojure.string :as str]))

(defn- capability [sym]
  (or (resolve sym) (throw (ex-info (str "Unavailable in this workspace: " sym) {}))))

(defn- check-paths [folder paths]
  (when-not (and (string? folder) (re-matches #"/memories/[^/.]+" folder)
                 (seq paths) (every? #(and (string? %) (not (str/blank? %))
                                           (not-any? #{"" "." ".."} (str/split % #"/" -1))) paths))
    (throw (ex-info "Use one Memory mount and nonempty relative paths" {}))))

(defn snapshot
  "Before hiring, capture small text inputs and outputs relative to /memories/<id>. A missing file is nil."
  [folder paths]
  (check-paths folder paths)
  (let [exists? (capability 'babashka.fs/exists?)
        read-text (capability 'clojure.core/slurp)]
    (into {} (for [p paths :let [f (str folder "/" p)]]
               [p (when (exists? f) (read-text f))]))))

(defn plan
  "Compare two snapshots with selected helper texts. Any changed input or output blocks the whole plan. Deletions are unsupported."
  [base current edits]
  (when-not (and (every? map? [base current edits]) (seq edits)
                 (= (set (keys base)) (set (keys current)))
                 (every? #(contains? base %) (keys edits))
                 (every? #(or (nil? %) (string? %)) (concat (vals base) (vals current)))
                 (every? string? (vals edits)))
    (throw (ex-info "Expected matching snapshots covering every selected text edit" {})))
  (let [changed (vec (sort (filter #(not= (base %) (current %)) (keys base))))
        writes (into {} (remove (fn [[p text]] (= (base p) text))) edits)]
    (cond (seq changed) {:status :conflict :paths changed}
          (empty? writes) {:status :unchanged}
          :else {:status :ready :writes writes})))

(defn stage!
  "Entrypoint for prepare!'s private helper. Recheck every dependency in this fork before the first write."
  [_ folder base edits]
  (let [{:keys [status writes]} (plan base (snapshot folder (keys base)) edits)]
    (when-not (= :ready status)
      (throw (ex-info "Fresh fork no longer matches the reviewed inputs" {:status status})))
    (let [write-text (capability 'clojure.core/spit)]
      (doseq [[p text] writes] (write-text (str folder "/" p) text)))
    (vec (sort (keys writes)))))

(defn prepare!
  "Given an ended review helper, mount, pre-hire snapshot and selected relative paths, return :conflict, :unchanged or {:status :started :handle h :source run-id}. Await h and inspect its new review. Neither fork is settled."
  [handle folder base paths]
  (check-paths folder paths)
  (when-not (and (map? base) (every? #(contains? base %) paths))
    (throw (ex-info "Snapshot must include all selected paths" {})))
  (let [read-file (capability 'dvergr.agent/read-file)
        edits (into {} (for [p paths] [p (read-file handle (str folder "/" p))]))
        {:keys [status writes] :as result} (plan base (snapshot folder (keys base)) edits)]
    (if (= :ready status)
      (let [source ((capability 'dvergr.agent/run-id) handle)
            writer {:id :prepare-text :tools #{} :sandbox #{}
                    :program {:kind :sci :timeout-ms 30000
                              :source "(ns prepare-text (:require [simmis.review :as review])) (defn main [task & args] (apply review/stage! task args))"
                              :entrypoint 'prepare-text/main :args [folder base writes]}}
            team ((capability 'dvergr.agent/make-agent) ((capability 'dvergr.agent/roster)) writer)]
        {:status :started :source source
         :handle ((capability 'dvergr.agent/hire!) team :prepare-text
                  {:task (str "Prepare selected edits from Run " source)
                   :access {folder :fork} :settlement :review})})
      result)))
