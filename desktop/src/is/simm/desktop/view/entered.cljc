(ns is.simm.desktop.view.entered
  "What people have just entered, by the handler that hears of it. The code of a
   view answers later than somebody types, and a simulation on the server later
   still. Until then an input keeps what was entered, or letters would vanish
   and a second click on + would count from the old number.")

(def patience "How long an entry waits for an answer, in ms." 1000)

(defn values "Of the inputs in the tree a view describes: handler to value."
  [tree]
  (into {} (keep (fn [x] (when (vector? x) (when-let [h (get-in x [1 :on-change :handler])] [h (get-in x [1 :value])]))))
        (tree-seq vector? #(nth % 2 nil) tree)))

(defn settle
  "Drops what no longer counts from `entries`, maps of `:value`, `:n` for the
   number of the event and `:at`. The code has answered up to event `seen`. An
   entry that the view has taken over stays as long as the view keeps it, so
   that 1.50 is not rewritten to 1.5, and goes with the first other value."
  [entries tree seen now]
  (if (empty? entries) entries
    (let [shown (values tree)]
      (into {}
            (keep (fn [[handler {:keys [value n at taken?] :as entry}]]
                    (cond (> n seen) [handler entry]
                          (= value (get shown handler)) [handler (assoc entry :taken? true)]
                          (and (not taken?) (< (- now at) patience)) [handler entry])))
            entries))))
