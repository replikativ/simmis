;; Loaded only in the two disposable, network-isolated test installations.
(ns check-pressure
  (:require [ableger.gvisor :as m]
            [ableger.shell :as shell]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [is.simm.desktop.health :as health]))

;; Capture the server's own pool during startup. A second runtime under the
;; same cgroup would generate load without exercising admission or its metrics.
(def pool (atom nil))
(alter-var-root #'m/open-runtime
                (fn [open]
                  (fn [opts]
                    (let [rt (open opts)]
                      (reset! pool rt)
                      rt))))

(defn machine [rt account]
  (assoc (shell/base! (io/file (:store rt) "root") (io/file (:store rt) "guest"))
         :account account :command ["sleep" "180"]))

(defn refuse []
  (let [rt @pool]
    (try
      (let [live (m/start-live! rt (machine rt "third"))]
        (m/end! rt live)
        (throw (ex-info "A third account entered the full pool" {})))
      (catch clojure.lang.ExceptionInfo e
        (if (= ::m/pool-busy (:type (ex-data e))) :refused (throw e)))
      (finally (m/close-account! rt "third")))))

(defn guest []
  (let [rt (or @pool (throw (ex-info "Server did not open its pool" {})))
        accounts ["sample-a" "sample-b"]
        machines (atom [])
        work {:seed :same :ms 90000 :keep? false
              :command ["python3" "-c"
                        "import time
data = bytearray(64*1024*1024)
end = time.monotonic()+45
while time.monotonic()<end: sum(range(100000))
print(len(data))"]}]
    (try
      (doseq [account accounts]
        (swap! machines conj (m/boot! rt (assoc (machine rt account) :ready ["true"]))))
      (let [jobs (mapv (fn [machine] (future (m/step rt machine work))) @machines)
            results (mapv #(try @% (catch Exception e e)) jobs)
            spent (select-keys (m/spent rt) accounts)]
        (doseq [result results]
          (when (instance? Exception result) (throw result))
          (assert (= "67108864\n" (:out result)))
          (assert (zero? (:exit result))))
        (doseq [account accounts]
          (assert (= 268435456 (:limit (m/usage rt account))))
          (assert (= "25000 100000\n" (slurp (io/file (:cgroup rt) (str "a-" account) "cpu.max"))))
          (assert (pos? (get-in spent [account :cpu-us])))
          (assert (pos? (get-in spent [account :byte-seconds]))))
        spent)
      (finally
        (run! #(m/discard! rt %) @machines)
        (run! #(m/close-account! rt %) accounts)))))

(def client (java.net.http.HttpClient/newHttpClient))

(defn post [token endpoint request]
  (let [base "http://127.0.0.1:47295"
        builder (doto (java.net.http.HttpRequest/newBuilder (java.net.URI. (str base endpoint)))
                  (.timeout (java.time.Duration/ofSeconds 30))
                  (.header "Origin" base)
                  (.header "Content-Type" "application/edn")
                  (.POST (java.net.http.HttpRequest$BodyPublishers/ofString (pr-str request))))
        _ (when token (.header builder "Authorization" (str "Bearer " token)))
        response (.send client (.build builder) (java.net.http.HttpResponse$BodyHandlers/ofString))
        reply (edn/read-string (.body response))]
    (when (or (not= 200 (.statusCode response)) (:error reply))
      (throw (ex-info "Command failed" {:endpoint endpoint :status (.statusCode response) :error (:error reply)})))
    reply))

(defn exercise [verify?]
  (let [token (:token (post nil "/login" (edn/read-string (slurp "/data/simmis/desktop/account.edn"))))
        home (some #(when (:personal? %) %) (:directory (post token "/observe" {})))
        room (:id home)
        {:keys [id generation]} (first (:memories home))
        command #(post token "/command" (assoc % :room room))
        files #(command (assoc % :memory id :generation generation))
        monitor #(get-in (command {:op :workspace}) [:automations :monitor])
        prior (io/file "/data/trial.edn")
        path "Trial.md"
        head #(files {:op :files :folder "/"})
        timed (fn [f]
                (let [start (System/nanoTime)]
                  (f)
                  (quot (- (System/nanoTime) start) 1000000)))]
    (assert (and token room id))
    (when-not (.exists prior)
      (assert (not verify?))
      (assert (:receipt (command {:op :set-monitor :action "start" :command (str (random-uuid))
                                  :basis (:basis (monitor))}))))
    (if verify?
      (let [{:keys [text msg receipt]} (edn/read-string (slurp prior))]
        (assert (= text (get-in (files {:op :files :path path}) [:document :text])))
        (assert (= receipt (:receipt (command msg))))
        (loop [tries 90]
          (if (some #(= :completed (:status %)) (mapcat :checks (:activities (monitor))))
            {:file :recovered :post :replayed :monitor :completed}
            (do (assert (pos? tries)) (Thread/sleep 1000) (recur (dec tries))))))
      (let [times (mapv (fn [_]
                        (let [msg {:op :post :text "Trial" :command (str (random-uuid))}
                              text (str (random-uuid))
                              save {:op :save-file :basis (:revision (head)) :path path
                                    :text text :command (str (random-uuid))}
                              receipt (volatile! nil)
                              before (timed #(vreset! receipt (:receipt (command msg))))
                              write (timed #(assert (:receipt (files save))))]
                          (assert (and (:message @receipt) (= @receipt (:receipt (command msg)))))
                          (assert (= text (get-in (files {:op :files :path path}) [:document :text])))
                          (spit prior (pr-str {:msg msg :receipt @receipt :text text}))
                          [before write]))
                      (range 8))]
        {:post-ms (mapv first times) :save-ms (mapv second times)}))))

(alter-var-root
 #'health/service
 (fn [service]
   (fn [& args]
     (let [serve (apply service args)]
       (fn [uri auth]
         (doseq [[id f] [["guest" guest] ["refuse" refuse] ["exercise" #(exercise false)] ["verify" #(exercise true)]]
                 :when (.delete (io/file "/data" (str id ".start")))]
           (future
             (let [result (try (f) (catch Throwable e
                                     (.printStackTrace e)
                                     {:failed (str (class e))}))]
               (spit (io/file "/data" (str id ".out")) (pr-str result)))))
         (serve uri auth))))))
