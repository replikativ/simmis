# Worlds: shared simulations in 3D

This is an experiment. A world is a simulation or a game that several people
watch and change together. It consists of two files in a Memory:

* `town.model.clj` holds the rules in Clojure: how it starts, what happens in each
  step and what is shown.
* `town.scene.js` beside it draws that in 3D with [three.js](https://threejs.org/)
  and passes on what people do.

Open the `.scene.js` file to join. **Source** shows its text and **Scene** what comes
of it, also before you save. Everybody in the room who has it open sees the same
simulation. It moves while somebody watches. For an example copy
[town.model.clj](../examples/worlds/town.model.clj) and
[town.scene.js](../examples/worlds/town.scene.js) into a folder of a Memory.

| Control | Effect |
|---|---|
| **Pause** | Stops the simulation for everybody who sees it. |
| Slider and **Live** | Look back up to five minutes. The others stay where they are. |
| **Try something from here** | Goes on in a copy, from the time you look at. The original stays as it is. |
| Menu | Goes to the original or one of up to 50 copies, by people or agents. Each moves only while somebody looks at it. |
| **Keep**, name and **Delete** | Appear in a copy. A copy that nobody opens for 30 days is deleted, unless somebody keeps it. Deleting takes it away from everybody at once and cannot be undone. |

## What is kept

A simulation goes on where it was, also after the server restarts. Everything that
people do is on disk before anybody sees what comes of it, and the state is saved
once a minute and when the last person leaves. If the server is killed, the
simulation goes on from the last thing somebody did, or from the last saved state if
that is later. After that you can only look back as far as the last saved state.

Rules decide everything else, so other rules begin another simulation. If you
bring the earlier rules back, you find the earlier simulation again. The same rules
in another room or Memory are another simulation too.

Simulations live in the folder `simulations` of the server's data, one small
database each. They clear themselves while they run and when the last person
leaves. What people did, the saved states and the originals stay. Nothing deletes
the simulations of earlier rules yet.

## Let an agent build one

Ask an agent of the room, for example “Build a 3D simulation of our ferry that shows
whether a third boat would shorten the queues”. It reads
[the guide](../runtime/resident/is/simm/desktop/worlds.md), writes both files as a
proposal and tries them with `simmis_world` first. The tool runs the draft for some
simulated seconds without an audience. It reports errors with their line, key
figures over time and how long a step takes, and takes a picture of the scene.
The agent can ask its model what the picture shows, which costs a model call.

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
