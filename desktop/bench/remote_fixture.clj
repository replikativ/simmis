;; Synthetic, isolated database only. The entire store belongs to one reader.
(require '[is.simm.memory :as memory] '[datahike.api :as d] '[geschichte.repo :as repo] '[konserve.core :as k]
         '[konserve-sync.http :as http] '[konserve-sync.pull :as pull])
(import '[com.sun.net.httpserver HttpServer HttpHandler] '[java.net InetSocketAddress])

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
      authorize (partial authorized scope)
      server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
      port (.getPort (.getAddress server))]
  (.createContext server "/read/"
                  (reify HttpHandler
                    (handle [_ exchange]
                      (with-open [e exchange]
                        (try
                          (let [suffix (subs (.getPath (.getRequestURI e)) 5)
                                {:keys [body status headers]} (http/response store authorize suffix)]
                            (println suffix status)
                            (doseq [[k v] headers] (.set (.getResponseHeaders e) k v))
                            (.sendResponseHeaders e status (if body (alength body) -1))
                            (when body (.write (.getResponseBody e) ^bytes body)))
                          (catch Exception error (.printStackTrace error) (.sendResponseHeaders e 500 -1)))))))
  (.start server)
  (try
    (let [remote (pull/store (http/fetcher (str "http://127.0.0.1:" port "/read")))]
      (let [authorize (partial authorized (assoc-in scope [:grants [:case target] :epoch] 2))]
        (assert (= 403 (:status (http/response store authorize (str "/edn/" revision))))))
      (assert (map? (k/get (assoc remote :serializers (:serializers store)) revision nil {:sync? true}))))
    (spit "ready" (str port " " id " " revision " " commit))
    @(promise)
    (finally (.stop server 0) (d/release c))))
