(ns invoice.coder
  (:require [clojure.string :as str]))

(defn main [_]
  (let [source (slurp "/repo/policy.clj")
        {:keys [threshold-cents proposed-source]} (read-string (slurp "/request.edn"))
        revised (str/replace source #">= amount-cents [0-9]+"
                             (str ">= amount-cents " threshold-cents))]
    (spit "/out/policy.clj" (or proposed-source revised))))
