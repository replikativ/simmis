(ns is.simm.lab.windows
  "Deterministic payload experiment. Counts JSON response bytes before transport.
   A fixed page of rows models range loading, independent of Datahike storage layout."
  (:require [jsonista.core :as json]))

(defn- row [n]
  {:id n :author (if (even? n) "Ana" "Ben")
   :text (str "Follow-up " n " · check the document list before contacting the applicant.")})

(defn- measure [responses]
  {:requests (count responses)
   :rows (reduce + (map count responses))
   :bytes (reduce + (map #(alength (json/write-value-as-bytes %)) responses))})

(defn sample [n panes]
  (let [rows (mapv row (range n))
        ;; Two panes share each interest. All windows stay fixed as unrelated
        ;; history grows. Cache a page once even when two windows overlap it.
        starts (mapv #(+ 3 (* 28 (quot % 2))) (range panes))
        windows (mapv #(subvec rows % (+ % 24)) (distinct starts))
        page-ids (distinct (for [i starts j (range i (+ i 24))] (quot j 64)))
        pages (mapv #(subvec rows (* 64 %) (* 64 (inc %))) page-ids)
        wanted (set (mapcat identity windows))]
    (when-not (every? (set (mapcat identity pages)) wanted)
      (throw (ex-info "Page coverage" {})))
    {:history n :panes panes :wanted (count wanted)
     :whole (measure [rows]) :window (measure windows) :page (measure pages)}))

(defn experiment [] (vec (for [p [1 20] n [320 32000]] (sample n p))))
