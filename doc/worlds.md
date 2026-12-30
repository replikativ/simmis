# Worlds: shared simulations in 3D

This is an experiment. A world is a simulation or a game that several people
watch and change together. Keep two files and any optional media in a Memory.

* `town.model.clj` holds the rules in Clojure: how it starts, what happens in each
  step and what is shown.
* `town.scene.js` beside it draws that in 3D with [three.js](https://threejs.org/)
  and passes on what people do.
* `town.assets/` holds any models, images and sounds the scene declares.

Open the `.scene.js` file to join. **Source** shows its text and **Scene** what comes
of it, also before you save. Everybody in the room who has it open sees the same
simulation. It moves while somebody watches. For an example copy
[town.model.clj](../examples/worlds/town.model.clj) and
[town.scene.js](../examples/worlds/town.scene.js) into a folder of a Memory.

| Control | Effect |
|---|---|
| **Full screen** | Fills your screen with the scene, including in a playtest. **Controls** shows the toolbar. **Exit full screen** or Esc returns to the same view and copy. Available when the browser permits it. |
| **Pause** | Stops the simulation for everybody who sees it. |
| Slider and **Live** | Look back up to five minutes. The others stay where they are. |
| **Try something from here** | Goes on in a copy, from the time you look at. The original stays as it is. |
| Menu | Goes to the original or one of up to 50 copies, by people or agents. Each moves only while somebody looks at it. |
| **Keep**, name and **Delete** | Appear in a copy. A copy that nobody opens for 30 days is deleted, unless somebody keeps it. Deleting takes it away from everybody at once and cannot be undone. |

## Inputs and custom controls

Open **Inputs** to edit a value, then **Apply** or **Reset** that field. The
current value comes from the displayed tick. Other people can change it
while you edit. Apply sends one input to everyone on this live copy, even
when paused. Continue to process queued inputs. A recorded input can have
no effect if the rules decline it. Check the current value before retrying.
History is read only. A copy starts with its own values.

For example, the [receiving day](../examples/worlds/freight.model.clj)
derives limits from the study and also has a [custom dashboard](../examples/worlds/freight.scene.js).
Here is the minimal pattern for one field.

```clojure
(def simmis-interface
  {:inputs [{:id :capacity :label "Pallet positions" :type :integer :min 0 :max 100}]})

(defn init [_] {:capacity 10})
(defn step [s inputs _]
  (reduce (fn [s {:keys [type value]}]
            (if (and (= type "capacity") (integer? value) (<= 0 value 100))
              (assoc s :capacity value) s)) s inputs))
(defn view [s] s)
```

The generated field, a scene calling `world.send({type:"capacity", value:14})`
and a trial with `[{"at":0,"value":{"type":"capacity","value":14}}]` all
give the same request to the rules. Live inputs also carry the viewer's name.
Changing the file starts another simulation. Changing the value is an event
in this one. Neither operation changes a real warehouse.

The [model guide](../runtime/resident/is/simm/desktop/worlds.md) lists the
field types. A scene is free to draw a loading dock, accept a drag or send
more complex events. See [how views compose](presentation.md).

## Local media and lighting

For a shelter and paving texture in `town.assets/`, put these declarations
on separate lines in `town.scene.js`. The default function can be async.
Await initial loading so an agent's camera sees the complete scene.

```js
// @asset shelter.glb
// @asset materials/paving.webp
import {stage, texture, weather} from 'simmis/scene';
import {GLTFLoader} from 'three/addons/loaders/GLTFLoader.js';

export default async function town(world) {
  const view = stage({size: 20});
  const {THREE, scene} = view;
  const file = await world.file('shelter.glb');
  const model = await new GLTFLoader().parseAsync(await file.arrayBuffer(), '');
  scene.add(model.scene);
  const map = await texture(world, 'materials/paving.webp');
  const paving = new THREE.MeshStandardMaterial({map, roughness: 0.85});
  const ground = new THREE.Mesh(new THREE.PlaneGeometry(40, 40), paving);
  ground.rotation.x = -Math.PI / 2;
  ground.receiveShadow = true;
  scene.add(ground);
  const apply = weather(view, {surfaces: [paving]});
  apply({cloud: 0.7, wetness: 1, visibility: 80});
}
```

`world.file` returns a Blob for a declared name. The editor uses media at
the open revision, even while you edit scene text. A Run's camera uses its
workspace. In a playtest both use the proposal version, even if only an
asset changed. Missing or invalid declarations stop loading. The scene
has no filesystem or network access. Closing access prevents future reads.
Assets already delivered to a viewer can remain in memory.

Use up to 32 ordinary files, 4 MiB each and 8 MiB combined before base64
encoding. They all load at startup. Large file pointers are unsupported.
Use paths up to 160 characters with slash-separated parts starting with an
ASCII letter or digit, followed by letters, digits, underscores, dots or
hyphens. Extensions give media type hints (glb, webp, png, jpg, jpeg, ktx2,
ogg, wav, mp3). Decoding depends on the loader and browser. Keep decoded
images small. Use self-contained models and keep licence and source notes
in the Memory.

`texture` loads browser images as sRGB. Pass `{data: true}` for normal and
roughness maps. `weather` records the original light, fog and material values.
Cloud and wetness range from 0 to 1. Visibility is the positive distance
in scene units at which fog contributes 95% of the colour. Each call starts
from the original values, so `apply()` restores them. These are visual cues.
For weather that affects travel times, model it in the rules and draw from
the public state.

## Sharing a texture sheet

Import `atlas` and `texture` from `simmis/scene`. For example, suppose a
512 × 256 sheet has two 240 × 240 shopfronts with eight pixels of padding
around each one. Declare the sheet once in the scene.

```js
// @asset shops.png
const map = await texture(world, 'shops.png');
const sheet = atlas(map);
const cafe = sheet.region(8, 8, 240, 240);
const workshop = sheet.region(264, 8, 240, 240);
const [u, v] = sheet.uv(128, 128);
```

Use either region as the map on a material with standard 0 to 1 mesh UVs.
For a custom mesh, use the original map with coordinates from `sheet.uv`.
Both operations take pixel positions from the top left of the original
image. Pixel edges run from zero through `sheet.width` and `sheet.height`.
Fractional positions are allowed for vertices. Regions use integer positions
and positive integer sizes. Out-of-bounds inputs throw a range error.

Each region sets its own texture transform and shares the decoded image.
Start with an untransformed map. Repeat the edge colours into the padding
to reduce bleeding from adjacent tiles when viewed from afar. Dispose of
the maps when you finish using them.

## Smooth motion between steps

The browser can draw several times per simulation step. Keep your own camera
and controls on the browser clock. Use `follow` from `simmis/scene` to draw moving
objects between known positions. It waits one tick by default. Two ticks allow
for a missed update at the cost of another step of delay. At ten steps a second
that makes 200 ms in all. When updates stop, the scene holds the last known pose.

If the model has its own timeline, tell the scene when it jumps. For example,
a train can return to the depot while the simulation clock keeps advancing.

```js
const sample = follow(world, {
  bufferTicks: 2,
  continuous: (a, b) => a.state.trip === b.state.trip
});
each(() => {
  const f = sample();
  if (!f) return;
  const start = f.before.state.distance;
  train.position.x = start + (f.now.state.distance - start) * f.part;
});
```

Keep decisions, readings and input confirmations on the frames received by
`world.onFrame`. The in-between poses exist only in the drawing.

## What is kept

A simulation goes on where it was, also after the server restarts. Everything that
people do is on disk before anybody sees what comes of it, and the state is saved
once a minute and when the last person leaves. If the server is killed, the
simulation goes on from the last thing somebody did, or from the last saved state if
that is later. After that you can only look back as far as the last saved state.

A copy can begin at any tick. After each step, the simulation puts changed
state in the same order it will have on disk. If the order of a queue or a
list of destinations matters to the model, keep it in a vector.

Rules decide everything else, so other rules begin another simulation. If you
bring the earlier rules back, you find the earlier simulation again. The same rules
in another room or Memory are another simulation too.

Simulations live in the folder `simulations` of the server's data, one small
database each. They clear themselves while they run and when the last person
leaves. What people did, the saved states and the originals stay. Nothing deletes
the simulations of earlier rules yet.

## Copies and proposals

Use a copy to play under the same rules with different decisions. Other people
in the room can join by choosing that copy. A copy gives no privacy from
the other participants.

To test changes to the files together, open an **open proposal**, choose a
version and click **Playtest** by a changed model or scene. Everyone who
can read the proposal and opens that version in the same room shares its
simulation. Both files come from that commit, including an unchanged sibling.
The first visit starts from the model’s initial state. Each version has its
own history and copies, even for a scene-only edit. Switching versions leaves
the playtest. You can rejoin an older version while the proposal is open.

Accepting, rejecting or withdrawing closes playtests on the next access check.
Accepting publishes the files. Playtest state and decisions stay separate.
An agent can also try draft rules on its own with `simmis_world`.

The server advances each watched copy ten times a second. Kabel carries inputs
and complete views. A slow connection can skip a view. The scene can draw
between views. What a viewer reports about their position belongs to the
connection. Put any movement that has consequences in the model's inputs and
state. A player starts watching once the browser connects. Reconnecting
retires the previous connection and any actions still waiting to enter the
simulation. Closing the live connection service releases its viewers even
if the simulation service stays up.

A paused copy queues up to 64 inputs across its viewers. Further inputs
are skipped so **Continue** can still get through. If the rules fail on
a step, the simulation pauses and discards that step’s inputs. Check the
scene after reconnecting or seeing a warning before repeating an action.

A short trial with `simmis_world` is one run. Its rules report identifies the model,
input list and seed. It repeats selected steps from the same state. Check
`failure`, the number of `checked-steps` and the first `step-mismatch` tick if
present. A trial can miss a change at initialization or between checks.
Use a verified batch to check the entire history from initialization.

## Repeat a playtest in the background

The room owner can ask the room agent to start a batch. Give it the model
path and the proposal ID, version and tip shown in the playtest. For example,
ask it to run 64 repetitions of 10 seconds starting at seed 7, add a shop at
second 2 each time and report the means. Each repetition begins at `init`.
Seeds run from 7 through 70. The batch leaves the shared world alone. Closing
the browser or ending the conversation lets it continue.

Use the agent's `simmis_simulation` tool or the MCP command
`simmis_simulation-job`. MCP takes the room, memory and generation separately
and a Memory-relative model path. Both take the same playtest fields on every call.

| batch | Other fields |
|---|---|
| start | seed, repetitions, seconds, optional inputs as in a trial, optional workers and verify |
| status | batch_id |
| cancel | batch_id, attempt |
| resume | batch_id, attempt, optional workers |

Save the receipt. Sending the same start request returns the same experiment.
The first seed is between 0 and 2147483647. Choose 1–100000 repetitions of
1–60 whole seconds. The host has two worker slots for batches. Each batch
uses one by default. A busy host refuses the request until slots are available.
Parallel workers return the same seed order. They cannot accelerate a single
long step. A batch needs 1–32 distinct, finite numeric metrics from the final view.

`done` counts saved repetitions. The host saves every eight and at the end.
After cancellation or a server restart check status. Once the old attempt has
stopped, resume it explicitly. An unfinished group may be computed again.
Only a completed batch with `settled?` true returns `means`. Keep the original
inputs with the input ID. Access ends when the proposal closes or the grant
changes. A revision has a separate pin. A resumed batch requires the original
model and engine version. Nothing is accepted or applied to a running world.

For at least two completed repetitions, the settled result also gives
`sample-sd` (sample standard deviation across seeds) and `mean-se` (that
deviation divided by the square root of the count). The latter estimates
Monte Carlo error assuming independent repetitions. One repetition
supplies no estimate of spread. To compare paired outcomes, report their
difference as another metric from the same seed, as in the [Vancouver
study](studies.md). Two separate means do not carry the covariance.

A completed batch also reports a `result-id` and an `explanation`. Save both
with the figures. The result ID covers the path, proposal version and commit,
parameters, input ID, any checked study ID, replay status, sample count and
figures. Changing the worker count or resuming does not change that identity.
Use `batch_id` to look up the job. A result ID cannot retrieve anything.

These are sample means under the rules. Repetition cannot measure model bias
or improve a deterministic answer. Use matched seeds to compare two proposals.

### Check that a batch repeats

Use `verify=true` on **start** when you need to check a result. Each seed runs
twice from initialization in separate interpreters. This roughly doubles the
work. Only one of the two repetitions contributes to the figures. A checked
batch has its own ID, so asking for a check cannot reuse an unchecked answer.
Omit the flag on status, cancel and resume.

Save the playtest pin, path, inputs and receipt together. The receipt names the
model and inputs by content, the first seed, duration, number of repetitions,
clock rate and versions of the engine, Java, Clojure, SCI, Foerster and Boring.
The host retains the inputs with the batch. The receipt omits their contents.

* `repeatable?` is true only after the whole batch settles and the initial
  state, every subsequent state and the final public metrics matched for each seed.
* If the model [declares a study](studies.md#declare-assumptions-and-compare-two-resolutions),
  the declaration must also agree across both executions and all seeds, including
  after a resume. The completed check reports its content ID in `study-id`.
* On a difference, `mismatch` names a seed, tick and phase (`study`, `state` or `metrics`).
  No figures are released. Resuming that batch is refused. Inspect the rules,
  propose a correction and check the new version.
* An unchecked or unfinished run gives no assurance of repeatability.
  A match says nothing about how well the model predicts observations.

## Let an agent inspect a copy

Tell an agent which simulation and copy to inspect and what to check.
For example, “In copy 4, which trees did we flag? Does the map agree with
the shop counts?” It can read fields of the model's public view at one tick
with `simmis_simulation`. This also works when nobody is playing. Reading
a saved copy counts as opening it for the 30-day rule. The agent does not
join, advance the clock or create a copy.

To check what changed, ask for the last few ticks with recorded inputs.
For example, “Did the shop open and close again? Compare the local choices
around the last two changes in copy 4.” With `recent` set to 2 the agent sees
counts for up to two ticks, oldest first, with the selected fields before and
after each tick. It can request up to eight. Counts survive closing the copy.
Earlier views can be missing after a pause or when everyone has left. An
input can have no effect, and the model can change on its own. The history
cannot establish what someone saw or tried to do.

For a playtest, give the agent the proposal ID, version and tip shown above
the scene, along with the file path and copy. The camera draws the scene
from that version. For a published simulation it uses the agent’s workspace
scene, which can include draft edits. The camera has no
players' positions, personal controls or earlier frames. Its image can differ
from what somebody sees on their screen. Asking the model to interpret it
costs a model call. The camera keeps the original PNG for measurement. The
model may receive a smaller JPEG of the same dimensions.

## Let an agent build one

Ask an agent of the room, for example “Build a 3D simulation of our ferry that shows
whether a third boat would shorten the queues”. It reads
[the guide](../runtime/resident/is/simm/desktop/worlds.md), writes both files as a
proposal and tries them with `simmis_world` first. The tool runs the draft for some
simulated seconds without an audience. It reports errors with their line, key
figures over time and how long a step takes, and takes a picture of the scene.
The agent can ask its model what the picture shows, which costs a model call.

In the agent's REPL, [capture a draft as bytes](../runtime/resident/is/simm/desktop/worlds.md#capture-a-draft-as-bytes)
with `simmis.scene/render`. Supply source text and the declared assets directly
to try a new design before saving any files. The result includes the trial
summary, camera feedback, a PNG if available and hashes of the scene, used
assets and picture. A Run can compare images locally and choose which ones
to save or send for visual review. The camera sees no live room state.

For several pictures of the same moment, run the rules once. For example,
in an agent REPL with the three sources already in strings:

```clojure
(require '[simmis.simulation :as sim] '[simmis.camera :as camera])
(def trial (sim/trial rules {:seconds 6}))
(when-not (:failure trial)
  (def front (camera/draw street-code (:frames trial) {}))
  (def board (camera/draw dashboard-code (:frames trial) {}))
  (mapv #(select-keys % [:frame-sha256 :scene-sha256 :sha256 :scene]) [front board]))
```

Each draw uses the supplied JSON strings and the same offline browser as
`simmis_world`. Keep the seed, model and input IDs and the camera options
with the hashes. Label invented frames explicitly. A matching frame digest
shows that the bytes match. It cannot establish where they came from.

The installed `simmis.scene/render` is ordinary SCI code. Inspect it with
`(simmis.library/source 'simmis.scene)` and list shipped source digests with
`(simmis.library/source)`. These describe the bundled files, even if you later
redefine a function in your workspace. To share a variation, put it in your own
namespace in a Memory, then load it with
`(simmis.memory/with-sources [id] #(require '[coast.review :as review] :reload))`.
These functions belong in the agent REPL. Simulation rules still run in their
own deterministic interpreter.

## Ask what would happen

Ask an agent about a simulation that the room already has, for example “What would
change if the north bridge were closed for five minutes?”. With `simmis_simulation`
it goes on in a copy and also runs the same time without the change, with the same
luck. Under its answer you see the last figures of both and can open the copy, which
also stands in the menu above the scene. Nobody else is moved, and the original stays
as it is.

The agent can change only what the rules take as an input. For anything else it has
to propose other rules. Both figures come from one run at one moment, so a small
difference can be chance.

A world that runs is not a model that is right. Look for the assumptions in the
rules file, compare its figures with what you measured, and ask for a source of
each number.

### Save a decision in a draft

Ask the agent to compare packs of 20 and 40 drill bits in the
[stock model](../examples/worlds/stock.model.clj). This invented week starts with
four bits. Each second stands for one day with four to six requests. The larger
pack fills every request. The smaller one costs less. Choose according to the
goal of the trial.

For this example publish `Stock.model.clj` and the [order action](../examples/actions/order.action.clj)
at `Actions/order.action.clj` in the same Memory with a tool type and an order
type with an integer quantity. Use `simmis_simulation` with `from` set to
`start`, seven seconds and this JSON as the `inputs` string. Repeat with 20 in
the same Run.

```json
[{"at":0,"value":{"action":"Actions/order.action.clj","inputs":{"quantity":40}}}]
```

**Save action in a draft** on the chosen card runs that action in a new draft.
Only a single input at time zero qualifies. Its named arguments can be strings,
integers or booleans, up to 2,048 characters of JSON in all. The Memory must
still be at the revision used for the trial. If it has changed, try again.
Through MCP use `simmis_draft-trial` with room, memory, generation, run, trial
(the card’s decision ID) and a fresh command ID. Reuse that command ID on retry.

Review shows the recorded figures to people who can read the Run. The draft
contains the order alone. No simulated sales or stock changes enter the Memory.
Propose it for review as usual. Acceptance records the order internally and
stops if someone already placed it. Nothing goes to a supplier.

## Run it on a server

| Variable | Value |
|---|---|
| `SIMMIS_LIVE_PORT` | Port for the live connection, by default the one after the desktop's. It opens on this computer only when somebody first joins a world. |
| `SIMMIS_LIVE_URL` | Where browsers find that port behind a proxy, such as `wss://live.example.org/`. |
| `SIMMIS_BROWSER` | Chrome, Chromium or their headless shell for pictures, by default the one in `/usr/bin`. The snap of Ubuntu does not work. |

Pictures need Linux with `bubblewrap`. The browser runs for one picture at a time,
apart from the server's files and without a network, with at most 1.5 GB of memory
if systemd can limit it. Without a browser agents can still try the rules.

Rules run in an interpreter without files, network or Java. A step that takes longer
than a second stops the world. Nothing limits the memory that rules use, so
let only people you trust write them. A scene runs in a frame that cannot reach the
desktop, its session or a network. Some browsers run that frame together with the
page, where a scene that loops without end freezes the tab.

## Author and inspect an asset in a Run

In the agent's Clojure workspace, `simmis.art/sheet` draws an ordered vector
of named tiles. It returns PNG bytes, the SHA-256 of those bytes, sheet dimensions
and a map from each name to its top-left pixel rectangle. Every edge has four
extra pixels of the edge colour for texture filtering. Shapes are clipped to
their own tiles. Keep the recipe, measurements, attribution and PNG in the same
proposal. The [agent guide](../runtime/resident/is/simm/desktop/worlds.md#make-a-texture-sheet)
has a runnable example. The function has no access to files. The Run saves the
PNG through its existing workspace and the scene declares it like other media.

Use [the same image layers](../runtime/resident/is/simm/desktop/worlds.md#compose-pictures-from-bytes)
for a texture, a crop or a comparison. `simmis.art/inspect` measures supplied
bytes. `simmis.art/compose` draws a canvas without padding. Both the canvas
and the sheet take a map of source names to bytes, so the drawing recipe
can be saved separately and reused with new inputs. Keep originals if
permitted. Compare their hashes before rerunning the recipe. The recipe
records how to draw the picture. People still need to check the sources,
permissions and camera alignment before drawing conclusions.

For a draft that uses `stage`, pass `views` to `simmis_world` instead of
`from`. For example, use `"[[6,2,0],[0,2,6],[-6,2,0],[0,2,-6]]"` with
`at` set to `"[0,1,0]"`. The kit draws two to six views from left to right,
top to bottom on one canvas. All views share a target and a single update of
the scene. HTML overlays remain full size. Custom renderers must implement
the `views` field of the `simmis:look` event themselves. A picture can only
give evidence of what the scene actually drew. A question asks the model
about the combined image once. Use a single view to check fine details.
