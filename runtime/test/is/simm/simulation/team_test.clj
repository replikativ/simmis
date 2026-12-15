(ns is.simm.simulation.team-test
  "One bounded campaign. All scheduling decisions come from the resident lead."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [is]]
            [dvergr.participant :as p]
            [dvergr.participant.datahike :as pd]
            [dvergr.participant.journal :as journal]
            [dvergr.resource :as resource]
            [is.simm.examples.team-host :as team]
            [is.simm.rooms.team-host :as program]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.resident-test :as resident]
            [is.simm.simulation.search :as search]
            [is.simm.simulation.search-test :as fixture]))

(defn address [role] [fixture/control-id role])

(defn- prepare! [control conn archive]
  (let [roles [:coordinator :reviewer :water :sources :consensus :auditor]]
    {:base (resident/seed! archive control)
     :refs (into {} (for [role roles]
                      [role (resident/commit! control conn
                                              (if (= role :reviewer) "reviewer"
                                                  (str "team/" (name role))))]))}))

(defn- campaign! [phase control archive refs tickets c snapshot workload checkpoint]
  (let [{:keys [start! observed ask step!] :as bindings}
        (team/bind-team {:controller c :address address :tickets tickets
                         :snapshot snapshot :refs refs} workload)
        before (history/graph archive)
        old @tickets]
    (is (= (if (= phase :seed) :accepted :duplicate) (start!)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unapproved"
                          (step! [:replace :water :auditor])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unapproved"
                          (p/replace! c (:water old) {:program (:auditor refs)})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown assignment"
                          (step! [:delegate :evaluator [(random-uuid)]])))
    (when (= phase :replace)
      (is (= (edn/read-string (slurp checkpoint)) ((:assignment bindings)))))
    (let [actions (program/campaign! bindings
                                     #(and (= phase :seed) (= [:replace :sources :auditor] %)))
          reports (observed :reports)
          decisions #(mapv (partial ask :lead) reports)
          graph (history/graph archive)]
      (when (= phase :seed)
        (let [[id request :as assignment] ((:assignment bindings))]
          (is (uuid? id))
          (is (= [:replace :sources :auditor] request))
          (spit checkpoint (pr-str assignment))))
      (println phase actions)
      (is (= 11 (count (:nodes graph))))
      (is (= 4 (count (:events graph))))
      (is (= 5 (count reports)))
      (is (not= (observed :water) (observed :sources)))
      (is (= :consensus/v1 (:revision (:lead @tickets))))
      (is (= :source-audit/v1 (:revision (:sources @tickets))))
      (is (= [5 5 5] (mapv #(:position (snapshot %)) [:evaluator :water :sources])))
      (case phase
        :seed (do (is (= [[:delegate :evaluator] [:consult :water] [:consult :sources]
                          [:replace :lead] [:replace :sources]] actions))
                  (is (= [:replace :sources :auditor] (ask :lead :next)))
                  (is (= [false false false false false] (decisions)))
                  (doseq [role [:lead :sources]]
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stale"
                                          (p/stop! c (old role))))))
        :replace (is (= [[:replace :sources] [:consult :sources] [:done]] actions))
        :verify (is (= [[:done]] actions)))
      (when-not (= phase :seed)
        (is (= old @tickets))
        (is (= graph before))
        (is (= [true false false false false] (decisions)))
        (is (= true (get (observed :sources) (last reports))))
        (is (= false (get (observed :audit) (last reports))))
        (is (= :duplicate (step! [:delegate :evaluator (observed :selected)])))
        (is (= :duplicate (step! [:consult :sources])))
        (is (= 6 (:position (snapshot :lead))))
        (is (= graph (history/graph archive))))
      (is (zero? (get (resource/balance control) search/unit 0M)))
      (is (= 100M (get (resource/balance control) resource/microdollars))))))

(defn- agreement! [c ref]
  ;; Isolate the control from the campaign journal. Supply two identical ballots.
  (let [a (address :control)
        ticket (p/install! c a {:program ref})
        ballot {:safe true :unsafe false}]
    (is (= [:wait] (p/ask! c a :next)))
    (doseq [[slot data] [[:selected [:trial]] [:reports [:safe :unsafe]]
                         [:water ballot] [:sources ballot]]]
      (p/tell! c a slot {:slot slot :data data}))
    (is (= [:done] (p/ask! c a :next)))
    (is (= true (p/ask! c a :safe)))
    (is (= false (p/ask! c a :unsafe)))
    (p/stop! c ticket)))

(defn- exercise! [root phase conn archive control scope]
  (let [seed? (= phase :seed)
        manifest (io/file root "team.edn")
        {:keys [base refs]} (if seed?
                              (let [m (prepare! control conn archive)] (spit manifest (pr-str m)) m)
                              (edn/read-string (slurp manifest)))
        {:keys [context candidates] :as workload} (fixture/review-input archive control base)
        roles (keys team/initial)
        grants (into {(address :control) #{(:coordinator refs)}}
                     (for [role roles]
                          [(address role) (set (keep refs [(team/initial role) (team/upgrades role)]))]))
        store (pd/journal control scope #(contains? (grants %1) %2))
        snapshot #(journal/snapshot store control (address %))
        c (p/controller {:rooms {(:id control) control} :addresses (set (keys grants))
                         :journals (zipmap (keys grants) (repeat store)) :speaker :host})]
    (try
      (let [tickets (atom (into {} (for [r roles]
                                    [r (if seed?
                                         (p/install! c (address r) {:program (refs (team/initial r))})
                                         (p/restore! c (address r)))])))]
        (when seed? (agreement! c (:coordinator refs)))
        (team/with-workload! context candidates (if seed? {search/unit 10M} :replay)
          (fn [managed population]
            (is (= (if seed? :committed :duplicate) (get-in population [:receipt :status])))
            (is (uuid? (get-in population [:receipt :payer])))
            (campaign! phase control archive refs tickets c snapshot
                       (assoc workload :context managed :population population)
                       (io/file root "assignment.edn")))))
      (finally (p/close! c)))))

(defn -main [step root] (resident/run-phase! step root exercise!))
