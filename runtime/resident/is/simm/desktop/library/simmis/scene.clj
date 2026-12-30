(ns simmis.scene
  "A convenient trial and picture. Use trial and draw separately to reuse frames."
  (:require [simmis.simulation :as simulation]
            [simmis.camera :as camera]))

(defn assets
  "Build :assets for render or camera/draw. Pass scene text and a directory like \"Bus.assets\" or a function from declared relative name to bytes."
  [code source]
  (let [{:keys [names max-size max-total]} (camera/asset-plan code)
        read! (if (string? source)
                (fn [path]
                  (let [read-bytes (or (resolve 'babashka.fs/read-all-bytes)
                                       (throw (ex-info "This workspace cannot read files" {})))]
                    (read-bytes (str source "/" path))))
                source)]
    (loop [paths names left max-total result {}]
      (if-let [path (first paths)]
        (let [raw (read! path)]
          (when-not (bytes? raw)
            (throw (ex-info (str "Scene asset unavailable: " path) {})))
          (when (> (count raw) (min left max-size))
            (throw (ex-info (str "Scene asset exceeds the size limit: " path) {})))
          (recur (next paths) (- left (count raw)) (assoc result path raw)))
        result))))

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
