;; One campaign per team. The host stamps each observation's slot.
{:revision :coordinator/v1
 :initial {}
 :observe (fn [s event]
            (let [v (:value event)] (assoc s (:slot v) (:data v))))
 :answer (fn [s q]
           (if (= q :next)
             (or (and (nil? (:selected s)) [:wait])
                 (and (nil? (:reports s)) [:delegate :evaluator (:selected s)])
                 (and (nil? (:water s)) [:consult :water])
                 (and (nil? (:sources s)) [:consult :sources])
                 (and (not= (:water s) (:sources s)) [:replace :lead :consensus])
                 [:done])
             (and (= (:water s) (:sources s)) (= true (get (:water s) q)))))}
