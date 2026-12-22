# RSS coding evaluations

Add `is.simm/coding {:local/root "/path/to/simmis/runtime/coding"}` to your Clojure dependencies to run the RSS coding benchmark. The module loads the Simmis runtime and the matching published Dvergr benchmark artifact. Applications using only `runtime/` skip the benchmark dependency. See [experiments](../../doc/experiments.md) for workflow comparisons.

Use a Dvergr room with a committed workspace and a file-backed scorecard store. The host owns the room, workspace, and database connection.

```clojure
(require '[is.simm.simulation.coding.rss :as rss])

;; Runs one live GPT-6 Luna attempt using the native Codex subscription.
;; The supervisor must already have funded this account. No automatic top-up.
(def funding {:source :development :amount-dollars 10})
(def scorecard-id (rss/evaluate! room funding))
;; Or supply your own roster and candidate.
;; (rss/evaluate! room team :my-coder funding)

;; Save the UUID. After restarting, reopen the same room ID and store.
(let [{:keys [entry diff trajectory]} (rss/review reopened-room scorecard-id)]
  {:reward (:reward entry)
   :source-change diff
   :failed-checks (into {} (filter (comp false? val)) (:checks trajectory))
   :messages (:messages trajectory)})
```

The repair runs in a discarded fork. The review contains the source baseline saved with the experiment, the captured source and its capture status, the verifier checks, and the tool transcript. A zero-reward attempt still receives a scorecard if certification succeeds.

## Generated evaluations

Keep task generation separate from authorization. For example, assume
`team` contains an analyst with a USD 0.25 program budget and the development
split has two cases. Two repetitions yield four cells.

```clojure
(require '[is.simm.simulation :as simulation]
         '[dvergr.agent.experiment.runner :as runner])

(def plan
  (simulation/prepare team {:name "market" :files market-files
                            :split "development" :candidates [:analyst]
                            :repetitions 2} nil))

(def approved
  (simulation/funded-plan plan {:source :development :amount-dollars 1.20M
                                :max-total-dollars 1.20M
                                :judge {:dollars-per-cell 0.05M}}))

;; The host starts the job only after approval.
(runner/run-funded room approved)
```

The transfer amount funds the job. The optional total ceiling rejects
oversized plans before execution. The judge line sizes an allowance and
does not install an evaluator. The host selects the roster and any trusted
evaluator. Treat generated tasks as untrusted inputs and review their scope
before funding. Inside a delegated SCI Run, use Dvergr's
`agent/run-experiment!` with the parent grant. Keep host funding operations
outside the generated program.
