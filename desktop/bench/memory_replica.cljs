(ns replica
  "Browser-only probe for immutable Geschichte snapshots on two IndexedDB tiers."
  (:require [cljs.cache.wrapped :as cache]
            [clojure.core.async :refer [go <!]]
            [datahike.api :as d]
            [datahike.db :as db]
            [datahike.index.interface :as di]
            [datahike.schema-cache :as sc]
            [datahike.writing :as writing]
            [geschichte.bytes :as bytes]
            [geschichte.content :as content]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [geschichte.schema :as schema]
            [geschichte.store.blob :as blob]
            [is.simm.partial-cps.core-async :as bridge]
            [konserve.core :as k]
            [konserve.impl.defaults :as defaults]
            [konserve.indexeddb :as idb]
            [konserve.tiered :as tier]))

(defn checked [x] (if (instance? js/Error x) (throw x) x))
(def value bridge/unwrap-result)

(defn save! [store store-id id source]
  (go
    (try
      (let [source (-> source (assoc :store store)
                       (assoc-in [:config :store] {:backend :indexeddb :id store-id})
                       (assoc-in [:meta :datahike/commit-id] id))
            source (reduce (fn [db k] (update db k #(di/with-storage :datahike.index/persistent-set % (:storage store))))
                           source [:eavt :aevt :avet])
            [[key metadata] stored] (writing/db->stored source true)]
        (checked (<! (writing/flush-pending-nodes! store false)))
        (when key
          (checked (<! (k/assoc store key metadata {:sync? false}))))
        (checked (<! (k/assoc store id stored {:sync? false})))
        (:schema-meta-key stored))
      (catch :default e e))))

(defn init []
  (go
    (let [id (random-uuid)
          origin (str "origin-" id)
          cache-name (str "cache-" id)
          attach #(di/add-konserve-handlers {:index :datahike.index/persistent-set
                                             :store {:id id} :store-cache-size 1} %)
          a (<! (idb/connect-idb-store origin))
          b (<! (idb/connect-idb-store cache-name))]
      (try
        (let [writer (attach a)
              historic (random-uuid)
              commit (random-uuid)
              path "case/notes.txt"
              chunks (mapv #(bytes/utf8 (apply str (repeat 4096 %))) ["A" "B" "C"])
              file (blob/content-id (apply bytes/concat-bytes chunks))
              previous (bytes/utf8 "Earlier note")
              old (blob/content-id previous)
              pack (bytes/utf8 "synthetic pack payload")
              shard (bytes/utf8 "synthetic index payload")
              payloads (conj chunks previous pack shard)
              base (d/db-with (db/empty-db {} {:keep-history? false} {:datahike/branching-factor 16}) schema/schema)
              past (d/db-with base [{:geschichte.content/id old :geschichte.content/kind :full
                                     :geschichte.content/size (bytes/length previous) :geschichte.content/payload old}
                                    {:geschichte.stage/path path :geschichte.stage/state :present
                                     :geschichte.stage/size (bytes/length previous) :geschichte.stage/mode 33188
                                     :geschichte.stage/content [:geschichte.content/id old]}])
              current (d/db-with base
                                 [{:geschichte.commit/id commit :geschichte.commit/snapshot historic}
                                  {:geschichte.git.pack/id (random-uuid)
                                   :geschichte.git.pack/chunks [{:geschichte.chunk/index 0 :geschichte.chunk/offset 0
                                                                 :geschichte.chunk/size (bytes/length pack)
                                                                 :geschichte.chunk/payload (blob/content-id pack)}]
                                   :geschichte.git.pack/index-shards [{:geschichte.git.index/prefix 1
                                                                       :geschichte.git.index/count 1
                                                                       :geschichte.git.index/payload (blob/content-id shard)}]}
                                  {:geschichte.content/id file :geschichte.content/kind :chunks
                                   :geschichte.content/size 12288
                                   :geschichte.content/chunks
                                   (mapv (fn [i chunk]
                                           {:geschichte.chunk/index i :geschichte.chunk/offset (* i 4096)
                                            :geschichte.chunk/size 4096 :geschichte.chunk/payload (blob/content-id chunk)})
                                         (range) chunks)}
                                  {:geschichte.work/path path :geschichte.work/size 12288 :geschichte.work/mode 33188
                                   :geschichte.work/content [:geschichte.content/id file]}])
              _ (doseq [chunk payloads]
                  (value (<! (bridge/->chan (blob/put! (atom {:store writer}) chunk)))))
              _ (checked (<! (save! writer id historic past)))
              key (checked (<! (save! writer id id current)))
              store (checked (<! (tier/connect-tiered-store b a :write-policy :frontend-only
                                                             :read-policy :frontend-first)))]
          (js/startCase 3 (clj->js [path (str file)]))
          (js/trackPayloads (clj->js (mapv #(defaults/key->store-key (blob/content-id %)) payloads)))
          (doseq [mode ["cold" "warm"]]
            (cache/evict sc/schema-meta-cache key)
            (js/startRead mode)
            (let [snapshot (checked (<! (d/commit-as-db (attach store) id)))
                  conn (atom snapshot)
                  tree (value (<! (bridge/->chan (query/worktree snapshot {:sync? false}))))
                  packs (value (<! (bridge/->chan (query/git-packs snapshot {:sync? false}))))
                  result (atom [])]
              (assert (= (blob/content-id pack) (-> packs first :geschichte.git.pack/chunks first :geschichte.chunk/payload)))
              (assert (= (blob/content-id shard) (-> packs first :geschichte.git.pack/index-shards first :geschichte.git.index/payload)))
              (assert (= file (get-in tree [path :content])))
              (js/endRead mode)
              (js/startRead (str mode "Single"))
              (value (<! (bridge/->chan (content/consume-range-by-id! conn file 4100 2
                                                                 #(swap! result conj (bytes/decode-utf8 %))))))
              (assert (= ["BB"] @result))
              (js/endRead mode)
              (reset! result [])
              (js/startRead (str mode "Range"))
              (value (<! (bridge/->chan (content/consume-range-by-id! conn file 4094 5
                                                                 #(swap! result conj (bytes/decode-utf8 %))))))
              (assert (= ["AA" "BBB"] @result))
              (js/endRead mode)
              (js/startRead (str mode "History"))
              (assert (= "Earlier note" (bytes/decode-utf8 (value (<! (bridge/->chan (repo/read-at conn commit path)))))))
              (js/endRead mode)
              (js/startRead (str mode "Full"))
              (assert (= file (blob/content-id (value (<! (bridge/->chan (repo/read conn path)))))))
              (js/endRead mode)))
          (js/finish))
        (catch :default e (js/failure (str e " " (.-stack e))))
        (finally
          (<! (.close (:backing a))) (<! (.close (:backing b)))
          (<! (idb/delete-idb origin)) (<! (idb/delete-idb cache-name)))))))
