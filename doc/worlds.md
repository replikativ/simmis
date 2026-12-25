# Worlds: shared simulations in 3D

This is an experiment. A world is a simulation or a game that several people
watch and change together. It consists of two files in a Memory:

* `town.world.clj` holds the rules in Clojure: how it starts, what happens in each
  step and what is shown.
* `town.scene.js` beside it draws that in 3D with [three.js](https://threejs.org/)
  and passes on what people do.

Open the `.scene.js` file to join. Everybody who has it open sees the same
world. It runs while somebody watches. For an example copy
[town.world.clj](../examples/worlds/town.world.clj) and
[town.scene.js](../examples/worlds/town.scene.js) into a folder of a Memory.

| Control | Effect |
|---|---|
| **Pause** | Stops this branch for everybody. |
| Slider and **Live** | Look back up to five minutes. The others stay where they are. |
| **Branch here** | Goes on from this moment beside the original, so you can change something in one of them and compare the figures. Up to eight branches. |

Branches meet the same luck, so they differ only by what people changed. If you
save new rules, the world starts anew. **It is not kept**: branches and what
happened end when the server restarts or the rules change.

## Let an agent build one

Ask an agent of the room, for example “Build a 3D simulation of our ferry that shows
whether a third boat would shorten the queues”. It reads
[the guide](../runtime/resident/is/simm/desktop/worlds.md), writes both files as a
proposal and tries them with `simmis_world` first. The tool runs the draft for some
simulated seconds without an audience. It reports errors with their line, key
figures over time and how long a step takes, and takes a picture of the scene.
The agent can ask its model what the picture shows, which costs a model call.

A world that runs is not a model that is right. Look for the assumptions in the
rules file, compare its figures with what you measured, and ask for a source of
each number.

## Run it on a server

| Variable | Value |
|---|---|
| `SIMMIS_LIVE_PORT` | Port for the live connection, by default the one after the desktop's. It opens on this computer only when somebody first joins a world. |
| `SIMMIS_LIVE_URL` | Where browsers find that port behind a proxy, such as `wss://live.example.org/`. |
| `SIMMIS_BROWSER` | Chrome, Chromium or their headless shell for pictures, by default the one in `/usr/bin`. |

Pictures need Linux with `bubblewrap`. The browser runs for one picture at a time,
apart from the server's files and without a network, with at most 1.5 GB of memory
if systemd can limit it. Without a browser agents can still try the rules.

Rules run in an interpreter without files, network or Java. A step that takes longer
than a second stops the world. Nothing limits the memory that rules use, so
let only people you trust write them. A scene runs in a frame that cannot reach the
desktop, its session or a network. Some browsers run that frame together with the
page, where a scene that loops without end freezes the tab.
