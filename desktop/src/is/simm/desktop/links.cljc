(ns is.simm.desktop.links
  "Which web addresses of a message get a card. The browser asks for these and the server for no others."
  (:require [clojure.string :as str]))

(def ^:private most 3)

(defn in-text
  "The first https addresses of a message, without those in code."
  [text]
  (->> (str/replace (or text "") #"(?s)```.*?(?:```|$)|`[^`\n]*`" " ")
       (re-seq #"https://[^\s<>\"\]]+")
       (map (fn [link]
              (let [link (str/replace link #"[.,;:!?*'~]+$" "")
                    ;; A bracket belongs to the address only if it was opened there.
                    open (count (re-seq #"\(" link)) close (count (re-seq #"\)" link))]
                (if (> close open)
                  (subs link 0 (nth (iterate #(str/last-index-of link ")" (dec %)) (count link)) (- close open)))
                  link))))
       distinct (take most) vec))
