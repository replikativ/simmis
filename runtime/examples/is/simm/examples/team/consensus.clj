;; The stronger reviewer must reconsider every report, including previous passes.
{:revision :consensus/v1
 :initial {}
 :observe (fn [s event]
            (let [v (:value event)] (assoc s (:slot v) (:data v))))
 :answer (fn [s q]
           (if (= q :next)
             (or (and (nil? (:water s)) [:wait])
                 (and (nil? (:auditor-installed s)) [:replace :sources :auditor])
                 (and (nil? (:audit s)) [:consult :sources])
                 [:done])
             (and (= true (get (:water s) q)) (= true (get (:audit s) q)))))}
