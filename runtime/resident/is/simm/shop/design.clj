(ns is.simm.shop.design
  "Commission and independently evaluate an agent's forecast and operating policy."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.shop.policy :as policy]
            [is.simm.desktop.files :as files]
            [is.simm.shop.benchmark :as benchmark]
            [is.simm.shop.company :as company]
            [is.simm.shop.forecast :as fc]))

(defn commission! [room db author]
  (let [snapshot (atom db)
        basis (files/head snapshot)
        read! #(files/source snapshot % basis)
        {:keys [columns rows]} (edn/read-string (read! company/orders-path))
        evidence {:brief (read! company/brief-path) :columns columns :training (subvec rows 0 5)
                  :planning (dissoc (:planning (benchmark/inputs)) :waiting)}]
    (company/analyst! room basis author (fc/source "designer") 'shop.designer/main (pr-str evidence))))

(def probes [[0 0 0] [100 0 1] [400 200 0] [0 500 2] [700 35 2] [1000 800 2]])

(defn verify! [planning demands {:keys [checks paths] results :probes}]
  (when-not (and (seq demands) (= (count demands) (count paths))
                 (every? #(= 4 (count %)) paths)
                 (every? #(and (vector? %) (= 5 (count %)) (every? nat-int? %)) (mapcat identity paths))
                 (= demands (mapv #(mapv first %) paths))
                 (map? checks) (seq checks) (every? keyword? (keys checks)) (every? true? (vals checks))
                 (= (count probes) (count results)))
    (throw (ex-info "Incomplete or failing policy replay" {:checks checks})))
  (doseq [[[w a s] row] (map vector probes results)]
    (let [sent (min (+ w a) (+ (:slots planning) (* s (:per-shift planning))))]
      (when-not (= row [sent (- (+ w a) sent) (* s (:shift-cost planning))])
        (throw (ex-info "Dispatch probe failed" {:input [w a s] :row row})))))
  (reduce (fn [seen [prefix s]]
            (when-not (= s (get seen prefix s))
              (throw (ex-info "Staffing depends on unseen arrivals" {:prefix prefix})))
            (assoc seen prefix s))
          {} (for [rows paths i (range 4)] [(mapv first (take i rows)) (second (nth rows i))]))
  (assoc (policy/assess planning paths nil) :shifts :candidate))

(defn replay! [room code {:keys [planning orders]} paths]
  (let [demands (mapv #(mapv first %) paths)
        result (fc/execute! room code {:planning planning :orders orders :paths demands :probes probes})]
    {:run (:run result) :checks (:checks result)
     :policies (conj (mapv #(policy/assess planning paths %) [0 1 2 nil])
                     (verify! planning demands result))}))

(defn replay-code [text]
  (str (fc/source "forecast") "\n" text "\n" (fc/source "replay")))

(defn- evaluate! [room candidate demand]
  (let [{:keys [orders planning] :as data} (benchmark/inputs)
        code (replay-code candidate)]
    (mapv (fn [seed]
            (let [fit (fc/validate! (fc/predict! room demand orders seed 256))
                  paths (policy/simulate planning fit (+ 100 seed) 128)]
              {:forecast (fc/summarize fit nil)
               :staffing (assoc (replay! room code data paths)
                                :planning planning :seed (+ 100 seed) :trials (count paths))}))
          [17 97])))

(defn study! [room {:keys [text] :as candidate}]
  (let [{:keys [orders] :as data} (benchmark/inputs)
        fit (fc/predict! room text (subvec orders 0 5) 17 256)]
    {:author (dissoc candidate :text) :inputs (hasch/uuid data)
     :source text :holdout (fc/summarize fit (subvec orders 5))
     :replicates (evaluate! room text text)
     :stress (evaluate! room text (fc/source "demand"))}))

(defn apply-edit [candidate trial edit]
  (let [[old new :as patch] (edn/read-string (:text edit))
        text (:text candidate)]
    (when-not (and (vector? patch) (= 2 (count patch)) (every? string? patch)
                   (not (str/blank? old)) (str/includes? text old)
                   (= (str/index-of text old) (str/last-index-of text old)))
      (throw (ex-info "Ambiguous edit" {:edit edit})))
    (assoc candidate :text (str/replace-first text old new)
           :repair {:trial (:run trial) :checks (:checks trial) :edit patch :run (:run edit)})))

(defn correct! [room candidate trial author]
  (let [evidence (pr-str {:source (:text candidate) :checks (:checks trial)})
        edit (company/analyst! room (:basis candidate) author (fc/source "correct") 'shop.correct/main evidence)]
    (apply-edit candidate trial edit)))

(defn report! [room study author]
  (let [evidence (select-keys study [:source :holdout :replicates :stress])
        report (company/analyst! room (get-in study [:author :basis]) author
                                 (fc/source "decision") 'shop.decision/main (pr-str evidence))]
    (assoc study :report report)))

(defn changes [{:keys [source author holdout replicates stress inputs report]}]
  (let [code (fc/executable source)
        memo (:text report)]
    (when-not (and (= inputs (hasch/uuid (benchmark/inputs)))
                   (= (:basis author) (:basis report))
                   (not (str/blank? memo))
                   (= 2 (count replicates) (count stress))
                   (every? #(= (hasch/uuid (fc/executable (fc/source "demand"))) (:code %))
                           (map :forecast stress))
                   (every? #(= (hasch/uuid code) (:code %)) (cons holdout (map :forecast replicates))))
      (throw (ex-info "Inconsistent design recording" {})))
    [{:path "Experiments/Shop/strategy.clj" :before nil :after code}
     {:path "Notes/Staffing-decision.md" :before nil :after memo}]))
