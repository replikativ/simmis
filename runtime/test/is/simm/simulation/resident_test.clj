(ns is.simm.simulation.resident-test
  "Run seed, replace and verify in separate JVMs against disposable stores."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :as t :refer [is]]
            [datahike.api :as dh]
            [dvergr.participant :as p]
            [dvergr.participant.datahike :as pd]
            [dvergr.participant.journal :as journal]
            [dvergr.participant.workspace :as ws]
            [dvergr.resource :as resource]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.examples.review-host :as review]
            [is.simm.simulation.coupled :as coupled]
            [is.simm.simulation.coupled-test :as basin]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.search :as search]
            [is.simm.simulation.search-test :as fixture]
            [yggdrasil.adapters.geschichte :as gy]))

(def address [fixture/control-id :reviewer])
(def repository "review-programs")
(def path "agents/reviewer.clj")

(defn commit! [control conn role]
  (let [source (slurp (io/resource (str "is/simm/examples/" role ".clj")))]
    (repo/write! conn path (.getBytes ^String source "UTF-8"))
    (repo/stage-all! conn)
    (repo/commit! conn {:message role})
    (let [commit (:geschichte.commit/id (repo/head-commit conn))
          reviewed (ws/describe control repository commit path)]
      (when-not (= source (:source reviewed)) (throw (ex-info "Wrong source" {})))
      (:program reviewed))))

(defn seed! [archive control]
  (resource/install-unit! control {:symbol search/unit :precision 0})
  (resource/mint! control {:id (random-uuid)
                           :resources {search/unit 10M resource/microdollars 100M}})
  (basin/with-basin
   (fn [system]
     (:id (history/capture! archive (get-in system [:networks basin/west :room])
                            {} (coupled/checkpoint system))))))

(defn- exercise! [root phase conn archive control scope]
  (let [seed? (= phase :seed)
        verify? (= phase :verify)
        manifest (io/file root "host.edn")
        {:keys [base approved evidence]}
        (if seed?
          {:base (seed! archive control) :approved [(commit! control conn "reviewer")]}
          (edn/read-string (slurp manifest)))
        grants (atom approved)
        store (pd/journal control scope (fn [a ref] (and (= address a) (some #{ref} @grants))))
        c (p/controller {:rooms {(:id control) control} :addresses #{address}
                         :journals {address store} :speaker :host})
        snapshot #(journal/snapshot store control address)
        ask #(p/ask! c address %)
        tell #(p/tell! c address (:id %) %)]
    (try
      (let [before (snapshot)
            ticket (if seed? (p/install! c address {:program (first approved)})
                       (p/restore! c address))
            {:keys [population context panel program]} (fixture/review-case archive control base)
            selected (mapv (fn [id] {:kind :trial :id id}) (distinct (:parents population)))]
        (is (= (last approved) (:program ticket)))
        (is (not= (:generation before) (:generation ticket)))
        (is (= (if seed? :committed :duplicate) (get-in population [:receipt :status])))
        (doseq [v selected] (is (= (if seed? :accepted :duplicate) (tell v))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"conflict"
                              (tell (assoc (first selected) :kind :report))))
        (is (= (mapv :id selected) (ask :evaluate)))
        (let [policy (if seed? program
                         (assoc program :assess (fn [& _] (throw (ex-info "Repeated scoring" {})))))
              result (review/review! context population panel policy (ask :evaluate))
              reports (mapv #(assoc % :kind :report) (:reviews result))
              failures (mapv :id (remove :passed? reports))
              graph (history/graph archive)]
          (is (= (if seed? :committed :duplicate) (get-in result [:receipt :status])))
          (is (= [true false false false false] (mapv :passed? reports)))
          (is (= 11 (count (:nodes graph))))
          (is (= 4 (count (:events graph))))
          (is (zero? (get (resource/balance control) search/unit 0M)))
          (is (= 100M (get (resource/balance control) resource/microdollars)))
          (if seed?
            ;; Stop after the paid review commits, before any result reaches the resident.
            (do (is (= 5 (:position (snapshot))))
                (is (= [] (ask :refer)))
                (spit manifest (pr-str {:base base :approved approved :evidence reports})))
            (do
              (is (= evidence reports))
              (is (= (if verify? 10 5) (:position before)))
              (doseq [v reports] (is (= (if verify? :duplicate :accepted) (tell v))))
              (is (= [(:id (first selected))] (ask :refer)))
              (when-not verify?
                (let [new-ref (commit! control conn "auditor")]
                  (is (nil? (ask :investigate)))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unapproved"
                                        (p/replace! c ticket {:program new-ref})))
                  (swap! grants conj new-ref)
                  (spit manifest (pr-str {:base base :approved @grants :evidence reports}))
                  (p/replace! c ticket {:program new-ref})
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stale" (p/stop! c ticket)))))
              (is (= failures (ask :investigate)))
              (is (= [(:id (first selected))] (ask :refer)))
              (is (= 10 (:position (snapshot))))
              (is (= graph (history/graph archive)))))))
      (finally (p/close! c)))))

(defn run-phase! [step root run]
  (let [phase (keyword step)
        cfg (gs/repository-config (str root "/repo"))]
    (when (= phase :seed) (dh/create-database cfg))
    (binding [t/*report-counters* (ref t/*initial-report-counters*)]
      (let [conn (dh/connect cfg)]
        (try
          (when (= phase :seed) (repo/init! conn {:name repository}))
          (fixture/with-stores
           root (if (= phase :seed) :install :restore)
           (fn [archive control scope]
             (systems/register! (:ctx control) (gy/create conn {:system-name repository}) :repo)
             (run root phase conn archive control scope)))
          (finally (dh/release conn))))
      (println step @t/*report-counters*)
      (System/exit (if (t/successful? @t/*report-counters*) 0 1)))))

(defn -main [step root]
  (run-phase! step root exercise!))
