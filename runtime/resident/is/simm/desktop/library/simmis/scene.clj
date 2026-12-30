(ns simmis.scene
  "A convenient trial and picture. Use trial and draw separately to reuse frames."
  (:require [simmis.simulation :as simulation]
            [simmis.camera :as camera]))

(defn render
  "Each call starts a trial. Reuse :frames from simmis.simulation/trial with simmis.camera/draw. Without a model, try (simmis.camera/draw code [\"{\\\"tick\\\":0,\\\"state\\\":{}}\"] {}). Read this SCI wrapper with (simmis.library/source 'simmis.scene).
   Options are :seconds, :inputs, :assets, :from, :at, :views and :actions. After the trial, try :actions [{:click \"#go\"}] and inspect :scene for :problems, :console, :html-text and :sent. Each sent value is JSON. The camera cannot change the trial."
  [rules code options]
  (when-not (map? options)
    (throw (ex-info "Give options as a map" {})))
  (let [trial (simulation/trial rules (select-keys options [:seconds :inputs]))
        result {:rules (dissoc trial :frames)}]
    (if (or (:failure trial) (empty? (:frames trial)))
      result
      (merge result (camera/draw code (:frames trial) (dissoc options :seconds :inputs))))))
