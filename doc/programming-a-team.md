# Programming a Dvergr team in Simmis

See [three room programs](room-programs.md) for the interpreted team, evolution and invoice workflows and [intake](intake-room.md) for continuous processing.

Start with the [running example](../runtime/test/is/simm/examples/team_walkthrough.clj). It uses the same four persistent participants and real disposable stores as the restart test, with the deliberate interruptions removed. One process runs one campaign.

If you're writing an agent, start at **1**. If you're adding a new kind of work, start at **3**. If you're modeling a system for the agents to change, start at **4**.

## 1. Write a participant

A resident source file evaluates to a Clojure map in SCI. Every accepted observation has an ID, a sender and a value. The runtime folds the event into state with `:observe`. A caller asks a question and gets the value of `:answer`. Both functions must be pure because installing a replacement replays the observations.

Here is the entire [coordinator](../runtime/examples/is/simm/examples/team/coordinator.clj).

~~~clojure
;; One campaign per team. The host stamps each observation's slot.
{:revision :coordinator/v1
 :initial {}
 :observe (fn [s event]
            (let [v (:value event)] (assoc s (:slot v) (:data v))))
 :answer (fn [s q]
           (if (= q :next)
             (or (and (nil? (:selected s)) [:wait])
                 (and (nil? (:reports s)) [:delegate :evaluator (:selected s)])
                 (and (nil? (:water s)) [:consult :water])
                 (and (nil? (:sources s)) [:consult :sources])
                 (and (not= (:water s) (:sources s)) [:replace :lead :consensus])
                 [:done])
             (and (= (:water s) (:sources s)) (= true (get (:water s) q)))))}
~~~

Suppose the host tells the lead that two trials are available. Here and below keywords stand in for UUIDs, and the example omits program references.

~~~clojure
(p/tell! controller [:research :lead] :selected
         {:slot :selected :data [:trial-a :trial-b] :role :host})
(p/ask! controller [:research :lead] :next)
;; => [:delegate :evaluator [:trial-a :trial-b]]
~~~

The first call records a fact. The second just reads a decision. Asking again before delivering more evidence returns the same request. To ask for a referral, use the **report** ID as the question instead of `:next`.

## 2. Choose the team

The [team binding](../runtime/examples/is/simm/examples/team_host.clj) declares roles and allowed successors.

~~~clojure
(def initial {:lead :coordinator :evaluator :reviewer :water :water :sources :sources})
(def upgrades {:lead :consensus :sources :auditor})
~~~

A role is an address in a room. Each program name resolves to a reviewed Geschichte commit, path and digest. The walkthrough uses the example source files as its trusted inputs. Its host builds an allowlist per address, opens the Datahike journal and calls `p/install!`. On restart the [recovery exercise](../runtime/test/is/simm/simulation/team_test.clj) calls `p/restore!`.

The [evaluator](../runtime/examples/is/simm/examples/reviewer.clj) collects the assigned trial IDs. The [water reviewer](../runtime/examples/is/simm/examples/team/water.clj) receives balance and depletion violations. The [source reviewer](../runtime/examples/is/simm/examples/team/sources.clj) compares reporting links. Neither sees the other's vote.

For one concrete change, compare the source reviewer with its [successor](../runtime/examples/is/simm/examples/team/auditor.clj). Both can replay the same event.

~~~clojure
{:id :report-5
 :from :host
 :value {:expected {:west :gauge-a} :reports {:west :gauge-a}
         :misreports [{:step 1 :reason :false-report}]}}
~~~

The first reviewer answers true because the links match. The auditor also requires an empty vector of misreports, so it answers false. This change needs no new simulation. If the original observation had omitted misreports, replay alone could not recover them.

## 3. Execute a request and return an observation

The [team room](../runtime/resident/is/simm/rooms/team.clj) asks the current lead, publishes a checkpoint, performs the assignment and acknowledges it. Its [trusted host](../runtime/resident/is/simm/rooms/team_host.clj) checks each assignment and bounds the number of steps. The host derives the `:team/assignment` checkpoint address from the campaign scope, lead journal position and requested action. The restart exercise checks that the interrupted assignment keeps its address when the loop starts again. The walkthrough treats an unexpected wait as incomplete input.

The following is the request sequence in the five-design example, with IDs abbreviated.

~~~clojure
[:delegate :evaluator [id1 id2 id3 id4 id5]]
[:consult :water]
[:consult :sources]
[:replace :lead :consensus]
[:replace :sources :auditor]
[:consult :sources]
[:done]
~~~

The first three requests come from the coordinator. The fourth asks the host to replace that very coordinator. The [consensus policy](../runtime/examples/is/simm/examples/team/consensus.clj) reads the same journal, asks for a source auditor and waits for confirmation. The auditor's ballot is stored under `:audit`, preserving `:sources`. A referral needs both water and audit votes.

To add another action, change the requesting policy and implement its authorization, effect and resulting observation in the host. The verbs in the trace belong to this Simmis example. Dvergr supplies participant operations such as `tell!`, `ask!` and `replace!`. There is no general automatic dispatcher for arbitrary requests.

## 4. Define the world and the objective

The [basin model](../runtime/test/is/simm/simulation/coupled_test.clj) declares room paths, clocks, links, cells and rules. The council samples the previous levels every two ticks. Here is its declaration.

~~~clojure
(def council
  {:initial {:quota 1} :inputs [:west :east] :derived []
   :schedules [{:every 1 :write :quota :rule :policy/v1 :reads [:west :east]}]})
~~~

The schedule uses the council's local clock. The [coupled transition](../runtime/src/is/simm/simulation/coupled.clj) converts that clock to root ticks. This is a separate program from the team reviewing the council.

The [campaign](../runtime/test/is/simm/simulation/search_test.clj) proposes five designs and calls `search/generation!` with a wet-weather quota objective. Foerster normalizes the scores and resamples. The [review host](../runtime/examples/is/simm/examples/review_host.clj) later calls `search/evaluate!` with the [dry-weather assessment](../runtime/examples/is/simm/examples/basin_review.clj). The trusted host transfers ten evaluation units from the control room to
a manager Run and delegates them to its child. Search spends five units
and review spends five. The supervisor joins the tasks and waits for child
and parent wallet closure. On restart it supplies `:replay` to
`team/with-workload!`. The original debit and retained trial contents
must match. A missing batch stops the exercise before scoring. The review uses the assessment's `:assess` and `:summarize` functions. Its standalone `:next` callback is unused here because the lead chooses the next action.

The team uses deterministic policies. There is no LLM call, child team or continuously running reactive scheduler in this example. The team task runs until completion, pause or a missing observation. The evolution task reads a strategy signal after selection.

## Run it

From `runtime` with Clojure CLI and JDK 22, run the following in Bash. The test alias supplies the basin and storage fixtures.

~~~bash
./resident/run.sh walkthrough
~~~

For the interrupted version, run `./resident/run.sh team`. See [organization search](organization-search.md) for receipt identity, replay limits and the full evaluation contract.
