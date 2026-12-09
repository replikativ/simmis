# RSS coding evaluations

Add `is.simm/coding` as a Git dependency on this repository with `:deps/root "runtime/coding"`. The module gets the RSS fixture from the published `org.replikativ/dvergr-benchmarks` artifact at the same version of Dvergr as `runtime`. Applications that only depend on `runtime` do not load the benchmark module.

Use a Dvergr room with a committed workspace and a file-backed scorecard store. The host owns the room, workspace, and database connection.

```clojure
(require '[is.simm.simulation.coding.rss :as rss])

;; Runs one live GPT-6 Luna attempt using the native Codex subscription.
(def scorecard-id (rss/evaluate! room))
;; Or supply your own roster and candidate.
;; (rss/evaluate! room team :my-coder)

;; Save the UUID. After restarting, reopen the same room ID and store.
(let [{:keys [entry diff trajectory]} (rss/review reopened-room scorecard-id)]
  {:reward (:reward entry)
   :source-change diff
   :failed-checks (into {} (filter (comp false? val)) (:checks trajectory))
   :messages (:messages trajectory)})
```

The repair runs in a discarded fork. The review contains the source baseline saved with the experiment, the captured source and its capture status, the verifier checks, and the tool transcript. A zero-reward attempt still receives a scorecard if certification succeeds.
