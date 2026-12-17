(ns replica
  (:require [clojure.core.async :refer [go <!]]
            [datahike.api :as d]
            [datahike.index.interface :as di]
            [geschichte.bytes :as bytes]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [is.simm.partial-cps.core-async :as bridge]
            [konserve.indexeddb :as idb]
            [konserve.tiered :as tier]
            [konserve-sync.pull :as pull]
            [konserve-sync.http :as http]))

(defn checked [x] (if (instance? js/Error x) (throw x) x))

(defn init []
  (go
    (let [[id revision commit] (map uuid js/fixture)
          cache-name (str "cache-" id "-" revision)
          cache (<! (idb/connect-idb-store cache-name))
          requests (atom [])
          fetch! (http/fetcher "/read")
          backend (pull/store (fn [op key opts]
                                (swap! requests conj [op key])
                                (fetch! op key opts)))]
      (try
        (let [store (checked (<! (tier/connect-tiered-store cache backend :write-policy :frontend-only
                                                            :binary-cache-max-bytes 1048576 :read-policy :frontend-first)))
              attach #(di/add-konserve-handlers {:index :datahike.index/persistent-set
                                                 :store {:id id} :store-cache-size 1} %)
              path "case/notes.txt"]
          (js/startCase 1 #js [path])
          (doseq [mode ["cold" "warm"]]
            (reset! requests [])
            (js/startRead mode)
            (let [db (checked (<! (d/commit-as-db (attach store) revision)))
                  conn (atom db)
                  tree (bridge/unwrap-result (<! (bridge/->chan (query/worktree db {:sync? false}))))]
              (assert (= 8 (get-in tree [path :size])))
              (assert (not-any? #(= :binary (first %)) @requests))
              (assert (= (= mode "cold") (boolean (seq @requests))))
              (js/endRead mode)
              (js/startRead (str mode "Content"))
              (assert (= "New note" (bytes/decode-utf8 (bridge/unwrap-result (<! (bridge/->chan (repo/read conn path)))))))
              (assert (= "Earlier note" (bytes/decode-utf8 (bridge/unwrap-result (<! (bridge/->chan (repo/read-at conn commit path)))))))
              (js/endRead mode)))
          (js/finish))
        (catch :default e (js/failure (str e " " (.-stack e))))
        (finally (<! (.close (:backing cache))) (<! (idb/delete-idb cache-name)))))))
