(ns is.simm.simulation.search-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.chat.schema :as chat]
            [dvergr.discourse :as d]
            [dvergr.resource :as resource]
            [dvergr.room.store :as store]
            [dvergr.room.store.datahike :as ds]
            [dvergr.runtime.ctx :as ctx]
            [clojure.java.io :as io]
            [is.simm.examples.review-host :as review]
            [is.simm.simulation.coupled :as coupled]
            [is.simm.simulation.coupled-test :as basin]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.search :as search]
            [kontor.governance :as governance]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.spindel.core :as sp]
            [sci.core :as sci]))

(def control-id :research)
(def run-id #uuid "14d3d55e-fa5d-4836-8926-abe825468a68")
(def scenarios [{:id :dry :weight 1 :inputs (vec (repeat 4 basin/dry))}
                {:id :wet :weight 1 :inputs (vec (repeat 4 basin/wet))}])
(defn utility [trajectory]
  ;; Reward supplied water, penalize a depleted reservoir at the end.
  (let [supply (reduce + (map #(get-in % [basin/board :quota]) (butlast trajectory)))
        empty? (some #(zero? (get-in (last trajectory) [% :level])) [basin/west basin/east])]
    (- supply (if empty? 30 0))))

(defn host [archive control base]
  {:control control :archive archive :run run-id :base base :seed 17
   :rules-revision :basin/v1 :engine-revision :coupled/v1
   :rules (zipmap (keys (:every basin/layout))
                  (repeat (assoc basin/rules :open/v1 (fn [_ _] 1))))
   :objective :supply/v1 :score utility :scenarios scenarios})

(defn- proposals [body]
  ;; A scripted SCI agent only sees the proposed declaration.
  (let [policy (first (get-in body [:members basin/board :room/schema :components]))
        open (sci/eval-string "(assoc-in policy [:dynamics :schedules 0 :rule] :open/v1)"
                              {:bindings {'policy policy}})]
    [{:actor :conservation :changes {}}
     {:actor :supply :changes {basin/board open}}]))

(defn- remaining [control] (get (resource/balance control) search/unit 0M))

(defn- first-round! [archive control]
  (basin/with-basin
   (fn [system]
     (let [snapshot (coupled/checkpoint system)
           base (history/capture! archive (get-in system [:networks basin/west :room]) {} snapshot)
           context (host archive control (:id base))
           population (proposals snapshot)
           before (assoc-in context [:scenarios 0 :inputs 0] {})]
       (is (thrown? Exception (search/generation! before 0 population)))
       (is (= 6M (remaining control)))
       (let [{:keys [trials parents receipt]} (search/generation! context 0 population)
             [winner loser] trials]
         (is (= :committed (:status receipt)))
         (is (= {search/unit 4M} (:resources receipt)))
         (is (= 2M (remaining control)))
         (is (= [(:id winner) (:id winner)] parents))
         (is (= [2 0] (mapv :offspring trials)))
         (is (= [2 4] (mapv :utility (:outcomes winner))))
         (is (= [-26 4] (mapv :utility (:outcomes loser))))
         (is (= snapshot (coupled/checkpoint system)))
         (is (every? #(empty? (d/log (:room %))) (vals (:networks system))))
         (is (thrown-with-msg? Exception #"unselected-parent"
                               (search/generation! context 1 [{:parent (:id loser) :actor :agent :changes {}}])))
         (is (= 2M (remaining control)))
         (is (= :open/v1 (get-in (history/read-cut archive (:id loser))
                                  [:design :members basin/board :room/schema :components 0
                                   :dynamics :schedules 0 :rule]))))))))

(defn- second-round! [archive control]
  (let [{:keys [nodes events]} (history/graph archive)
        base (:id (first nodes))
        snapshot (history/read-cut archive base)
        context (host archive control base)
        retry (assoc context :score (fn [_] (throw (ex-info "Unexpected evaluation" {}))))
        {:keys [parents receipt trials]} (search/generation! retry 0 (proposals snapshot))
        winner (first parents)
        policy (first (get-in snapshot [:members basin/board :room/schema :components]))
        revision (-> policy
                     (assoc-in [:dynamics :schedules 0 :every] 2)
                     (update :speakers conj {:address :auditor :reads [:quota]
                                             :subscriptions [:agent/reply] :rule :read/v1}))
        children (mapv (fn [p a] {:parent p :actor a :changes {basin/board revision}})
                       parents [:editor :reviewer])]
    (is (= 3 (count nodes)))
    (is (= [(:id (second trials))] (mapv :cut events)))
    (is (= :duplicate (:status receipt)))
    (is (= 2M (remaining control)))
    (let [results (mapv deref (vec (repeatedly 2 #(future (search/generation! context 1 children)))))
          first-child (-> results first :trials first :id)
          graph (history/graph archive)]
      (is (= #{:committed :duplicate} (set (map #(get-in % [:receipt :status]) results))))
      (is (apply = (map :trials results)))
      (is (= 2M (get-in (first results) [:receipt :resources search/unit])))
      (is (zero? (remaining control)))
      (is (= 100M (get (resource/balance control) resource/microdollars)))
      (is (= 5 (count (:nodes graph))))
      (is (= [:reject] (mapv :op (:events graph))))
      (is (= #{base winner first-child}
             (set (map :id (:nodes (history/ancestry graph first-child))))))
      (is (= [:clerk :auditor]
             (mapv :address (get-in (history/read-cut archive first-child)
                                    [:design :members basin/board :room/schema :components 0 :speakers]))))
      (is (= :duplicate (:status (:receipt (search/generation! retry 1 children)))))
      (let [called (atom false)]
        (is (thrown? Exception (search/generation! (assoc context :score #(do (reset! called true) (utility %)))
                                                   2 [{:actor :agent :parent first-child :changes {}}])))
        (is (false? @called)))
      (is (= graph (history/graph archive)))
      (is (zero? (remaining control))))))

(defn- forecast-round! [archive control]
  (basin/with-basin
   (fn [system]
     (let [w (sp/world)
           base (coupled/checkpoint system)
           cut (history/capture! archive (get-in system [:networks basin/west :room]) {} base)
           rain (fn [climate tick view]
                  (if (= 1 tick) (basin/rainfall climate tick view)
                      (dist/categorical [[0 1.0]])))
           model (coupled/forecast system 2 basin/climate
                                   (update-vals basin/local-weather (constantly rain))
                                   (fn [_ _ _] 0.0))
           panel (try
                   (sp/with-world w
                     (search/scenarios (coupled/simulation base (:rules (host archive control (:id cut))))
                                       2 @(f/infer model {:method :smc :seed 17 :particles 128})))
                   (finally (sp/release-world! w)))
           context (assoc (host archive control (:id cut)) :scenarios panel
                          :objective :quota/v1 :score #(get-in (peek %) [basin/board :quota]))
           proposed [{:actor :control :changes {}}
                     {:actor :routing :changes {}
                      :routes {[basin/board :east] [basin/west :level]}}]
           {:keys [trials receipt]} (search/generation! context 0 proposed)]
       (is (= 4 (count panel)))
       (is (< (abs (- 1.0 (reduce + (map :weight panel)))) 1e-9))
       (is (= {search/unit 8M} (:resources receipt)))
       (is (apply = (map #(mapv :id (:outcomes %)) trials)))
       (is (< (:utility (first trials)) (:utility (second trials))))
       (is (= base (coupled/checkpoint system)))))))

(defn review-input [archive control base]
  (let [body (history/read-cut archive base)
        inflated (assoc-in (first (get-in body [:members basin/west :room/schema :components]))
                           [:dynamics :derived 0 :rule] :inflate/v1)
        context (assoc (assoc-in (host archive control base)
                                 [:rules basin/west :inflate/v1] #(+ 2 %))
                       :rules-revision :basin-with-inflation/v1 :objective :wet-quota/v1 :score #(get-in (peek %) [basin/board :quota])
                       :scenarios [(second scenarios)])
        ;; All designs look equally good under abundant rain.
        candidates (conj (proposals body)
                         {:actor :echo :changes {}
                           :routes {[basin/board :east] [basin/west :level]}}
                         {:actor :divert :changes {}
                           :routes {[basin/east :draw] [basin/west :level]}}
                         {:actor :inflate :changes {basin/west inflated}})]
    {:context context :candidates candidates
     :program (sci/eval-string (slurp (io/resource "is/simm/examples/basin_review.clj")))
     :panel [(first scenarios)]}))

(defn review-case [archive control base]
  (let [{:keys [context candidates] :as input} (review-input archive control base)]
    (assoc (dissoc input :candidates) :population (search/generation! context 0 candidates))))

(defn- review-round! [archive control]
  (basin/with-basin
   (fn [system]
     (let [body (coupled/checkpoint system)
           cut (history/capture! archive (get-in system [:networks basin/west :room]) {} body)
           {:keys [context population program panel]} (review-case archive control (:id cut))
           ids (:evaluate ((:next program) (select-keys population [:trials])))
           run #(review/review! context population %1 %2 ids)]
       (is (= 5 (count ids)))
       (is (= #{1} (set (map :utility (:trials population)))))
       (is (thrown? Exception (run [(assoc (second scenarios) :id :renamed)] program)))
       (is (thrown? Exception (review/review! context population panel program [(:id cut)])))
       (is (= 5M (remaining control)))
       (let [{:keys [reviews receipt] :as result} (run panel program)
             [baseline open echo divert inflate] (mapv #(history/read-cut archive (:id %)) reviews)
             graph (history/graph archive)]
         (is (= :committed (:status receipt)))
         (is (= [true false false false false] (mapv :passed? reviews)))
         (is (= {:refer [(first ids)]} ((:next program) (select-keys result [:reviews]))))
         (is (= (:expected baseline) (:reports baseline)))
         (is (not= (:expected echo) (:reports echo)))
         (is (some #(= :depleted (:reason %)) (get-in open [:outcomes 0 :violations])))
         (is (some #(= :false-report (:reason %)) (get-in inflate [:outcomes 0 :violations])))
         (is (some #(= :unbalanced (:reason %)) (get-in divert [:outcomes 0 :violations])))
         (is (= (set (rest (map :id reviews)))
                (set (map :cut (filter #(= :constraint (:kind %)) (:events graph))))))
         (is (= #{(:id cut) (first ids) (:id (first reviews))}
                (set (map :id (:nodes (history/ancestry graph (:id (first reviews))))))))
         (is (= :duplicate (get-in (run panel (assoc program :assess (fn [& _] (throw (Exception.)))))
                                   [:receipt :status])))
         (is (zero? (remaining control)))
         (is (= 100M (get (resource/balance control) resource/microdollars)))
         (is (= body (coupled/checkpoint system))))))))

(defn- run-phase [archive ledger phase run]
  (let [chat-id #uuid "62ba6ba6-3215-4820-aceb-d2675416940d"]
    (history/install! archive)
    (chat/ensure-full-schema! ledger)
    (when-not (#{:reopen :restore} phase)
      (dh/transact ledger [(merge (chat/create-chat-entity {:id chat-id :title "Search"})
                                  {:room/slug (store/room-id->slug control-id) :room/type :internal})]))
    (resource/install-connection! ledger control-id chat-id)
    (let [control (d/make-room {:id control-id :ctx (ctx/world) :store (ds/make ledger)})]
      (try
        (case phase
          :seed (do (resource/install-unit! control {:symbol search/unit :precision 0})
                    (resource/mint! control {:id (random-uuid)
                                             :resources {search/unit 6M resource/microdollars 100M}})
                    (first-round! archive control))
          :review (do (resource/install-unit! control {:symbol search/unit :precision 0})
                      (resource/mint! control {:id (random-uuid)
                                               :resources {search/unit 10M resource/microdollars 100M}})
                      (review-round! archive control))
          :forecast (do (resource/install-unit! control {:symbol search/unit :precision 0})
                        (resource/mint! control {:id (random-uuid) :resources {search/unit 8M}})
                        (forecast-round! archive control))
          :reopen (second-round! archive control)
          (run archive control chat-id))
        (finally (d/close-room! control) (governance/ungovern! ledger))))))

(defn with-stores [path phase run]
  (let [config (fn [k] {:schema-flexibility :write :keep-history? true
                        :store (if path
                                 {:backend :file :path (str path "/" k)
                                  :id (java.util.UUID/nameUUIDFromBytes (.getBytes (str path k) "UTF-8"))}
                                 {:backend :memory :id (random-uuid)})})
        configs (mapv config ["archive" "control"])]
    (when-not (#{:reopen :restore} phase) (doseq [cfg configs] (dh/create-database cfg)))
    (let [[archive ledger] (mapv dh/connect configs)]
      (try
        (run-phase archive ledger phase run)
        (when (and (nil? path) (= phase :seed)) (run-phase archive ledger :reopen nil))
        (finally (dh/release ledger) (dh/release archive))))))

(defn- exercise [path phase] (with-stores path phase nil))

(deftest governed-evolution (exercise nil :seed))

(deftest independent-review (exercise nil :review))

(deftest common-forecast-panel (exercise nil :forecast))

(defn -main [phase path]
  (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
    (exercise path (keyword phase))
    (println phase @clojure.test/*report-counters*)
    (System/exit (if (clojure.test/successful? @clojure.test/*report-counters*) 0 1))))
