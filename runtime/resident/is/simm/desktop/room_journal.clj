(ns is.simm.desktop.room-journal
  "Calendar pages are ordinary Markdown in a reviewed Memory fork.
   The links are the hierarchy. No separate summary database or clock."
  (:require [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.time Instant ZoneOffset]))

(defn day [millis]
  (str (.toLocalDate (.atOffset (Instant/ofEpochMilli millis) ZoneOffset/UTC))))

(defn paths [room millis]
  (let [[year month date] (str/split (day millis) #"-")
        root (str "Journal/" room "/" year)
        period (str root "/" month)]
    [(str period "/" date ".md") (str period ".md") (str root ".md")]))

(defn- stem [path] (str/replace path #"\.md$" ""))

(defn guidance [[daily monthly annual :as pages]]
  (when pages
    (str "\nJournal paths (day, month, year UTC): " (pr-str pages)
         "\nIf there is durable news, maintain this hierarchy in the same proposal. "
         "Read existing pages first. Keep each concise, with a heading and a short account of what changed."
         " In " daily " append a grounded entry with precise citations beside claims and link relevant edited subjects using [[full/path]]."
         " In " monthly " summarize the month's developments with [[" (stem daily) "]]."
         " In " annual " synthesize major themes with [[" (stem monthly) "]]."
         " Leave an overview untouched if it already links the child and the broader meaning has not changed."
         " Preserve prior citations. The host adds missing batch references and calendar links to edited pages. Account for all posts, marking derivative copies as repeats without counting them as independent corroboration. Keep superseded values in the daily record and unresolved disagreements visible in higher summaries."
         " Recheck the subjects against the overview. Do not write other Journal paths."
         " If nothing is worth retaining make no changes at all.\n")))

(defn validate!
  "Require a path from the overview to the complete new evidence. Check
   parsed Markdown links, so quoted syntax inside code never counts."
  [[daily monthly annual :as pages] sources changes]
  (let [journal? #(str/starts-with? % "Journal/")
        subjects (remove journal? (keys changes))
        links #(get-in changes [% :targets])
        needs! (fn [ok] (when-not ok (throw (ex-info "Incomplete journal" {:reason :journal}))))]
    (needs! (= (set pages) (set (filter journal? (keys changes)))))
    (needs! (= sources (get-in changes [daily :added])))
    (needs! (or (empty? subjects) (some (links daily) subjects)))
    (doseq [[parent child] [[annual monthly] [monthly daily]]]
      (needs! (contains? (links parent) child)))
    (doseq [page pages]
      (needs! (set/subset? (get-in changes [page :prior-targets]) (links page))))))
