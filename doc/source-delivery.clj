(ns source-delivery
  "Offline exercise for the source integration draft. Run from runtime with
   clojure -M ../doc/source-delivery.clj. No mail, provider or credentials."
  (:require [clojure.test :refer [deftest is run-tests]]
            [datahike.api :as d]
            [dvergr.room.effect :as effect]
            [dvergr.room.resident :as resident]))

(def program
  "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
   (sp/task
     (loop [xs inbox state initial]
       (when-let [[event tail] (sp/await xs)]
         (let [revision (:revision event)
               matches (room/perform :source/count revision)
               result {:revision revision :suggest-review? (pos? matches)}
               next-state {:revision revision :processed (inc (:processed state))}]
           (room/commit (:id event) next-state result)
           (recur tail next-state)))))")

(defn grant [calls counts]
  {:room :intake :actor :reader
   :operations
   {:source/count
    {:invoke (fn [revision]
               (effect/check!)
               (when-not (and (= revision (:revision (effect/current-input)))
                              (contains? counts revision))
                 (throw (ex-info "Unavailable revision" {})))
               (swap! calls conj revision)
               (get counts revision))}}})

(deftest one-input-one-observation
  (let [config {:store {:backend :memory :id (random-uuid)}
                :value-caps :default :keep-history? false :schema-flexibility :write}
        _ (d/create-database config)
        conn (d/connect config)
        calls (atom [])
        trial-calls (atom [])
        access (atom 1)
        event {:id (random-uuid) :revision 7}
        result {:revision 7 :suggest-review? true}
        options {:source program :revision :v1 :initial {:processed 0}
                 :preference nil :timeout-ms 20000
                 :storage {:conn conn :workflow (random-uuid)}
                 :grant (grant calls {7 2, 8 3})}
        ;; Even duplicate results need an outer authorization check. This
        ;; single-threaded fixture stands in for the host's admission fence.
        read! (fn [worker input]
                (if (= 1 @access)
                  (resident/step! worker input)
                  :denied))]
    (try
      (let [parent (resident/open! options)]
        (try
          (is (= result (read! parent event)))
          (is (= result (read! parent event)))
          (is (= [7] @calls))
          (let [trial (resident/fork! parent {:workflow (random-uuid)
                                              :grant (grant trial-calls {8 0})})]
            (try
              (is (= {:revision 8 :suggest-review? false}
                     (read! trial {:id (random-uuid) :revision 8})))
              (is (= [8] @trial-calls))
              (is (= {:revision 7 :processed 1} (:state (resident/observe parent))))
              (finally (resident/close! trial))))
          (finally (resident/close! parent))))
      (let [reopened (resident/open! options)]
        (try
          (is (= result (read! reopened event)))
          (is (= [7] @calls))
          (is (thrown? Exception (read! reopened (assoc event :revision 8))))
          (reset! access 2)
          (is (= :denied (read! reopened event)))
          (is (= [7] @calls))
          (finally (resident/close! reopened))))
      (finally (d/release conn) (d/delete-database config)))))

(run-tests 'source-delivery)
