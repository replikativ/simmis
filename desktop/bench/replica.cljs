(ns replica
  "Test-only snapshot reader using the cold-index fixture from Datahike #1285."
  (:require [clojure.core.async :refer [go <!]]
            [datahike.api :as d]
            [datahike.db :as db]
            [datahike.index.interface :as di]
            [datahike.test.cold-index :as cold]
            [datahike.writing :as writing]
            [konserve.indexeddb :as idb]
            [konserve.tiered :as tier]))

(defn checked [x] (if (instance? js/Error x) (throw x) x))

(defn fixture [n]
  (d/db-with (db/empty-db {:position {:db/index true}} {:keep-history? false}
                          {:datahike/branching-factor 64})
             (into [{:db/id 1 :title "Checklist" :body "Confirm callback time"}]
                   (for [i (range n)]
                     {:db/id (+ 2 i) :position i :text (str "Chat entry " i " / fictional message")}))))

(defn exercise [n]
  (go
    (let [id (random-uuid)
          origin (str "origin-" id)
          cache (str "cache-" id)
          attach #(di/add-konserve-handlers {:index :datahike.index/persistent-set
                                              :store {:id id} :store-cache-size 1} %)
          a (checked (<! (idb/connect-idb-store origin)))
          b (checked (<! (idb/connect-idb-store cache)))]
      (try
        (let [writer (attach a)
              source (fixture n)
              {:keys [basis roots]} (cold/snapshot-db! source #(cold/store-root! % (:storage writer)))
              _ (checked (<! (writing/flush-pending-nodes! writer false)))
              store (checked (<! (tier/connect-tiered-store b a :write-policy :frontend-only
                                                           :read-policy :frontend-first)))
              query '[:find ?i ?text :in $ ?start :where
                      [?m :position ?i] [(>= ?i ?start)] [?m :text ?text]]
              args [source (- n 20)]
              expected (d/q query source (- n 20))
              document (d/pull source [:title :body] 1)]
          (assert (= 20 (count expected)))
          (js/startCase n (clj->js [(sort expected) document]))
          (doseq [mode ["cold" "warm" "eager"]]
            (let [reader (attach store)
                  snapshot (db/new-snapshot
                            (reduce-kv (fn [acc k root]
                                         (assoc acc k (cold/restore-root root (:storage reader))))
                                       basis roots))
                  _ (js/startRead mode)
                  rows (<! (cold/run (d/q {:query query :args (assoc args 0 snapshot) :sync? false})))
                  doc (<! (cold/run (d/pull snapshot {:selector [:title :body] :eid 1 :sync? false})))]
              (when-not (and (= expected (:value rows)) (= document (:value doc)))
                (throw (js/Error. (str "read divergence " (pr-str [rows doc])))))
              (js/endRead mode)
              (when (= mode "warm")
                (let [done (clojure.core.async/promise-chan)]
                  (js/preload origin cache #(clojure.core.async/put! done true))
                  (<! done)))))
          true)
        (catch :default e (js/failure (str e)) false)
        (finally
          (<! (.close (:backing a))) (<! (.close (:backing b)))
          (<! (idb/delete-idb origin)) (<! (idb/delete-idb cache)))))))

(defn init []
  (go (try
        (when (and (<! (exercise 100)) (<! (exercise 10000))) (js/finish))
        (catch :default e (js/failure (str e))))))
