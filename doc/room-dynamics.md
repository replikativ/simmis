# Simulating and revising a room

See [coupled rooms](coupled-rooms.md) for nested clocks, feedback and hierarchical forecasts.

The [network component](../runtime/src/is/simm/simulation/network.clj) adds one logical clock to a [room schema](room-schema.md). The same [transition](../runtime/src/is/simm/simulation/dynamics.clj) can advance a running room, explore alternative rules in a fork, or run inside Foerster. A system can have zero speakers.

## An institution

~~~clojure
(require '[is.simm.simulation.room :as room]
         '[is.simm.simulation.network :as net])

(def council
  {:version 1
   :components
   [{:id :council :kind :network
     :dynamics {:initial {:present 1} :inputs [:arrivals]
                :derived [{:id :quorum :rule :quorum/v1 :reads [:present]}]
                :schedules [{:every 1 :write :present :rule :count/v1
                             :reads [:present :arrivals]}]}
     :speakers [{:address :clerk :subscriptions [] :rule :status/v1 :reads [:quorum]}
                {:address :auditor :subscriptions [:agent/reply]
                 :rule :status/v1 :reads [:quorum]}]}]})

;; The host supplies a Dvergr root and its current permit? predicate.
(def team
  (room/bind! root council
              {:rules {:quorum/v1 #(>= % 3) :count/v1 +
                       :status/v1 #(if % :quorate :waiting)}
               :permit? permit?}))
(room/start! team)
(def board (:network team))
(net/ask! board :chair :clerk "Do we have a quorum?" 1)
(net/tick! board {:arrivals 2})
@(:view board)
;; => {:present 3 :quorum true}
~~~

Rules are host-approved functions identified by versioned keys. They must be pure, deterministic and operate on immutable data. The host is responsible for matching keys to implementations across processes. Each schedule writes one cell at positive multiples of its period. All writes read the same pre-tick view plus the supplied inputs. Derived values read cells and earlier derived values in declaration order. This rules out instantaneous cycles while allowing feedback across ticks. A Spindel signal holds the clock and cells. A reactive computation supplies the current view. The host chooses when to tick. There is no wall-clock catch-up.

A speaker is a Dvergr participant with a direct address and optional subscriptions to message types. Its answer rule reads the declared view values. The text of a question labels the request. This adapter does not parse arbitrary language. Subscriptions observe live delivery and expose the last heard ID per address. The host checks permission before publishing. An SCI working context and a speaking address are distinct resources.

## What changes in a fork

The [evolution example](../runtime/test/is/simm/simulation/evolution_test.clj) uses `room/variant!` to give a council a higher threshold, a different schedule and a new secretary. The fork starts with the parent's current clock and cells. It builds fresh routes and leaves outstanding questions with the parent. Rules run in the host, so only provide capabilities appropriate for experiments. Native settlement of other components keeps the parent's network state.

After separate review, `room/revise-network` prepares a new export from the **parent's** checkpoint. This migration requires an unchanged component ID, identical initial cell definitions and no pending network questions. Reopen with the revised schema and current host capabilities. The functions do not authorize a migration or move live participants between rooms. Capture the variant and the revised parent separately in history. A changed schema cannot pass the ordinary same-schema merge path.

## Forecasting

~~~clojure
(require '[org.replikativ.foerster.core :as f]
         '[org.replikativ.foerster.dist :as dist]
         '[org.replikativ.spindel.core :as sp])

(def forecast
  (net/forecast board 2
                {:arrivals (fn [_tick _prior] (dist/categorical [[0 0.5] [1 0.5]]))}
                (fn [_tick _after] 0.0)))
;; inference-world is a separately owned Spindel world.
(sp/with-world inference-world
  @(f/infer forecast {:method :smc :particles 128 :seed 17}))
~~~

The model freezes the initial state when created. Every time step samples the declared inputs at stable addresses containing tick and input name, applies the ordinary transition, and adds the supplied log potential. Zero gives forward simulation under the specified input process. A utility reweights trajectories without becoming a calibrated likelihood. The wrapper supplies the probabilistic effect sites. It cannot infer a prior or observation channel from deterministic code.

[The basin example](../runtime/test/is/simm/simulation/dynamics_test.clj) starts with two units of water, loses one unit each tick and gains either zero or two units of rain with equal probability. An observation of level three with unit Gaussian noise gives the wet branch probability `1 / (1 + exp(-2))`. The [optional Raster test](../runtime/optional/is/simm/simulation/raster_test.clj) supplies the same score using a JVM-compiled Foerster–Raster block. Only the numerical score is compiled. Foerster still owns sampling and inference. Neither interpreter heaps nor deliveries are particle state. The rule registry and supplied callbacks are trusted code. Capturing mutable state or effects in them breaks isolation.

## Interrupted questions

The [council restart test](../runtime/test/is/simm/simulation/network_test.clj) uses a persistent Dvergr room and a Datahike history archive. The first process checkpoints a question due at the next tick. A second rebuilds subscriptions and advances the clock. Publication waits while permission is withheld. Two local attempts then reconcile the question. A third process reopens the older checkpoint and advances with different attendance. It recognizes the committed reply even though a new computation would answer differently. A fresh question verifies live delivery after recovery.

The guarantee is one durable correlated reply **for a checkpointed question with a single owning host**, under the tested restart and retry conditions. A local monitor serializes reconciliation. A stable reply ID and the native message store handle retries. Keep the same logical room ID and store across restarts. Call `net/resume!` for due work after rebuilding routes. A tick advances the state before attempting delivery, so retry delivery with `resume!` rather than advancing again. Permission checks and store writes are separate operations. Intake and the next checkpoint are separate too. This leaves gaps for revocation races, loss before checkpoint and competing owners. No automatic exactly-once external effects or multi-writer guarantee follows.

## Running the examples

Run from `runtime` with JDK 22 for the room tests. Use a fresh scratch path for each experiment.

~~~bash
set -eu
root=$(mktemp -d)
export DVERGR_HOME="$root/home"
for phase in checkpoint answer replay; do
  clojure -M:test -m is.simm.simulation.network-test "$phase" "$root/store"
done
~~~

For the optional numerical test, use JDK 27 with the preview options supplied by the alias. Raster stays outside the default runtime dependencies.

~~~bash
clojure -M:test:raster-test -e "(require 'is.simm.simulation.raster-test) (clojure.test/run-tests 'is.simm.simulation.raster-test 'is.simm.simulation.dynamics-test)"
~~~
