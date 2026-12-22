# Programming rooms

A room program is Clojure code running in a Dvergr SCI sandbox. It can
wait for events over time. The host supplies the allowed operations,
validates inputs and owns the budget. A model **Run** accounts for a
particular request. It can finish while the program keeps waiting.

## Run a room program at the REPL

From `runtime/` start `clojure -M`. This runs the [team program](../runtime/resident/is/simm/rooms/team.clj)
in an isolated SCI resident. The two host operations simulate execution and
acknowledgement locally. No model or desktop session is needed.

```clojure
(require '[dvergr.room.resident :as r]
         '[is.simm.rooms.host :as rooms])

(let [ops {:execute {:invoke (constantly :completed)}
           :ack {:invoke (fn [request] (println "Acknowledged" request))}}
      opts (rooms/resident :team (rooms/source :team) ops nil)
      session (r/open! (assoc opts :initial []))]
  (try
    (prn (r/step! session {:id 1 :request [:delegate :research]}))
    (prn (r/step! session {:id 2 :request [:wait]}))
    (prn (select-keys (r/observe session) [:state :position]))
    (finally (r/close! session))))
```

The first step returns `:completed`, the second returns `:wait`. The observed
state is `[[:delegate :research] [:wait]]` at position 2. Each step feeds
one input to the same Spindel task. The [campaign host](../runtime/resident/is/simm/rooms/team_host.clj)
validates the current lead, enforces ordering and bounds work in the real
exercise. This example uses volatile state. A durable resident also needs
host-controlled storage, workflow ID and revision.

## Change the program

Read the [program](../runtime/resident/is/simm/rooms/team.clj) alongside
the [host](../runtime/resident/is/simm/rooms/host.clj). Try changing the
return value of the mock `:execute` operation above. Observe both the
response and the state recorded after each input. For an example with
a business decision see [invoice](../runtime/examples/is/simm/rooms/invoice.clj).

Treat external effects separately from program state. Store the request
identity before dispatch. Record the outcome and advance the durable
cursor together where supported. If an external result is unknown,
reconcile it before trying again. Replaying state alone cannot tell you
whether a service acted on a request.

See [recurring work](workflows.md) for deployed activities and
[experiments](experiments.md) for rehearsing a change in isolation.
