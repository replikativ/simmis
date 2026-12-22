(ns wiki-rollup.checker
  (:require [clojure.string :as str]))

(defn check [{:keys [files gold]}]
  (let [lines (str/split-lines (get files "/out/summary.md" ""))
        matches? (fn [i]
                   (let [s (str/lower-case (get lines i ""))]
                     (and (every? #(str/includes? s %) (concat (:shared gold) (get (:required gold) i)))
                          (not-any? #(str/includes? s %) (get (:forbidden gold) i)))))
        checks {:scope (= ["/out/summary.md"] (vec (keys files)))
                :shape (and (= 4 (count lines))
                            (every? true? (map (fn [n line]
                                                (and (str/starts-with? line (str n " | "))
                                                     (<= (count line) 240))) [1 2 2 4] lines)))
                :copy (matches? 0) :recent (matches? 1) :prior (matches? 2) :root (matches? 3)
                :evidence (not-any? #(re-find #"(?i)auto-approved|simmis:|https?://|independently confirmed" %) lines)}]
    {:checks checks :reward (if (every? true? (vals checks)) 1.0 0.0)}))
