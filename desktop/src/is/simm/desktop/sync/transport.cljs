(ns is.simm.desktop.sync.transport
  "One owner for the current session's requests and observation loop.
   A reconnect always reads a fresh snapshot. Writes are never auto-retried."
  (:require [cljs.reader :as edn]))

(defn- post! [token path data abort]
  (let [body (pr-str data)
        timer (js/setTimeout #(.abort abort)
                             ;; Merging a whole imported history takes a while, and
                             ;; a large file gets a second more for every 100 KB.
                             (+ (cond (= path "/transcribe") 3600000
                                   (#{:read-proposal :decide-proposal :convert-types} (:op data)) 300000
                                   :else 30000)
                                (quot (count body) 100)))]
    (-> (js/fetch path
                  #js {:method "POST" :body body :signal (.-signal abort)
                       :keepalive (and (= path "/meeting") (= "left" (:event data)))
                       :headers (clj->js (cond-> {"Content-Type" "application/edn"}
                                           token (assoc "Authorization" (str "Bearer " token))))})
        (.then (fn [r]
                 (cond
                   ;; Signing in explains why it was refused.
                   (#{"/login" "/join"} path) (if (or (.-ok r) (#{400 401 429} (.-status r)))
                                                (-> (.text r) (.then edn/read-string)) {:error :unavailable})
                   (= 401 (.-status r)) {:error :signed-out}
                   (or (= 400 (.-status r)) (.-ok r)) (-> (.text r) (.then edn/read-string))
                   :else {:error :unavailable})))
        (.catch (fn [_] {:error :unavailable}))
        (.finally #(js/clearTimeout timer)))))

(defn- request-data! [token path data ^js abort]
  ;; Each idle tab used to hold one HTTP/1.1 connection for 20 seconds.
  ;; Share only the right to wait for a given wakeup, never session data.
  ;; New cursors must not block readers catching up on an older cursor.
  (if (and (= path "/observe") (:cursor data) (.-locks js/navigator))
    (let [start (js/performance.now)
          signal (.-signal abort)]
      (-> (.request (.-locks js/navigator) (str "simmis.observe." (:cursor data))
                    #js {:signal signal}
                    (fn [_]
                      ;; After waiting behind another tab, reconcile immediately
                      ;; even if its poll ended on timeout without a cursor change.
                      (post! token path (if (> (- (js/performance.now) start) 1000)
                                          (dissoc data :cursor) data) abort)))
          (.catch (fn [_] {:error :unavailable}))))
    (post! token path data abort)))

(defn- reuse-files [previous result]
  ;; Only within this subscription. The server checks the actor and attachment
  ;; generation before each unchanged response. A denial drops the old data.
  (if-not (:browsers result) result
          (update result :browsers
                  (fn [entries]
                    (into {} (for [[pane entry] entries
                                   :let [old (get previous pane)]]
                               [pane (if (and (get-in entry [:data :unchanged?])
                                              (= (:request old) (:request entry)))
                                       old entry)]))))))

(defn- directory! [token abort request root cache]
  (js/Promise.
    (fn [resolve reject]
      (let [worker (js/Worker. "/js/worker.js")
            signal (.-signal abort)
            fail #(reject (js/Error. "Directory unavailable"))
            timer (js/setTimeout #(do (.terminate worker) (fail)) 15000)
            stop! (fn [] (js/clearTimeout timer) (.terminate worker))]
        (.addEventListener signal "abort" #(do (stop!) (fail)) #js {:once true})
        (set! (.-onerror worker) #(do (stop!) (fail)))
        (set! (.-onmessage worker)
              (fn [e]
                (stop!)
                (let [result (edn/read-string (.-data e))]
                  (if (:error result) (fail)
                      (-> (post! token "/directory" {:request request :root root :kind :verify} abort)
                          (.then #(if (:valid? %) (resolve result) (fail))))))))
        (.postMessage worker (pr-str {:token token :request request :root root :cache cache}))))))

(defn- hydrate! [token abort response caches]
  (let [jobs (for [[k {:keys [request data]}] (:browsers response)
                   :let [root (:directory-root data)] :when root]
               (let [key [(:store root) (select-keys request [:room :generation :memory])]
                     name (or (get @caches key) (str "directory-" (random-uuid)))]
                 (swap! caches assoc key name)
                 (-> (directory! token abort request root name)
                     (.then (fn [listing] [k listing])))))]
    (if (seq jobs)
      (-> (js/Promise.all (to-array jobs))
          (.then (fn [pairs] (reduce (fn [r [k v]] (assoc-in r [:browsers k :data] v))
                                      response pairs))))
      response)))

(defn open! [on-expired!]
  (let [requests (atom {})
        timer (atom nil)
        generation (atom 0)
        caches (atom {})
        replicate? (atom (boolean (and (exists? js/Worker) (exists? js/indexedDB))))
        clear-cache! (fn []
                       (doseq [name (vals (first (reset-vals! caches {})))]
                         (try (.deleteDatabase js/indexedDB name) (catch :default _ nil))))
        permission-cut (atom nil)
        clear! (fn []
                 (swap! generation inc)
                 (clear-cache!)
                 (js/clearTimeout @timer)
                 (doseq [a (vals (first (reset-vals! requests {})))] (.abort a)))]
    (letfn [(request! [token path data reply!]
              (let [abort (js/AbortController.)
                    key (if (#{"/command" "/meeting"} path) abort path)
                    old (get (first (swap-vals! requests assoc key abort)) key)]
                (when old (.abort old))
                (.then (if (and (= "/observe" path) @replicate? (seq (:rail data)))
                         (-> (request-data! token path (assoc data :replicate? true) abort)
                             (.then #(when-not (.-aborted (.-signal abort))
                                       (hydrate! token abort % caches)))
                             (.catch (fn [_]
                                       (when-not (.-aborted (.-signal abort))
                                         (reset! replicate? false)
                                         (clear-cache!)
                                         (post! token path (dissoc data :cursor :heads) abort)))))
                         (request-data! token path data abort))
                       (fn [response]
                         (when (identical? abort (get @requests key))
                           (swap! requests dissoc key)
                           (if (and token (= :signed-out (:error response)))
                             (do (clear!) (on-expired!))
                             (reply! response)))))
                (fn []
                  (when (identical? abort (get @requests key))
                    (swap! requests dissoc key)
                    (.abort abort)))))
            (observe! [token interest subscription apply! previous]
              (js/clearTimeout @timer)
              (let [epoch (swap! generation inc)]
                (request! token "/observe" (merge interest subscription)
                          (fn [{:keys [error cursor] :as result}]
                          ;; Roster reconciliation can subscribe again during apply!.
                            (let [cut (select-keys result [:membership-revision :version])
                                  _ (when (or error (>= (count @caches) 16)
                                              (and @permission-cut (not= cut @permission-cut)))
                                      (clear-cache!))
                                  _ (reset! permission-cut cut)
                                  result (reuse-files previous result)
                                  status (apply! result)
                                  heads (into {} (for [[pane entry] (:browsers result)
                                                       :let [head (or (get-in entry [:data :state]) (get-in entry [:data :head]))]
                                                       :when head] [pane head]))]
                              (when (= epoch @generation)
                                (cond
                                  (= :resync status) (observe! token interest {} apply! nil)
                                  (or error (nil? cursor)) (reset! timer (js/setTimeout #(observe! token interest {} apply! nil) 2000))
                                  :else (observe! token interest {:cursor cursor :after (:position result) :heads heads}
                                                  apply! (:browsers result)))))))))]
      {:stop! clear!
       :meeting! (fn [token data reply!]
                   ;; Page teardown aborts ordinary requests. A final leave
                   ;; carries no UI callback and may outlive this window.
                   (if (= "left" (:event data))
                     (post! token "/meeting" data (js/AbortController.))
                     (request! token "/meeting" data reply!)))
       :preview! (fn [token target reply!] (request! token "/preview" target reply!))
       :login! (fn [credentials reply!] (request! nil (if (:invitation credentials) "/join" "/login") credentials reply!))
       :password! (fn [token data reply!] (request! token "/password" data reply!))
       :logout! (fn [token] (clear!) (post! token "/logout" {} (js/AbortController.)))
       :subscribe! (fn [token interest apply!] (observe! token interest {} apply! nil))
       :ticket! (fn [token data] (request! token "/ticket" data identity))
       :write-down! (fn [token file reply!] (request! token "/transcribe" file reply!))
       :send! (fn [token command reply!] (request! token "/command" command reply!))})))
