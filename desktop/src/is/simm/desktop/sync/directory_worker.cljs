(ns is.simm.desktop.sync.directory-worker
  "One immutable listing per job. Keep the Datahike reader off the UI thread."
  (:require [cljs.reader :as edn]
            [clojure.core.async :refer [<! go promise-chan put!]]
            [datahike.api :as d]
            [datahike.index.interface :as di]
            [is.simm.desktop.sync.directory-query :as query]
            [is.simm.partial-cps.core-async :as bridge]
            [konserve.indexeddb :as idb]
            [konserve.protocols :as p]
            [konserve.tiered :as tier]
            [konserve-sync.pull :as pull]))

;; This worker closes its IndexedDB connection as soon as the query
;; completes. A detached fill of the final leaf would race that close.
(defrecord Reader [tier locks]
  p/PAssocSerializers
  (-assoc-serializers [this codecs] (assoc this :tier (p/-assoc-serializers tier codecs)))
  p/PEDNKeyValueStore
  (-get-in [_ path missing opts] (p/-get-in tier path missing (assoc opts :await-read-through? true)))
  (-exists? [_ k opts] (p/-exists? tier k opts))
  (-get-meta [_ k opts] (p/-get-meta tier k opts))
  (-update-in [_ _ _ _ _] (throw (js/Error. "Read only")))
  (-assoc-in [_ _ _ _ _] (throw (js/Error. "Read only")))
  (-dissoc [_ _ _] (throw (js/Error. "Read only"))))

(defn- fetch! [token request root kind key]
  (let [ch (promise-chan)]
    (-> (js/fetch "/directory"
          #js {:method "POST"
               :headers #js {"Content-Type" "application/edn" "Authorization" (str "Bearer " token)}
               :body (pr-str {:request request :root root :kind kind :key (str key)})})
        (.then #(.text %))
        (.then (fn [s]
                 (let [data (:bytes (edn/read-string s))]
                   (when-not data (throw (js/Error. "Directory read withdrawn")))
                   (put! ch (js/Uint8Array.from (js/atob data) #(.charCodeAt % 0))))))
        (.catch #(put! ch %)))
    ch))

(defn- checked [v]
  (if (instance? js/Error v) (throw v) v))

(defn- read! [{:keys [token request root cache]}]
  (go
    (try
      (let [local (checked (<! (idb/connect-idb-store cache)))]
        (try
          (let [remote (pull/store (fn [kind key _] (fetch! token request root kind key)))
                store (checked (<! (tier/connect-tiered-store local remote :write-policy :frontend-only
                                                              :read-policy :frontend-first)))
                mounted (di/add-konserve-handlers {:index :datahike.index/persistent-set
                                                   :store {:id (uuid (:store root))} :store-cache-size 16} (->Reader store (atom {})))
                db (checked (<! (d/commit-as-db mounted (uuid (:commit root)))))
                expression (d/q (assoc (query/request db (:folder request)) :sync? false))
                rows (bridge/unwrap-result (<! (bridge/->chan expression)))]
            (query/page rows (:revision root) (:after-path request)))
          (finally (<! (.close (:backing local))))))
      (catch :default _ {:error :unavailable}))))

(defn init! []
  ;; Konserve 0.9.426 uses window.indexedDB even in a dedicated worker.
  (when-not (exists? js/window) (set! (.-window js/self) #js {:indexedDB js/indexedDB}))
  (set! (.-onmessage js/self)
        (fn [event]
          (go
            (let [job (edn/read-string (.-data event))
                  result (<! (read! job))]
              (.postMessage js/self (pr-str result)))))))
