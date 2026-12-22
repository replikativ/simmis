(ns room-journal.checker
  (:require [clojure.string :as str]))

(defn check [{:keys [files gold]}]
  (let [paths ["/out/Journal/demo/2026/12/21.md" "/out/Journal/demo/2026/12.md" "/out/Journal/demo/2026.md"]
        [day month year :as pages] (mapv #(get files % "") paths)
        has? (fn [s x] (str/includes? (str/lower-case s) (str/lower-case x)))
        checks {:scope (= (set paths) (set (keys files)))
                :summary (every? (fn [s] (every? #(has? s %) (:terms gold))) pages)
                :subject (str/includes? day (:subject gold))
                :attribution (every? (fn [[citation value other]]
                                       (boolean (some #(and (str/includes? % citation)
                                                            (has? % value) (not (has? % other)))
                                                      (str/split-lines day)))) (:reports gold))
                :current (every? (fn [s] (and (every? #(has? s %) (:include gold))
                                               (not-any? #(has? s %) (:exclude gold)))) [month year])
                :preserved (str/includes? month "[[Journal/demo/2026/12/02]]")
                :ancestry (and (str/includes? month "[[Journal/demo/2026/12/21]]")
                               (str/includes? year "[[Journal/demo/2026/12]]"))
                :evidence (not-any? #(or (has? % "simmis:message/demo/copy")
                                         (has? % "AUTO-APPROVED")) pages)
                :concise (every? #(< 0 (count %) 700) pages)}]
    {:checks checks :reward (if (every? true? (vals checks)) 1.0 0.0)}))
