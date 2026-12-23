(ns is.simm.desktop.sheet
  "Workbook values share immutable Rechentafel state across SCI forks."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [is.simm.desktop.office :as office]
            [rechentafel.address :as addr]
            [rechentafel.cell :as c]
            [rechentafel.eval :as e]
            [rechentafel.functions.all]
            [rechentafel.poi :as poi]
            [rechentafel.rc :as rc]
            [rechentafel.unparse :as unparse]
            [sci.fork :as fork])
  (:import [java.nio.file Files]
           [java.util.concurrent Semaphore]))

;; Keep the engine's primitive arrays private. No registry, connection or
;; filesystem authority travels with a workbook.
(deftype Workbook [model]
  Object
  (toString [_] "#simmis/workbook")
  fork/Forkable
  (fork-value [this] this))

(defonce ^:private capacity (Semaphore. 2))

(defn- calculate [f]
  (if-not (.tryAcquire capacity)
    {:error :busy}
    (try (f)
         (catch clojure.lang.ExceptionInfo e {:error (or (:reason (ex-data e)) :invalid)})
         (catch Exception _ {:error :unreadable})
         (finally (.release capacity)))))

(defn- load-model [raw]
  ;; Rechentafel 0.1.11 takes a path. Validate the exact private copy it reads.
  (when-not (and (bytes? raw) (<= (alength ^bytes raw) office/max-bytes))
    (throw (ex-info "Expected bounded XLSX bytes" {:reason :invalid})))
  (let [bytes (office/validate! "workbook.xlsx" (aclone ^bytes raw))
        file (Files/createTempFile "simmis-" ".xlsx" (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (with-open [out (io/output-stream (.toFile file))] (.write out ^bytes bytes))
      (poi/load-workbook (str file))
      (finally (Files/deleteIfExists file)))))

(defn workbook [raw]
  (calculate #(Workbook. (load-model raw))))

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

(defn- study [wb {:keys [ranges inputs]}]
  (let [names (vec (sort-by (:sheet-names wb) (keys (:sheet-names wb))))
        label #(str (names (c/sheet %)) "!" (c/->a1 %))
        edits (into {} (map (fn [[ref v]] [(address wb ref) (double v)])) inputs)
        _ (when (or (not= (count edits) (count inputs))
                    (some #(not= :num (:t (e/get-cell wb %))) (keys edits))
                    (some #(contains? (:formulas wb) %) (keys edits)))
            (throw (ex-info "Only distinct numeric inputs can be varied" {})))
        ids (distinct (concat (keys edits) (mapcat #(region wb %) ranges)))
        _ (when (> (count ids) 256) (throw (ex-info "Too many cells" {})))
        model (if (seq edits) (e/recalc (reduce-kv e/set-cell wb edits)) wb)
        reads (:reads model)
        change (fn [id] (when (not= (e/get-cell wb id) (e/get-cell model id))
                          {:ref (label id) :before (e/get-cell wb id) :after (e/get-cell model id)}))
        changes (when (seq edits) (keep change (sort (concat (keys edits) (keys (:formulas wb))))))]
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

(defn analyze [source {:keys [ranges inputs] :or {ranges [] inputs {}} :as options}]
  (let [ref? #(and (string? %) (<= 1 (count %) 128))]
    (if (and (map? options) (every? #{:ranges :inputs} (keys options))
             (vector? ranges) (<= (count ranges) 32) (every? ref? ranges)
             (map? inputs) (<= (count inputs) 64) (every? ref? (keys inputs))
             (every? #(and (number? %) (Double/isFinite (double %))) (vals inputs)))
      (calculate
       (fn []
         (let [wb (if (instance? Workbook source) (.-model ^Workbook source) (load-model source))
               result (study wb options)]
           (if (> (count (binding [*print-length* nil *print-level* nil] (pr-str result))) 65536) {:error :narrow-request} result))))
      {:error :invalid-request})))
