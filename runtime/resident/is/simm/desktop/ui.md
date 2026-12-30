# Presenting a model or a record

Start with the host. Use a typed page for real records, Inputs for model
events, Results for precise measures and comparisons, and Report for a
custom reading. A scene can still draw and interact on its own canvas.

## Discover the fields in a Run

```clojure
(require '[simmis.memory :as mem] '[simmis.ui :as ui])
(:properties (mem/open memory-id))  ;; published schema visible to this Run
```

Each field has :id, :label, :kind (string) and :required. Properties also
carry :role, :key (e.g. "dock/capacity"), :many and, where relevant,
:choices or :target. Use :fields on that snapshot for query attributes.
Property IDs belong to the schema. Actions declare their own arguments.
Use simmis_action to propose an available action for a person's decision.

To model one quantity, explicitly choose a local ID, units, range and
initial value. Never automatically bind a page to a model by name or copy
private records into a shared view. For example, in a .model.clj file:

```clojure
(def simmis-interface
  {:inputs [{:id :capacity :type :integer :label "Capacity (pallets)" :min 1 :max 50}]})
```

Return :capacity at the top level of view. Apply submits one event
{:type "capacity" :value 12}. Validate it in step. The input in the
compiled frame has :kind "integer". Read simmis_world for the full contract.

## Compose one reading in ordinary Clojure

```clojure
(defn reading [n]
  [[:card "Dock" [["Waiting" (str n " pallets")]]]
   [:table ["Stage" "Pallets"] [["Waiting" n] ["Shipped" nil]]]
   [:bars ["Stage" "Pallets"] [["Waiting" n]]]])
```

* In a Run, (ui/compose (reading 12)) validates and previews inert data.
  It does not publish or display anything. Test a complete model with
  (simmis.simulation/trial source {:seconds 0}) for the opening frame or
  {:seconds 1 :inputs json-text} to exercise the controls. Inspect "report"
  in the JSON frames. A live desktop playtest also needs a matching .scene.js.
* In a model, return the original vectors under :simmis-report in view,
  alongside :metrics. The host checks each public reading. No imports
  needed. Keep measurements numeric and format display strings separately.
* In a private Markdown notebook, put the function and
  (simmis.ui/show (reading 12)) in one clojure fence. One show per
  evaluation. Only notebook evaluation emits a receipt. A notebook may
  read admitted pages via simmis.wiki/find. It has no Run Memory handle.

Use 1–6 components, 16000 printed characters total. All rows are vectors.
Cards take 1–12 distinct label/text pairs, nonblank strings up to 240
characters including the title. Tables take 1–10 unique column headings
(up to 60 characters), 1–50 rows of matching width, strings up to 240
characters (4000 total), safe integers, finite doubles, booleans or nil
(shown as —). Bars require two columns, nonblank labels up to 60 characters
and nonnegative numbers. Use Results for signed comparisons. No HTML,
callbacks or automatic actions. Opening a report never executes a command.
