(ns is.simm.desktop.sheet
  "A bounded workbook calculation. Only EDN results leave the calculation JVM."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [rechentafel.address :as addr]
            [rechentafel.cell :as c]
            [rechentafel.eval :as e]
            [rechentafel.functions.all]
            [rechentafel.poi :as poi]
            [rechentafel.rc :as rc]
            [rechentafel.unparse :as unparse]))

(defn- address [wb ref]
  (let [[sheet tail] (addr/parse-sheet-prefix ref)
        idx (if sheet (get (:sheet-names wb) sheet) 0)
        {:keys [row col]} (addr/parse-a1 tail)]
    (when-not (and idx row col (<= 0 row 1048575) (<= 0 col 16383))
      (throw (ex-info "Unknown cell" {:ref ref})))
    (c/pack idx row col)))

(defn- region [wb ref]
  (let [[a b & extra] (str/split ref #":" -1)
        start (address wb a)
        end (if b (address wb (str (subs a 0 (inc (.lastIndexOf a "!"))) b)) start)
        height (inc (- (c/row end) (c/row start)))
        width (inc (- (c/col end) (c/col start)))]
    (when-not (and (empty? extra) (pos? width) (pos? height) (<= (* height width) 256))
      (throw (ex-info "Select up to 256 cells" {})))
    (for [row (range (c/row start) (inc (c/row end)))
          col (range (c/col start) (inc (c/col end)))]
      (c/pack (c/sheet start) row col))))

(defn- contains-cell? [{:keys [sheet r0 r1 c0 c1]} id]
  (and (= sheet (c/sheet id)) (<= r0 (c/row id) r1) (<= c0 (c/col id) c1)))

(defn analyze [wb {:keys [ranges inputs]}]
  (let [names (vec (sort-by (:sheet-names wb) (keys (:sheet-names wb))))
        label #(str (names (c/sheet %)) "!" (c/->a1 %))
        edits (into {} (map (fn [[ref v]] [(address wb ref) v])) inputs)
        _ (when (or (not= (count edits) (count inputs))
                    (some #(not= :num (:t (e/get-cell wb %))) (keys edits))
                    (some #(contains? (:formulas wb) %) (keys edits)))
            (throw (ex-info "Only distinct numeric inputs can be varied" {})))
        model (if (seq edits) (e/recalc (reduce-kv e/set-cell wb edits)) wb)
        ids (distinct (concat (keys edits) (mapcat #(region wb %) ranges)))
        reads (:reads model)
        change (fn [id] (when (not= (e/get-cell wb id) (e/get-cell model id))
                          {:ref (label id) :before (e/get-cell wb id) :after (e/get-cell model id)}))
        changes (when (seq edits) (keep change (sort (concat (keys edits) (keys (:formulas wb))))))]
    (when (> (count ids) 256) (throw (ex-info "Too many cells" {})))
    {:sheets names :formula-count (count (:formulas model))
     :cells (mapv (fn [id]
                    (let [deps (get reads id)
                          dependents (sort (for [[fid rs] reads :when (some #(contains-cell? % id) rs)] (label fid)))]
                      (cond-> {:ref (label id) :value (e/get-cell model id)
                               :dependents (vec (take 32 dependents))
                               :dependent-count (count dependents)}
                        (get (:formulas model) id)
                        (assoc :formula (str "=" (unparse/unparse (rc/resolve-at (get (:formulas model) id)
                                                                                (c/row id) (c/col id))))
                               :input-count (count deps)
                               :inputs (mapv (fn [{:keys [sheet r0 r1 c0 c1]}]
                                               (str (names sheet) "!" (addr/format-a1 r0 c0)
                                                    (when-not (and (= r0 r1) (= c0 c1))
                                                      (str ":" (addr/format-a1 r1 c1)))))
                                             (take 32 (sort-by (juxt :sheet :r0 :c0) deps)))))))
                  ids)
     :changes (vec (take 100 changes)) :change-count (count changes)}))

(defn -main [path request output]
  (let [answer (try (analyze (poi/load-workbook path) (edn/read-string (slurp request)))
                    (catch clojure.lang.ExceptionInfo e {:error :invalid :message (ex-message e)})
                    (catch Exception _ {:error :unreadable}))
        result (pr-str answer)]
    (spit output (if (> (count result) 65536) "{:error :narrow-request}" result))
    (shutdown-agents)))
