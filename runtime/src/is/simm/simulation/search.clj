(ns is.simm.simulation.search
  "Selection over immutable room declarations. Only the trusted host admits
   a generation. The proposer supplies data and never receives a wallet."
  (:require [dvergr.resource :as resource]
            [dvergr.room.store :as store]
            [hasch.core :as hasch]
            [is.simm.simulation.coupled :as coupled]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.room :as room]
            [kontor.resource :as kontor]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.foerster.random :as random]
            [org.replikativ.foerster.weights :as weights]))

(def unit "organization-evaluation")

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn- admit! [control id amount]
  (let [wallet (resource/room-wallet-id (:id control))
        ledger (resource/resource-store! control)
        command {:id id :kind :consume :source (kontor/account-ref wallet)
                 :destination kontor/sink-account :resources {unit (bigdec amount)}}]
    ;; Two retries must not both construct a new posting for the same
    ;; receipt. Use the same host lock as Dvergr's other wallet debits.
    (locking (resource/wallet-lock wallet)
      (resource/lease-command! :debit {:room control :wallet wallet} id
                               #(store/-transfer-resources! ledger command)))))

(defn- candidate [archive base original proposal generation campaign]
  (let [{:keys [actor parent changes routes] :or {routes {}}} proposal
        prior (when parent (history/read-cut archive parent))
        source (or (:design prior) original)]
    (check (and (keyword? actor) (map? changes) (map? routes)
                (every? #(contains? (get-in source [:layout :links]) %) (keys routes))
                (every? #{:actor :parent :changes :routes} (keys proposal))) ::invalid-proposal)
    (if (zero? generation)
      (check (nil? parent) ::unexpected-parent)
      (check (and prior (= campaign (:campaign prior)) (= base (:base prior))
                  (= (dec generation) (:generation prior)) (pos-int? (:offspring prior)))
             ::unselected-parent))
    (reduce-kv (fn [body path spec]
                 (check (contains? (:members body) path) ::unknown-path)
                 (update-in body [:members path] room/revise-network spec))
               (update-in source [:layout :links] merge routes) changes)))

(defn- validate-panel [scenarios]
  (check (and (vector? scenarios) (seq scenarios)
              (= (count scenarios) (count (set (map :id scenarios))))
              (every? (fn [{:keys [id weight inputs]}]
                        (and (or (keyword? id) (uuid? id)) (number? weight) (Double/isFinite (double weight))
                             (pos? weight) (vector? inputs) (seq inputs) (every? map? inputs)))
                      scenarios)
              (apply = (map #(count (:inputs %)) scenarios))) ::invalid-panel))

(defn scenarios
  "Extract a common panel from a coupled Foerster forecast. Only reuse
   inputs that are exogenous under every proposed design. Combine equal
   trajectories before allocating evaluation units."
  [{:keys [plan start]} horizon posterior]
  (check (pos-int? horizon) ::invalid-horizon)
  (let [ticks (range (inc (:tick start)) (+ (:tick start) horizon 1))
        trajectory (fn [particle]
                     (let [trace (measure/get-trace particle)]
                       (mapv (fn [t]
                               (into {} (for [[path k :as port] (coupled/required-inputs plan t)
                                              :let [site (get trace [:input path t k])]]
                                          (do (check (contains? site :value) ::missing-draw)
                                              [port (:value site)]))))
                             ticks)))
        ws (weights/normalize (measure/get-log-weights posterior))
        mass (reduce (fn [m [p w]]
                       (if (pos? w) (update m (trajectory p) (fnil + 0.0) w) m))
                     {} (map vector (measure/get-contexts posterior) ws))]
    (->> mass
         (map (fn [[inputs weight]]
                {:id (hasch/uuid inputs) :inputs inputs :weight weight}))
         (sort-by :id) vec)))

(defn- evaluate-batch!
  [{:keys [archive control base rules scenarios batch! execution]} admission designs assess summarize]
  (validate-panel scenarios)
  (check (and (uuid? admission) (uuid? base) (vector? designs) (seq designs)
              (fn? assess) (fn? summarize) (history/read-cut archive base)) ::invalid-batch)
  (let [prepared (into {} (map (fn [design] [design (coupled/simulation design rules)]))
                       (distinct designs))
        amount (* (count prepared) (count scenarios))
        _ (doseq [{:keys [plan start]} (vals prepared)
                  scenario scenarios
                  [i inputs] (map-indexed vector (:inputs scenario))]
            (coupled/check-inputs! plan (+ (:tick start) i 1) inputs))
        metadata (cond-> {:base base :scenarios scenarios :admission admission :units amount}
                   execution (assoc :execution execution))
        run (fn [{:keys [plan start]}]
              (mapv (fn [{:keys [inputs] :as scenario}]
                      (let [states (reductions #(coupled/step plan %1 %2) start inputs)]
                        (assess scenario (mapv #(coupled/views plan %) states))))
                    scenarios))
        evaluate (fn []
                   (let [results (update-vals prepared run)
                         summaries (summarize (mapv results designs))]
                     (check (= (count designs) (count summaries)) ::wrong-count)
                     (mapv #(update %1 :result merge metadata {:design %2}) summaries designs)))
        retained #(history/retained-trials archive admission (count designs))]
    (if execution
      (do
        (check (fn? batch!) ::missing-admission)
        (batch! admission amount retained evaluate))
      ;; The standalone deterministic simulator predates managed Runs.
      (let [receipt (admit! control admission amount)]
        {:receipt receipt
         :rows (or (retained)
                   (let [trials (evaluate)
                         ids (history/retain-trials! archive base admission trials)]
                     (mapv #(assoc (:result %1) :id %2) trials ids)))}))))

(defn- identity-for [host coordinates]
  (if-let [execution (:execution host)]
    (hasch/uuid [::managed execution coordinates])
    (do (check (not-any? #(contains? host %) [:batch! :payer :ticket]) ::missing-execution)
        (hasch/uuid coordinates))))

(defn evaluate!
  "Trusted host adapter. The request identifies the program revision and
   parameters. assess receives a scenario and views including the initial
   view. summarize receives one vector of assessments per design and emits
   a history row per position. Both functions must be pure."
  [{:keys [control base scenarios] :as host} request designs assess summarize]
  (check (keyword? (:revision request)) ::missing-revision)
  (let [id (identity-for host [::evaluation (:id control) base scenarios request designs])]
    (evaluate-batch! host id designs assess summarize)))

(defn- weighted-result [results]
  (let [total (reduce + (map :weight results))
        mean (/ (reduce + (map #(* (:weight %) (:utility %)) results)) total)]
    (check (Double/isFinite (double mean)) ::invalid-score)
    {:outcomes results :utility mean}))

(defn- select-trials [assessments proposals seed generation metadata]
  (let [results (mapv weighted-result assessments)
        ws (weights/normalize (mapv #(double (:utility %)) results))
        draws (random/with-stream* seed [::select generation]
                                  #(weights/systematic-resample ws (count proposals)))
        counts (frequencies draws)]
    (mapv (fn [i proposal evaluation weight]
            (let [n (counts i 0)
                  result (merge evaluation metadata
                                {:index i :proposal proposal
                                 :weight weight :offspring n})]
              (cond-> {:result result :parent (:parent proposal)}
                (zero? n) (assoc :rejection {:actor ::selection :reason "No offspring"
                                             :run (:run metadata) :round generation
                                             :particle i :weight weight}))))
          (range) proposals results ws)))

(defn generation!
  "Evaluate a vector of proposals against one scenario panel. Return the
   retained trials and resampled parent IDs in draw order. Utility is a log
   potential. One admission unit covers one distinct design on one scenario.
   Use a stable run UUID, versioned objective and deterministic host rules."
  [{:keys [control archive base run seed scenarios objective score] :as host} generation proposals]
  (check (and (uuid? run) (uuid? base) (integer? seed) (nat-int? generation)
              (keyword? objective) (fn? score) (vector? proposals) (seq proposals))
         ::invalid-generation)
  (validate-panel scenarios)
  (let [original (history/read-cut archive base)
        _ (check (and (:members original) (:layout original)) ::missing-base)
        campaign (identity-for host [::campaign (:id control) run base seed scenarios objective])
        designs (mapv #(candidate archive base original % generation campaign) proposals)
        admission (hasch/uuid [::admit campaign generation proposals])
        metadata {:campaign campaign :run run :generation generation
                  :objective objective :seed seed}
        assess (fn [{:keys [id weight]} trajectory]
                 (let [utility (score trajectory)]
                   (check (and (number? utility) (Double/isFinite (double utility))) ::invalid-score)
                   {:id id :weight weight :utility utility :final (peek trajectory)}))
        {:keys [receipt rows]} (evaluate-batch! host admission designs assess
                                               #(select-trials % proposals seed generation metadata))]
    {:receipt receipt
     :parents (vec (mapcat #(repeat (:offspring %) (:id %)) rows))
     :trials (mapv #(select-keys % [:id :proposal :weight :utility :offspring :outcomes]) rows)}))
