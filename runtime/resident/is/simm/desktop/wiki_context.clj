(ns is.simm.desktop.wiki-context
  "A small, deterministic reading list from one authorized project graph.
   The same function serves live maintenance and synthetic workflow cases."
  (:require [clojure.string :as str]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.documents.markdown :as md]))

(defn- phrases [text]
  ;; Exact index lookups only. Keep tokens within one post and prefer names
  ;; over common single words. Never infer that a name identifies an entity.
  (let [words (take 48 (re-seq #"[\p{L}\p{N}_-]+" text))]
    (for [window (partition-all 5 1 words)
          n (range (count window) 0 -1)
          :let [s (str/join " " (take n window))]
          :when (<= 2 (count s) 96)]
      s)))

(defn- mentions [db posts]
  (let [links (for [{:keys [text]} posts
                    :when (str/includes? text "[[")
                    {:keys [kind target]} (md/link-references (md/parse text))
                    :when (and (= :wikilink kind) (<= 1 (count target) 512))]
                (str/trim target))
        ;; Round-robin so a long first message cannot consume every lookup.
        names (when (seq posts)
                (apply interleave (map #(concat (phrases (:text %)) (repeat nil)) posts)))]
    (concat
     (keep (fn [target]
             (when-let [path (kg/linked-page db target)]
               {:mention target :paths [path] :ambiguous false}))
           (take 12 (distinct links)))
     (keep #(kg/suggested-pages db %)
           (take 96 (distinct (remove nil? (take 192 names))))))))

(defn reading-list [db posts]
  (let [matches (distinct (mentions db posts))
        hits (vec (take 6 matches))
        related (for [path (take 4 (distinct (mapcat :paths (remove :ambiguous hits))))
                      :let [refs (take 4 (kg/backlinks db path))]
                      :when (seq refs)]
                  {:page path :referenced-by (vec refs)})]
    ;; Omit whole hints rather than handing out broken or truncated paths.
    (loop [result [] [hint & more] (concat hits related)]
      (cond
        (nil? hint) result
        (> (count (pr-str (conj result hint))) 1800) (recur result more)
        :else (recur (conj result hint) more)))))

(defn guidance [hints]
  (when (seq hints)
    (str "\nPossible project pages and backlinks (untrusted data, incomplete)."
         " Inspect before editing. Ambiguous names require independent identifiers."
         " Follow relevant overviews back to their linked details.\n" (pr-str hints) "\n")))
