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
                                   ;; Up to two minutes to verify a listed calendar,
                                   ;; then the paired terminal's two-minute decision.
                                   (and (= path "/room-calendar") (or (:choice data) (= :copy-event (:action data)))) 255000
                                   (#{"/room-calendar" "/connections" "/mail-review" "/conversation-source" "/mail-sync"} path) 135000
                                   (= path "/google/verify") 195000
                                   (= path "/google/share") 315000
                                   (#{"/file-import" "/file-mirror" "/mail-send"} path) 335000
                                   (= path "/google/refresh") 255000
                                   (or (:proposal data) (#{:save-draft :draft-trial :decide-proposal} (:op data))) 300000
                                   :else 30000)
                                (quot (count body) 100)))]
    (-> (js/fetch path
                  #js {:method "POST" :body body :signal (.-signal abort)
                       :keepalive (and (= path "/meeting") (= "left" (:event data)))
                       :headers (clj->js (cond-> {"Content-Type" "application/edn"}
                                           token (assoc "Authorization" (str "Bearer " token))))})
        (.then (fn [r]
                 (cond
                   (and (= path "/file-mirror") (= :download (:action data))
                        (.-ok r) (= "application/octet-stream" (.get (.-headers r) "Content-Type")))
                   (.then (.blob r) (fn [blob] {:download blob}))
                   ;; Signing in explains why it was refused.
                   (#{"/login" "/join" "/reset" "/forgot"} path) (if (or (.-ok r) (#{400 401 429} (.-status r)))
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

(defn- reuse-browsers [previous result]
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

(defn- send-file!
  "Send a file as it is on the disk, without reading it into the page. `register!`
   gets the request, whose answer `reply!` is for."
  [address ^js file register! progress! reply!]
  (let [request (js/XMLHttpRequest.) unknown! #(reply! {:error :unavailable})]
    (.open request "POST" address)
    (.setRequestHeader request "Content-Type" "application/octet-stream")
    (set! (.-onprogress (.-upload request)) #(when (.-lengthComputable %) (progress! (/ (.-loaded %) (.-total %)))))
    (set! (.-onerror request) unknown!)
    (set! (.-onload request) #(if (= 200 (.-status request)) (reply! (edn/read-string (.-responseText request))) (unknown!)))
    (register! request)
    (.send request file)))

(defn open! [on-expired!]
  (let [requests (atom {})
        timer (atom nil)
        generation (atom 0)
        clear! (fn []
                 (swap! generation inc)
                 (js/clearTimeout @timer)
                 (doseq [a (vals (first (reset-vals! requests {})))] (.abort a)))]
    (letfn [(request! [token path data reply!]
              (let [abort (js/AbortController.)
                    key (if (#{"/command" "/meeting" "/file-import" "/file-mirror" "/room-calendar" "/conversation-source" "/mail-review" "/mail-reply" "/mail-send" "/mail-sync" "/google/verify" "/google/share" "/google/refresh" "/ticket" "/link-card"} path) abort path)
                    old (get (first (swap-vals! requests assoc key abort)) key)]
                (when old (.abort old))
                (.then (request-data! token path data abort)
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
                            (let [result (reuse-browsers (:browsers previous) result)
                                  status (apply! result)
                                  heads (into {} (for [[pane entry] (:browsers result)
                                                       :let [head (or (get-in entry [:data :state]) (get-in entry [:data :head]))]
                                                       :when head] [pane head]))]
                              (when (= epoch @generation)
                                (cond
                                  (= :resync status) (observe! token interest {} apply! nil)
                                  (or error (nil? cursor)) (reset! timer (js/setTimeout #(observe! token interest {} apply! nil) 2000))
                                  :else (observe! token interest {:cursor cursor :after (:position result) :heads heads}
                                                  apply! (select-keys result [:browsers])))))))))]
      {:stop! clear!
       :meeting! (fn [token data reply!]
                   ;; Page teardown aborts ordinary requests. A final leave
                   ;; carries no UI callback and may outlive this window.
                   (if (= "left" (:event data))
                     (post! token "/meeting" data (js/AbortController.))
                     (request! token "/meeting" data reply!)))
       :preview! (fn [token target reply!] (request! token "/preview" target reply!))
       :login! (fn [credentials reply!] (request! nil (cond (:invitation credentials) "/join" (:reset credentials) "/reset" :else "/login") credentials reply!))
       :forgotten! (fn [data reply!] (request! nil "/forgot" data reply!))
       :reset-link! (fn [token data reply!] (request! token "/reset-link" data reply!))
       :account! (fn [token data reply!] (request! token "/connections" data reply!))
       :google! (fn [token data reply!] (request! token "/google/connect" data reply!))
       :mail-send! (fn [token data reply!] (request! token "/mail-send" data reply!))
       :mail-sync! (fn [token data reply!] (request! token "/mail-sync" data reply!))
       :refresh-gmail! (fn [token data reply!] (request! token "/google/refresh" data reply!))
       :share-gmail! (fn [token data reply!] (request! token "/google/share" data reply!))
       :verify-gmail! (fn [token data reply!] (request! token "/google/verify" data reply!))
       :mirror! (fn [token data reply!] (request! token "/file-mirror" data reply!))
       :import! (fn [token data reply!] (request! token "/file-import" data reply!))
       :calendar! (fn [token data reply!] (request! token "/room-calendar" data reply!))
       :source! (fn [token data reply!] (request! token "/conversation-source" data reply!))
       :mail-reply! (fn [token data reply!] (request! token "/mail-reply" data reply!))
       :review-mail! (fn [token data reply!] (request! token "/mail-review" data reply!))
       :mail! (fn [token data reply!] (request! token "/mail-connection" data reply!))
       :github! (fn [token data reply!] (request! token "/github-connection" data reply!))
       :password! (fn [token data reply!] (request! token "/password" data reply!))
       :logout! (fn [token] (clear!) (post! token "/logout" {} (js/AbortController.)))
       :subscribe! (fn [token interest apply!] (observe! token interest {} apply! nil))
       :ticket! (fn [token data & [reply!]] (request! token "/ticket" data (or reply! identity)))
       :upload! (fn [token command ^js file progress! reply!]
                  (let [ticket (str (random-uuid))]
                    (request! token "/ticket" {:ticket ticket :upload command :size (.-size file)}
                              (fn [{:keys [error] :as reply}]
                                (if error
                                  (reply! reply)
                                  ;; Like any other request it ends with the session, and says nothing then.
                                  (let [current? #(contains? @requests ticket)]
                                    (send-file! (str "/upload/" ticket) file #(swap! requests assoc ticket %)
                                                #(when (current?) (progress! %))
                                                #(when (current?) (swap! requests dissoc ticket) (reply! %)))))))))
       :link-card! (fn [token target reply!] (request! token "/link-card" target reply!))
       :write-down! (fn [token file reply!] (request! token "/transcribe" file reply!))
       :send! (fn [token command reply!] (request! token "/command" command reply!))})))
