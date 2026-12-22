(ns is.simm.simulation.runtime-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [dvergr.agent.experiment :as experiment]
            [dvergr.agent.experiment.funding :as funding]
            [dvergr.model.registry :as registry]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as discourse]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as datahike]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.simulation :as simulation]
            [org.replikativ.spindel.core :as spindel]))

(def market-files
  (let [root (io/file (io/resource "is/simm/simulation/market-discovery-eval"))]
    (into {} (for [file (file-seq root) :when (.isFile file)]
               [(str (.relativize (.toPath root) (.toPath file))) (slurp file)]))))

(def market-source
  "(ns candidate.market)
   (defn main [_]
     (let [sources (:sources (read-string (slurp \"/inputs/evidence.edn\")))
           brief (slurp \"/inputs/brief.md\")
           claims (vec (for [source sources fact (:facts source)]
                         {:kind :fact :statement fact :source-ids [(:id source)]}))]
       (spit \"/out/analysis.edn\"
             (pr-str {:claims claims :status (if (seq sources) :ready-for-review :insufficient-evidence)
                      :unknowns [\"Demand\"] :questions [\"Who pays?\"] :next-actions [\"Interview a buyer\"]}))
       (spit \"/out/brief.md\" brief)))")

(defn team [source]
  (roster/make-agent
   (roster/make-roster {:id :market/team})
   {:id :analyst :tools #{} :sandbox #{}
    :program {:kind :sci :entrypoint 'candidate.market/main :source source :args [] :timeout-ms 30000}}))

(defn score [room source files]
  (let [result (spindel/value
                (simulation/simulate room (team source)
                                     {:name "market" :files files :split "development"
                                      :candidates [:analyst]}))]
    (is (= 2 (count (:attempts result))))
    (:scorecard result)))

(deftest generated-work-cannot-choose-its-own-funding
  (registry/ensure-models-loaded!)
  (let [agents (roster/make-agent
                (roster/make-roster)
                {:id :analyst :tools #{} :sandbox #{}
                 :model-policy {:provider :anthropic :model "claude-haiku-4-5"}
                 :program {:kind :llm :max-model-steps 2 :budget-dollars 0.25}})
        generated {:name "market" :files market-files :split "development"
                   :candidates [:analyst] :repetitions 2
                   :source :development :amount-dollars 999 :judge {:dollars-per-cell 42}}
        plan (simulation/prepare agents generated nil)
        budget {:source :development :amount-dollars 1.20M
                :judge {:dollars-per-cell 0.05M} :max-total-dollars 1.20M}
        refusal (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
    (is (empty? (select-keys plan [:funding :source :amount-dollars :judge]))
        "only the host can supply the money options")
    (is (= ::funding/no-source
           (refusal #(funding/require-source! (:funding (simulation/funded-plan plan {}))))))
    (let [approved (:funding (simulation/funded-plan plan budget))]
      (is (= 4 (:cell-count approved)))
      (is (= {:grants 1000000M :judge 200000M} (:lines approved)))
      (is (= 1200000M (:amount approved))))
    (is (= ::funding/over-total
           (refusal #(simulation/funded-plan plan (assoc budget :max-total-dollars 1.19M)))))))

(deftest revise-market-agent-in-running-room
  (let [room (discourse/make-room {:id :market :ctx (ctx/world) :store (memory/make)})]
    (try
      (spindel/with-world (:ctx room)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"subset"
                              (simulation/simulate room (team market-source)
                                                   {:name "market" :files market-files
                                                    :split "development" :cases ["holdout-automation"]
                                                    :candidates [:analyst]})))
        (let [first-card (score room "(ns candidate.market)(defn main [_] nil)" market-files)
              next-card (score room market-source market-files)]
          (is (= [0.0 1.0] (mapv #(get-in % [:scorecard/summary 0 :reward-mean]) [first-card next-card])))
          (is (= first-card (experiment/scorecard room (:scorecard/content-id first-card))))
          (is (= [:discarded :discarded :discarded :discarded]
                 (mapv :run/settlement-status (run/runs room {:limit 10}))))))
      (finally (discourse/close-room! room)))))

(defn with-stored-room [cfg f]
  (let [conn (db/connect cfg)]
    (try
      (let [room (discourse/make-room {:id :market :ctx (ctx/world) :store (datahike/make conn)})]
        (try (spindel/with-world (:ctx room) (f room))
             (finally (discourse/close-room! room))))
      (finally (db/release conn)))))

(deftest tailored-briefs-survive-discard-and-store-gc
  (let [path (java.nio.file.Files/createTempDirectory
              "simmis-market-" (make-array java.nio.file.attribute.FileAttribute 0))
        cfg {:store {:backend :file :id (random-uuid) :path (str (.resolve path "store"))}
             :keep-history? false :schema-flexibility :write :value-caps :default}
        briefs ["Company A" "Company B"]]
    (db/create-database cfg)
    (try
      (let [cards (with-stored-room
                    cfg (fn [room]
                          (mapv #(score room market-source (assoc market-files "fixtures/inputs/brief.md" %))
                                briefs)))]
        (is (= 2 (count (distinct (map :scorecard/content-id cards)))))
        (let [conn (db/connect cfg)]
          (try @(db/gc-storage conn (java.util.Date.) {:min-age-ms 0})
               (finally (db/release conn))))
        (with-stored-room
          cfg (fn [room]
                (doseq [[brief card] (map vector briefs cards)]
                  (is (= 1.0 (get-in card [:scorecard/summary 0 :reward-mean])))
                  (is (= card (experiment/scorecard room (:scorecard/content-id card))))
                  (doseq [entry (:scorecard/entries card)]
                    (let [attempt (store/-load-attempt (:store room) (:id room) (:attempt/id entry))]
                      (is (= brief (get-in attempt [:attempt/evidence :files "/out/brief.md"])))))))))
      (finally
        (db/delete-database cfg)
        (java.nio.file.Files/deleteIfExists path)))))
