# Writing a view

A view is a page of Simmis that you write as one file of a Memory, such as `Sales/pipeline.view.clj`: a form, a dashboard, a list to work through, or the controls of a simulation. Whoever opens the file gets it, with the data of the moment. You say what to show. Simmis draws it in its own look, light or dark, on any width, so there are no styles, colours or HTML.

Work in small steps: write the file, call this tool with its `path`, fix what it reports, then try the view with `actions`.

```clojure
(ns pipeline
  "Offers we wait for. Each offer is a note in the folder Offers."
  (:require [clojure.string :as str]))

(def title "Offers")
(def sources {:offers "Offers"})

(def states ["Open" "Won" "Lost"])
(def draft (atom {}))

(defn new-offer []
  (ui/card {:title "New offer"}
    (ui/field {:label "Title" :value (:title @draft) :on-change #(swap! draft assoc :title %)})
    (ui/field {:label "Value" :type "number" :help "CAD" :value (:value @draft) :on-change #(swap! draft assoc :value %)})
    (ui/button {:kind "main" :disabled (str/blank? (:title @draft))
                :on-click (fn [_]
                            (app/save! :offers (assoc @draft :state "Open"))
                            (reset! draft {}))}
      "Save offer")))

(defn view [{:keys [offers]}]
  (let [open (filter #(= "Open" (:state %)) offers)]
    (ui/column
      (ui/figures {:items [{:label "Open offers" :value (count open)}
                           {:label "Their value" :value (reduce + 0 (keep :value open)) :unit "CAD"}]})
      (ui/row
        (ui/card {:title "Open"}
          (for [offer open]
            (ui/row {:key (:file offer)}
              (el/p (el/strong (:title offer)))
              (ui/choice {:label "State" :value (:state offer) :options states
                          :on-change #(app/save! :offers (assoc offer :state %))}))))
        (new-offer)))))
```

## Data

- `(def title "Offers")` is what the page is called: one text without quotation marks in it. Otherwise it gets the words of its file name.
- `sources` names what the view shows, relative to the folder of the view. A folder gives its notes, as a vector of maps. The head of a note (`key: value` lines between `---`) gives the keys, its text is `:body`, its path `:file`. A `NAME.world.clj` gives what the `view` of its rules gives, as it runs, about four times per second (see simmis_world). A scene gets all ten.
- `(view {...})` gets one map: a key for each source, `:me`, the name of who looks, `:today`, such as "2026-12-25", and with a world also `:past`, a vector of `{:second :metrics}`. A source is nil until it has arrived. `view` runs again whenever something changes, so it must be fast and only describe.
- What somebody is typing or has selected goes in a `(def x (atom ...))`. It belongs to one person and is gone when they leave. What should last is a record.

## Doing something

Only in a handler, that is while a person uses the view:

- `(app/save! :offers record)` saves a record as a note in that folder: a new one, or with its `:file` the existing one. It is saved as the person, and only in the folders that `sources` names. Use plain values: text, numbers, true or false. `:title` gives a new note its name.
- `(app/open! path)` opens a file of this Memory, such as `(:file offer)`.
- `(app/send! {:type "boats" :value 3})` sends an input to the rules of the worlds.

There is no network, timer or access to other files. Dates are texts such as "2026-12-25", which `compare` puts in order.

## Parts

All take a map first, which may be left out where there is nothing to say, then what is inside. Use `:key` in a `for`, such as the file of a record.

- `(ui/column ...)`, `(ui/row ...)` arrange what is inside. A row breaks where it is narrow. `(ui/card {:title} ...)`, `(ui/note {:kind} ...)` with kind `"warning"`, `"good"` or none.
- `(ui/figures {:items [{:label :value :unit :than}]})` shows key figures, `:than` is what to compare with.
- `(ui/field {:label :value :type :help :placeholder :on-change})` with type `"text"`, `"long"`, `"number"`, `"date"`, `"email"` or `"tel"`. A number arrives as a number, or nil when empty.
- `(ui/choice {:label :value :options :help :on-change})`, options are texts or `[value text]`. The value arrives as text.
- `(ui/stepper {:label :value :unit :min :max :step :help :on-change})` and `(ui/slider ...)` with the same keys give numbers.
- `(ui/button {:kind :disabled :on-click} "Save")`, kind `"main"` for the one that matters most.
- `(ui/records {:columns [["title" "Title"] ["value" "CAD"]] :rows offers :empty "None" :on-open f})` is a table. `f` gets the number of the row.
- `(ui/chart {:kind :title :unit :x :series [{:label :values}]})`, kind `"line"` or `"bars"`, at most four series in one unit.
- `(ui/scene {:file "ferry.scene.js"})` shows the 3D scene of a world.
- `(ui/timeline {})` pauses the world for everybody and looks back up to five minutes.
- For text: `el/p`, `el/h2` to `el/h4`, `el/ul`, `el/ol`, `el/li`, `el/strong`, `el/em`, `el/small`, `el/code`, `el/pre`, `el/div`, `el/span`, `el/table` and what goes in it.

Only `clojure.core`, `clojure.string`, `clojure.set` and `clojure.math` exist besides `ui`, `el` and `app`.

Say what a figure means and what it does not. Show what is missing or wrong next to where it can be fixed, and keep the most important thing on top.
