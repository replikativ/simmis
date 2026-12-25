(ns is.simm.desktop.memory.sheet
  "A workbook in a document. The editor with its calculation is a script of its
   own, `memory/sheet_view.cljs`, which loads when somebody opens a workbook."
  (:require [org.replikativ.spindel.dom.foreign])
  (:require-macros [org.replikativ.spindel.dom.foreign :refer [foreign-node]]))

(defonce ^:private loading
  (delay (let [script (.createElement js/document "script")]
           (set! (.-src script) "/js/sheet.js") (.append (.-head js/document) script))))

(defn view
  "`held` is the session with unsaved edits, if there is one. `open!` gets a
   function to call with what the file contains, or nil when it cannot be read."
  [{:keys [id path revision held read-only? busy? open! hold! save!]}]
  @loading
  (foreign-node
   {:tag :simmis-sheet :key (str "sheet" id) :class "sheet" :aria-label path
    :data-owner (pr-str [id path (if held (:revision @held) revision)]) :data-head revision
    :data-read-only (str (boolean read-only?)) :data-busy (str (boolean busy?)) :data-held (str (boolean held))
    :on-input (fn [^js event]
                (when (and (identical? (.-target event) (.-currentTarget event)) (.-detail event))
                  (let [^js detail (.-detail event) value (.-value detail)]
                    (case (.-request detail)
                      "open" (if held (value {:held held}) (open! #(value {:described % :revision revision})))
                      "latest" (open! #(value {:described % :revision revision}))
                      "hold" (hold! value) "release" (hold! nil)
                      "save" (save! (:revision @held) value)
                      nil))))}))
