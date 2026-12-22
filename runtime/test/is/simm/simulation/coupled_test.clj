(ns is.simm.simulation.coupled-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.simulation.coupled :as coupled]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.network :as net]
            [is.simm.simulation.room :as room]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.foerster.weights :as weights]
            [org.replikativ.spindel.core :as sp]))

(def west [:basin])
(def east [:basin :east])
(def board [:basin :council])
(def office [:basin :council :office])

(def layout
  {:every {west 1 east 1 board 2 office 2}
   :links {[west :draw] [board :quota]
           [east :draw] [board :quota]
           [board :west] [west :level]
           [board :east] [east :level]
           [office :decision] [board :quota]}})

(def reservoir
  {:initial {:water 3} :inputs [:rain :draw]
   :derived [{:id :level :rule :read/v1 :reads [:water]}]
   :schedules [{:every 1 :write :water :rule :balance/v1 :reads [:water :rain :draw]}]})

(def council
  {:initial {:quota 1} :inputs [:west :east] :derived []
   :schedules [{:every 1 :write :quota :rule :policy/v1 :reads [:west :east]}]})

(def bulletin
  {:initial {:published nil} :inputs [:decision] :derived []
   :schedules [{:every 1 :write :published :rule :read/v1 :reads [:decision]}]})

(def rules {:read/v1 identity
            :balance/v1 (fn [water rain draw] (max 0 (- (+ water rain) draw)))
            :policy/v1 (fn [a b] (if (<= (+ a b) 5) 0 1))})

(defn- schema [path]
  {:version 1
   :components [{:id :system :kind :network
                 :dynamics (get {board council office bulletin} path reservoir)
                 :speakers (if (= path board)
                             [{:address :clerk :subscriptions [] :rule :read/v1 :reads [:quota]}]
                             [])}]})

(defn- with-tree [start? run]
  (let [opened (atom [])]
    (try
      (let [bindings
            (reduce (fn [nets path]
                      (let [parent (get-in nets [(pop path) :room :id])
                            r (d/make-room {:id (peek path)
                                            :ctx (ctx/world) :parent-id parent})
                            _ (swap! opened conj r)
                            binding (room/bind! r (schema path) {:rules rules :permit? (constantly true)})]
                        (when start? (room/start! binding))
                        (assoc nets path binding)))
                    {} [west east board office])]
        (run (coupled/compose layout bindings)))
      (finally (doseq [r (reverse @opened)] (d/close-room! r))))))

(defn with-basin [run] (with-tree true run))

(def dry {[west :rain] 0 [east :rain] 0})
(def wet {[west :rain] 2 [east :rain] 2})

