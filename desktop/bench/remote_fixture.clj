;; Synthetic, isolated database only. The entire store belongs to one reader.
(require '[is.simm.memory :as memory] '[datahike.api :as d] '[geschichte.repo :as repo] '[konserve.core :as k]
         '[konserve-sync.kabel :as wire] '[superv.async :refer [S <??]]
         '[kabel.auth.websocket :as auth] '[kabel.auth.jwt :as jwt]
         '[kabel.middleware.fressian :refer [fressian]] '[kabel.remote :as rpc]
         '[kabel.peer :as peer] '[kabel.http-kit :as http-kit])

(let [id (random-uuid)
      cfg {:store {:backend :file :path (str "disk-" id) :id id}
           :commit-graph? true :keep-history? true :schema-flexibility :write}
      _ (d/create-database cfg)
      c (d/connect cfg)
      path "case/notes.txt"
      _ (repo/init! c)
      _ (repo/write! c path (.getBytes "Earlier note"))
      _ (repo/stage-all! c)
      commit (:geschichte.commit/id (repo/commit! c {:message "initial"}))
      _ (repo/write! c path (.getBytes "New note"))
      store (:store @c)
      revision (d/commit-id @c)
      bulk (random-uuid)
      other (random-uuid)
      _ (k/bassoc store other (byte-array (* 16 1024 1024) (byte 77)) {:sync? true})
      _ (k/bassoc store bulk (byte-array (* 16 1024 1024) (byte 42)) {:sync? true})
      objects (into {} (for [{:keys [key type]} (k/keys store {:sync? true})
                             :when (uuid? key)] [key type]))
      target [:notes :main]
      catalog (memory/attach (memory/catalog :firm) :case target #{:read})
      scope {:organization :firm :actor :reader
             :grants {[:case target] {:epoch 1 :revision revision :rights #{:read}}}}
      basis (memory/admit catalog scope :case nil :read)
      authorized (fn [current key]
                   (try (memory/recheck! catalog current basis)
                        (objects key)
                        (catch clojure.lang.ExceptionInfo _ nil)))
      secret (str (random-uuid) (random-uuid))
      token (jwt/sign-hs256 secret {:sub "reader" :exp (+ 600 (quot (System/currentTimeMillis) 1000))})
      port (with-open [socket (java.net.ServerSocket. 0)] (.getLocalPort socket))
      url (str "ws://127.0.0.1:" port "/reads")
      host (random-uuid)
      handler (http-kit/create-http-kit-handler! S url host (atom {}) (atom {})
                                                 {:server-opts {:ip "127.0.0.1"}})
      serve (wire/serve store (fn [principal key]
                                (when (= "reader" (:sub principal))
                                  (authorized scope key))))
      server (peer/server-peer S handler host
                               (comp rpc/middleware serve
                                     (auth/validate-middleware {:jwt {:secret secret :alg :HS256}}))
                               fressian)]
  (assert (nil? (authorized (assoc-in scope [:grants [:case target] :epoch] 2) revision)))
  (rpc/register! 'fixture/ping (fn [{:keys [n]}] n))
  (rpc/serve server {:authorize (fn [{:keys [principal fn-name]}]
                                  (and (= "reader" (:sub principal)) (= 'fixture/ping fn-name)))})
  (<?? S (peer/start server))
  (try
    (spit "ready" (clojure.string/join " " [port id revision commit token bulk other]))
    @(promise)
    (finally (<?? S (peer/stop server)) (d/release c))))
