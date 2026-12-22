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
            [konserve-sync.kabel :as wire]
            [kabel.remote :as rpc] [kabel.peer :as peer]
            [kabel.middleware.fressian :refer [fressian]]
            [kabel.auth.websocket :as auth] [superv.async :refer [S]]))

(defn checked [x] (if (instance? js/Error x) (throw x) x))

(defn init []
  (go
    (let [[id revision commit] (map uuid js/fixture)
          cache-name (str "cache-" id "-" revision)
          cache (<! (idb/connect-idb-store cache-name))
          requests (atom [])
          {:keys [middleware fetch!]} (wire/client)
          token (aget js/fixture 3)
          bulk (uuid (aget js/fixture 4))
          other (uuid (aget js/fixture 5))
          client (peer/client-peer S (random-uuid)
                                   (comp rpc/middleware middleware
                                         (auth/authenticate-middleware {:token token}))
                                   fressian)
          backend (pull/store (fn [op key opts]
                                (swap! requests conj [op key])
                                (fetch! op key opts)))]
      (try
        (let [host (checked (<! (rpc/connect S client (str "ws://127.0.0.1:" (aget js/fixture 6) "/reads"))))
              ping (fn [i] (rpc/invoke client host 'fixture/ping {:n i} {:timeout-ms 5000}))
              _ (assert (= 1 (checked (<! (ping 1)))))
              store (checked (<! (tier/connect-tiered-store cache backend :write-policy :frontend-only
                                                            :read-policy :frontend-first)))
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
          (let [denied (<! (fetch! :binary (random-uuid) {}))]
            (assert (= :konserve-sync.kabel/denied (:type (ex-data denied)))))
          (let [idle (atom [])]
            (dotimes [i 15]
              (let [t (js/performance.now)]
                (assert (= i (checked (<! (ping i)))))
                (swap! idle conj (- (js/performance.now) t))))
            (js/console.log "idle median" (nth (sort @idle) 7) "max" (apply max @idle)))
          (let [start (js/performance.now)
                tasks (cond-> {(fetch! :binary bulk {}) 42}
                        (aget js/fixture 7) (assoc (fetch! :binary other {}) 77))]
            (loop [pending tasks samples []]
              (if (seq pending)
                (let [[v port] (clojure.core.async/alts!
                                (conj (vec (keys pending)) (clojure.core.async/timeout 5)))]
                  (if-let [expected (get pending port)]
                    (do
                      (checked v)
                      (assert (= (* 16 1024 1024) (.-length v)))
                      (assert (.every v (fn [x] (= x expected))))
                      (recur (dissoc pending port) samples))
                    (let [t (js/performance.now) n (count samples)]
                      (assert (= n (checked (<! (ping n)))))
                      (recur pending (conj samples (- (js/performance.now) t))))))
                (let [n (count samples) sorted (sort samples)]
                  (assert (pos? n))
                  (js/console.log "bulk" (- (js/performance.now) start) "objects" (count tasks)
                                  "pings" n "median" (nth sorted (quot n 2))
                                  "p95" (nth sorted (int (* 0.95 n))) "max" (last sorted))))))
          (js/finish))
        (catch :default e (js/failure (str e " " (.-stack e))))
        (finally (<! (.close (:backing cache))) (<! (idb/delete-idb cache-name)))))))
