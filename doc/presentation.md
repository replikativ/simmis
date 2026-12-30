# One model, several views

A person trying a delivery schedule, a planner inspecting last week's
forecast and a player driving through the intersection need different
screens. They should agree on what happened, where, and under which rules.

## What works now

A model describes what it exposes. A view chooses what to emphasize. The
host connects it to a particular source and decides what can happen there.
This is the Page in the [specification](spec.md#what-it-is-for).

| Source | What can be composed today | What can happen |
|---|---|---|
| A typed page | Fields, references and the available actions | Submit a named action against a revision for host checks (C2, D2) |
| A private notebook execution | A stack of cards, tables and bars | Read an inert receipt. Opening it never reruns code |
| A simulation frame | Inputs and Results beside a custom scene | Submit an input on a live copy. Look back without changing it (S1, S12, S13) |
| A trial | The same interface data and public frames | Inspect them, supply events to another trial or draw with the camera |

For instance, this works in a personal room REPL today.

```clojure
(defn comparison [near far]
  [[:card "Wait" [["Unit" "seconds"]]]
   [:bars ["Stop" "Seconds"] [["Near" near] ["Setback" far]]]])
(simmis.ui/show (comparison 16.3 4.5))
```

These example numbers are fixed. A notebook result is private, and never
becomes a subscription by being displayed. For a live example try the
[freight model](../examples/worlds/freight.model.clj). The standard form
and the hand-drawn [scene](../examples/worlds/freight.scene.js) can both
change capacity. The scene interprets and draws the load at three moments.
Only the model computes which peak crosses capacity.

## Boundaries to keep

* **Model.** Describe fields and measures using public data. Keep input
  validation and consequences in the rules. Keep provenance and assumptions
  in the study. Derive field ranges from it where appropriate. A field range
  is neither an inference prior nor evidence of accuracy.
* **View.** Functions over data can choose, arrange, derive and label what a
  person sees. A user can change an unsubmitted value, filter or camera
  locally. A new frame updates the reading without replacing the edit.
  Layout, focus and hover never become simulation state.
* **Host.** Keep source identity, access, history, copy selection, status
  and decisions visible and under host control. Resolve an intent for the
  current viewer at use time. A simulation input cannot execute a business
  action. The explicit path from a trial to a draft stays under S4.
* **Custom drawing.** A scene gets public frames and declared assets inside
  its existing isolation boundary. Raw input maps remain available for nudging
  a truck, dragging a stop or submitting a single compound decision. A scene
  has no handle on the desktop, credentials or real-world actions.

## Next consolidation (74, proposed)

1. Extract the existing notebook component validation and rendering into
   reusable functions. Keep the `simmis.ui/show` entry point and bounded
   inert receipts. Reuse the value card already shared with collections.
   Start with the same card and scalar table in a notebook and a simulation.
   A report bar currently requires nonnegative values. Preserve that
   constraint and the signed comparison in Results when sharing chart code.
2. Separate the public reading, display formatting and edit buffer. Reuse
   field rendering from `memory.forms`, including keyboard operation.
   Pass a value and a local dispatch function to the host component.
   Keep the adapters for typed page actions and simulation events separate.
   The same field can feed a text-based action form and a numeric model input.
3. Use Spindel to project just the values a component needs. Keep field
   identity stable across ticks, and scope edits to the source revision
   or simulation model and copy. Keep rendering on the animation clock
   inside the scene. Test a remote change while typing, disconnect during
   Apply, narrow screens, and switching into and out of a playtest.
4. Test the extracted components by composing a freight dashboard and a
   business report from ordinary Clojure values. Require the same labels,
   units, missing-value treatment and accessible names. Check that opening
   either produces no effects, and that a synthetic event produces the
   same request as a user gesture.

Before offering saved interactive pages, specify source admission,
audiences, evaluation limits and which intents the host can offer. A
personal notebook execution, live simulation and shared room page have
different audiences. Sharing view code must never implicitly share data.
This iteration introduces no new interpreter, file type or permission.

## Design references

[JSON Forms](https://jsonforms.io/docs/uischema/) separates layout from
data. Simmis can let Clojure functions arrange components and keep layout
out of the model. [Streamlit forms](https://docs.streamlit.io/develop/concepts/architecture/forms)
illustrate explicit submission. For a shared simulation, one submitted
field avoids overwriting another viewer's unrelated changes. For several
values that must change together, use one compound event.
[re-frame's effect handlers](https://day8.github.io/re-frame/EffectfulHandlers/)
show how describing effects as data makes a handler testable. Here the host
owns dispatch, and Spindel already handles reactive updates.
