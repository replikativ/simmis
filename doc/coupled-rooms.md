# Coupling a council to a water system

[Runtime API](../runtime/src/is/simm/simulation/coupled.clj) · [Executable basin example](../runtime/test/is/simm/simulation/coupled_test.clj) · [Single-room dynamics](room-dynamics.md)

A council meets every two days. Its bulletin office publishes every second meeting. Two reservoirs update daily. The same clock tree can run live, advance an immutable snapshot, or forecast how weather affects both water levels and council decisions.

## Wiring and time

Each path names one binding from `room/bind!`. The example creates separate Dvergr rooms with parent IDs matching the path tree. Paths describe timing and routing. They confer no authority over the rooms.

~~~clojure
(require '[is.simm.simulation.coupled :as coupled])

(def west [:basin])
(def east [:basin :east])
(def board [:basin :council])
(def office [:basin :council :office])

(def layout
  {:every {west 1 east 1 board 2 office 2}
   :links {[west :draw] [board :quota]
           [east :draw] [board :quota]
           [board :west] [west :level]
           [board :east] [east :level]
           [office :decision] [board :quota]}})

;; bindings maps each path to a started room binding with a network.
(def basin (coupled/compose layout bindings))
(def dry {[west :rain] 0 [east :rain] 0})
(def start (coupled/snapshot basin))
(def predicted (coupled/step (:plan basin) start dry))
(= predicted (coupled/tick! basin 1 dry))
~~~

A link maps a destination input to one source cell or derived value. Unlinked inputs are external. Supply exactly those whose owners are due. The root runs every tick. Multiply periods along each path, so the office runs every fourth root tick. Local network schedules still use local ticks. A port holds its last value between ticks. A slow reader samples once and can miss intervening changes. Use an explicit accumulator to model totals.

All members due on the same tick read the preceding views. This gives feedback a defined delay. In the example, each reservoir starts with three units. The council permits a draw of one per reservoir while the combined level exceeds five. On day two, the council sees the end of day one, when two dry reservoirs held four units together. It closes the quota. The day-two draw still uses the old quota. On day four the office publishes that closure even as the council reopens after rain.

## Hierarchical inference

~~~clojure
(require '[org.replikativ.foerster.core :as f]
         '[org.replikativ.foerster.dist :as dist]
         '[org.replikativ.spindel.core :as sp])

(def climate (dist/categorical [[:wet 0.5] [:dry 0.5]]))
(defn rain [regime _tick _views]
  (let [p (if (= regime :wet) 0.8 0.2)]
    (dist/categorical [[0 (- 1.0 p)] [1 p]])))

(defn score [_regime tick views]
  (if (= tick 1)
    (reduce + (for [p [west east]]
                (Math/log (if (= 3 (:level (views p))) 0.9 0.1))))
    0.0))

;; Create this forecast at tick zero before advancing the live rooms.
(def model (coupled/forecast basin 2 climate {[west :rain] rain [east :rain] rain} score))
(sp/with-world inference-world
  @(f/infer model {:method :smc :particles 512 :seed 17}))
~~~

Each particle draws one shared regime for the entire horizon. The local rain draws are independent conditional on that regime. Site IDs include the room path, root tick and input. Score each observation once. The example scores two high-water reports on day one. It returns zero on day two to avoid counting the same reports again. The prior, input distributions and score are explicit host choices. The model returns the regime and final views. This is one joint Foerster model with hierarchical dependencies.

The chance of a high report is 0.74 in the wet regime and 0.26 in the dry regime. Given two high reports, the exact wet probability is 0.74² / (0.74² + 0.26²). The council stays open only if it rained in both reservoirs. Its conditional probability is 0.9² × (0.8² + 0.2²) / (0.74² + 0.26²). These are checks of synthetic assumptions. No real water-management policy is implied.

The model captures the clock and transition rules without room handles. Version those rules and use pure functions over immutable data. A host callback can still close over live state, so this is a programming contract. Forecasts do not run speakers, post messages or commit decisions. A live clerk answers a question about the actual quota after its own clock advances.

## Checkpoint and failure boundary

Use `coupled/checkpoint` for the layout and all member exports under one local clock fence. Pass that body to `history/capture!` on the owning root. Keep other writers quiescent. Reopen the required stores, create fresh bindings with the same room IDs and current capabilities, then call `coupled/compose` and `coupled/recover!` with the authorized archived body. Recovery checks the layout, all member exports and the relation between root and local clocks before activation. A store reference still requires the host to retain the actual substrate. A changed layout requires a separate migration.

One host owns the coupled clock. Use the coupled API for advances and snapshots. Direct signal readers can see intermediate publications. A bad transition fails before publication. A failed signal write, namespace initializer or external delivery can leave partial work. Keep intake closed during reconciliation. Check the root and member clocks before retrying. A duplicate root tick is refused. Use `network/resume!` for pending deliveries after a successful advance. No cross-store atomicity or distributed clock protocol is assumed.

To exercise a clean process restart between meetings, run from `runtime` with JDK 22.

~~~bash
set -eu
root=$(mktemp -d)
export DVERGR_HOME="$root/home"
for phase in write reopen; do
  clojure -M:test -m is.simm.simulation.coupled-test "$phase" "$root/archive"
done
~~~

For shared forecast scenarios, budgeted selection and retained ancestry, see [Search over organizations](organization-search.md).