(deftest simultaneous-feedback
  (with-basin
    (fn [{:keys [networks plan] :as system}]
      (let [clerk (networks board)
            q (net/ask! clerk :farmer :clerk "Allowed draw?" 1)
            start (coupled/snapshot system)
            a (coupled/tick! system 1 dry)]
        (is (= a (coupled/step plan start dry)))
        (is (= 2 (:level @(:view (networks west)))))
        (is (= #{q} (net/resume! clerk)))
        (let [b (coupled/tick! system 2 dry)]
          (is (= b (coupled/step (update plan :paths reverse) a dry)))
          (is (= 1 (:level @(:view (networks east)))) "old draw applies at tick 2")
          (is (= 0 (:quota @(:view clerk))))
          (is (= ["0"] (mapv :content (filter #(= q (:in-reply-to %)) (d/messages (:room clerk))))))
          (is (thrown-with-msg? Exception #"stale-tick" (coupled/tick! system 2 dry)))
          (is (thrown-with-msg? Exception #"wrong-inputs" (coupled/tick! system 3 {})))
          (is (= b (coupled/snapshot system)))
          (let [third (coupled/tick! system 3 wet)
                fourth (coupled/tick! system 4 wet)]
            (is (= 3 (get-in third [:states west :cells :water])))
            (is (nil? (get-in third [:states office :cells :published])))
            (is (= 0 (:published @(:view (networks office)))))
            (is (= 1 (:quota @(:view clerk))))
            (is (= {west 4 east 4 board 2 office 1} (update-vals (:states fourth) :tick)))
            (is (= fourth (->> [wet wet] (reduce #(coupled/step plan %1 %2) b))))))))))

(deftest invalid-tree-and-clock-drift
  (with-basin
    (fn [{:keys [networks bindings] :as system}]
      (doseq [bad [(assoc-in layout [:every board] 0)
                   (update layout :every dissoc board)
                   (assoc-in layout [:links [west :draw]] [board :missing])
                   (assoc-in layout [:links [east :missing]] [board :quota])]]
        (is (thrown? clojure.lang.ExceptionInfo (coupled/compose bad bindings))))
      (is (thrown? clojure.lang.ExceptionInfo (coupled/compose layout (assoc bindings east (bindings west)))))
      (net/tick! (networks board) {:west 0 :east 0})
      (is (thrown-with-msg? Exception #"clock-drift" (coupled/tick! system 1 dry))))))

(def climate (dist/categorical [[:wet 0.5] [:dry 0.5]]))
(defn rainfall [regime _ _]
  (let [p (if (= regime :wet) 0.8 0.2)]
    (dist/categorical [[0 (- 1.0 p)] [1 p]])))
(def local-weather {[west :rain] rainfall [east :rain] rainfall})

(defn readings [_ t views]
  ;; Two noisy high-water reports at time 1, each scored once.
  (if (= t 1)
    (reduce + (for [p [west east]]
                (Math/log (if (= 3 (:level (views p))) 0.9 0.1))))
    0.0))

(deftest shared-weather-and-local-rain
  (with-basin
    (fn [{:keys [networks] :as system}]
      (let [w (sp/world)
            forecast (coupled/forecast system 2 climate local-weather readings)
            live (coupled/tick! system 1 wet)]
        (try
          (let [post (sp/with-world w @(f/infer forecast {:method :smc :particles 512 :seed 17}))
                particles (measure/get-particles post)
                ws (weights/normalize (mapv second particles))
                samples (mapv first particles)
                p (reduce + (map #(if (= :wet (get-in %1 [:result :shared])) %2 0.0) samples ws))
                z (+ (* 0.74 0.74) (* 0.26 0.26))
                exact (/ (* 0.74 0.74) z)
                open (reduce + (map #(* %2 (get-in %1 [:result :views board :quota])) samples ws))
                exact-open (/ (* 0.9 0.9 (+ (* 0.8 0.8) (* 0.2 0.2))) z)]
            (println "Open quota, SMC and exact" open exact-open)
            (is (< (abs (- open exact-open)) 0.06))
            (println "Wet regime, SMC and exact" p exact)
            (is (< (abs (- p exact)) 0.06))
            (is (= 512 (count samples)))
            (is (every? #(= #{[:shared 0] [:input west 1 :rain] [:input east 1 :rain]
                              [:input west 2 :rain] [:input east 2 :rain]}
                            (set (keys (:trace %)))) samples))
            (is (every? #(<= (get-in % [:result :views west :level]) 3) samples))
            (is (= live (coupled/snapshot system)))
            (is (every? #(empty? (d/log (:room %))) (vals networks))))
          (finally (sp/release-world! w)))))))

(defn- seed! [archive]
  (with-basin
    (fn [system]
      (coupled/tick! system 1 dry)
      (let [body (coupled/checkpoint system)]
        (is (= 0 (get-in body [:members board :system :state :tick])))
        (is (= 1 (get-in body [:members west :system :state :tick])))
        (history/capture! archive (get-in system [:bindings west :room]) {} body)))))

(defn- reopen! [archive]
  (let [body (history/read-cut archive (:id (first (:nodes (history/graph archive)))))]
    (with-tree false
      (fn [{:keys [networks] :as system}]
        (doseq [bad [(assoc-in body [:layout :every board] 3)
                     (update body :members dissoc office)
                     (assoc-in body [:members office :system :state :tick] 1)]]
          (is (thrown? clojure.lang.ExceptionInfo (coupled/recover! system bad)))
          (is (not-any? #(deref (:active %)) (vals networks))))
        (coupled/recover! system body)
        (is (= body (coupled/checkpoint system)))
        (let [q (net/ask! (networks board) :farmer :clerk "Allowed draw?" 1)]
          (coupled/tick! system 2 dry)
          (is (= ["0"] (mapv :content (filter #(= q (:in-reply-to %))
                                               (d/messages (:room (networks board)))))))
          (coupled/tick! system 3 wet)
          (coupled/tick! system 4 wet)
          (is (= 1 (:quota @(:view (networks board)))))
          (is (= 0 (:published @(:view (networks office))))))))))

(deftest resume-between-meetings
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (try (history/install! conn) (seed! conn) (reopen! conn)
           (finally (dh/release conn))))))

(defn -main [phase path]
  (let [step (case phase "write" seed! "reopen" reopen!)
        cfg {:store {:backend :file :path path
                     :id (java.util.UUID/nameUUIDFromBytes (.getBytes ^String path "UTF-8"))}
             :schema-flexibility :write :keep-history? false}]
    (when (= phase "write") (dh/create-database cfg))
    (let [conn (dh/connect cfg)]
      (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
        (try (history/install! conn) (step conn) (finally (dh/release conn)))
        (println phase @clojure.test/*report-counters*)
        (System/exit (if (clojure.test/successful? @clojure.test/*report-counters*) 0 1))))))

(deftest external-input-only-at-the-owners-clock
  (with-basin
    (fn [{:keys [bindings]}]
      (let [system (coupled/compose (update layout :links dissoc [office :decision]) bindings)
            publication (assoc dry [office :decision] 8)]
        (is (thrown-with-msg? Exception #"wrong-inputs" (coupled/tick! system 1 publication)))
        (doseq [t [1 2 3]] (coupled/tick! system t dry))
        (is (thrown-with-msg? Exception #"wrong-inputs" (coupled/tick! system 4 dry)))
        (is (= 8 (get-in (coupled/tick! system 4 publication) [:states office :cells :published])))))))
