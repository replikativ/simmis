(ns simmis.scene
  "A convenient trial and picture. Use trial and draw separately to reuse frames."
  (:require [simmis.simulation :as simulation]
            [simmis.camera :as camera]))

(defn render
  "Each call starts a new trial. For several scenes from one trial, keep the result of simmis.simulation/trial and call simmis.camera/draw for each scene. Options are :seconds, :inputs, :assets, :from, :at and :views. Check :rules and :scene if :png is missing."
  [rules code options]
  (when-not (map? options)
    (throw (ex-info "Give options as a map" {})))
  (let [trial (simulation/trial rules (select-keys options [:seconds :inputs]))
        result {:rules (dissoc trial :frames)}]
    (if (or (:failure trial) (empty? (:frames trial)))
      result
      (merge result (camera/draw code (:frames trial) (dissoc options :seconds :inputs))))))
