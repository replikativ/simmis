(ns is.simm.desktop.view.bench
  (:require [is.simm.desktop.view.chance :as chance] [is.simm.desktop.view.interpreter :as interpreter] ["fs" :as fs]))
(defn main [file]
  (let [t0 (js/performance.now) found (interpreter/load! (.readFileSync fs file "utf8") {} [])
        init (found "init") step (found "step") view (found "view") t1 (js/performance.now)
        run (fn [n s] (reduce (fn [s t] (step s [] {:dt 0.1 :tick t :random (chance/luck 7 t)})) s (range 1 (inc n))))
        s0 (init {:random (chance/luck 7 0)}) _ (run 200 s0) t2 (js/performance.now)
        s2 (run 1000 s0) t3 (js/performance.now)]
    (dotimes [_ 200] (view s2))
    (println "load ms" (- t1 t0) "first 200 steps, ms each" (/ (- t2 t1) 200) "next 1000" (/ (- t3 t2) 1000) "view" (/ (- (js/performance.now) t3) 200))
    (println (pr-str (mapv :at (take 3 (:people s2)))))
    (println (pr-str (:metrics (view s2))))))
