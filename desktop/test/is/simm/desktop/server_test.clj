(ns is.simm.desktop.server-test
  "Sign-in, invitations and sessions over HTTP, against a real instance."
  (:require [clojure.core.async]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [datahike.api :as d]
            [jsonista.core :as json]
            [konserve.metrics :as store-metrics]
            [dvergr.agent.workspace :as ws]
            [dvergr.scheduler.core :as scheduler]
            [dvergr.system.db :as system]
            [dvergr.chat.persist :as persist]
            [dvergr.channels.telegram :as bot]
            [is.simm.desktop.slack :as slack]
            [is.simm.desktop.telegram-connection :as telegram-connection]
            [is.simm.desktop.telegram-store :as telegram-store]
            [is.simm.desktop.account-mail :as account-mail]
            [is.simm.desktop.accounts :as accounts]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.calendar-delivery :as calendar-delivery]
            [is.simm.desktop.controlled-mail :as controlled]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.external-accounts :as external]
            [is.simm.desktop.connector-http :as connector-http]
            [is.simm.desktop.google-connection :as connection]
            [is.simm.desktop.health :as health]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.large :as large]
            is.simm.desktop.link-card-test
            [is.simm.desktop.operations :as operations]
            [is.simm.desktop.requests :as requests]
            is.simm.desktop.live-test
            is.simm.desktop.camera-test
            [is.simm.desktop.room-calendar :as calendar]
            is.simm.desktop.room-calendar-test
            is.simm.desktop.drive-import-test
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.mail-sync :as sync]
            [is.simm.desktop.mail-delivery :as mail-delivery]
            [is.simm.desktop.mail-format :as fmt]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.server :as server]
            [is.simm.rooms.journal :as journal]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.telegram :as telegram]
            [is.simm.desktop.telegram-bridge :as telegram-bridge]
            [is.simm.desktop.trusted-review :as review]
            [is.simm.desktop.sync.channel :as channel]
            [is.simm.desktop.sync.reader :as reader]
            [is.simm.desktop.sync.observation :as observation]
            [replikativ.logging :as log]
            [taoensso.trove :as trove])
  (:import [java.net URI StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]))

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn- request! [port path token data & [origin]]
  (let [builder (doto (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                  (.header "Content-Type" "application/edn")
                  (.header "Origin" (or origin (str "http://127.0.0.1:" port)))
                  (.POST (HttpRequest$BodyPublishers/ofString (pr-str data))))
        _ (when token (.header builder "Authorization" (str "Bearer " token)))
        reply (.send ^HttpClient @client (.build builder) (HttpResponse$BodyHandlers/ofString))]
    (assoc (let [body (edn/read-string (.body reply))] (if (map? body) body {:body body}))
           :status (.statusCode reply))))

(defn- fetch!
  "What Git asks first, with this token as the password."
  [port address token & headers]
  (let [builder (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port address "/info/refs?service=git-upload-pack")))]
    (doseq [[k v] (partition 2 headers)] (.header builder k v))
    (when token
      (.header builder "Authorization" (str "Basic " (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str "me:" token))))))
    (let [reply (.send ^HttpClient @client (.build builder) (HttpResponse$BodyHandlers/ofString))]
      [(.statusCode reply) (.body reply)])))

(def ^:private measuring-token (apply str (repeat 32 "m")))

(defn- with-server [f & [extra]]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "simmis-server-" (make-array java.nio.file.attribute.FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (d/create-database config)
      (let [conn (d/connect config) streams (atom {})]
        (try
          (d/transact conn system/schema)
          (organization/install! conn)
          (is (nil? (accounts/ensure-admin! conn {:email "Ada@example.invalid" :name "Ada" :password "correct horse"})))
          (is (nil? (accounts/ensure-admin! conn {:email "other@example.invalid" :name "Eve" :password "second admin"})))
          (instance/with-instance root
            (merge {:organization conn :wake! #(some-> (get @streams %) channel/invalidate!)
                    :wake-post! #(some-> (get @streams %1) (channel/invalidate! %2))}
                   (select-keys extra [:credit :allowance]))
            (fn [host]
              (with-open [mailbox (mail/service host (when-let [sources (:mail-sources extra)] (sources conn))
                                                #(some-> (get @streams %) channel/invalidate!))]
                (when-let [running (:test-host extra)]
                  (reset! running (assoc host :mail mailbox :controlled-mail (:controlled-mail extra))))
                (doseq [exercise (remove nil? [f (:again extra)])]
                  (server/serve! (assoc (merge host extra) :mail mailbox :sessions (atom {}) :streams streams
                                      :file-imports (when-let [setup (:import-setup extra)] (setup conn))
                                      :room-calendars (when-let [setup (:calendar-setup extra)] (setup conn))
                                      :private-root root :account-offers (when-let [setup (:account-setup extra)] (setup conn))
                                      :reviewers (when-let [setup (:review-setup extra)] (setup conn))
                                      :channels (if-let [setup (:channels-setup extra)]
                                                  (setup conn)
                                                  (when-let [external (if-let [setup (:external-setup extra)]
                                                                        (setup conn) (:external extra))]
                                                    [external]))
                                      :telegram-stores (when-let [setup (:stores-setup extra)] (setup conn))
                                      :leases (atom {}) :limiter (accounts/limiter)
                                      :health (health/service root {:sessions (atom {}) :streams streams} measuring-token))
                               0 (fn [port] (exercise (partial request! port) port)))))))
          (finally (d/release conn) (d/delete-database config))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(defn- look!
  "Status and text of a path, asked for by something that is no browser."
  [port path & [token]]
  (let [builder (HttpRequest/newBuilder (URI. (str "http://localhost:" port path)))]
    (when token (.header builder "Authorization" (str "Bearer " token)))
    (let [reply (.send ^HttpClient @client (.build builder) (HttpResponse$BodyHandlers/ofString))]
      [(.statusCode reply) (.body reply)])))

(defn- while-paused
  "Stop exactly one request at a known boundary. Never rely on a sleep."
  [v match? observe change!]
  (let [ready (promise) resume (promise) f @v]
    (with-redefs-fn
      {v (fn [& args]
           (let [result (apply f args)]
             (when (and (match? args) (not (realized? ready)))
               (deliver ready true)
               (is (= true (deref resume 30000 :timeout))))
             result))}
      (fn []
        (let [reply (future (observe))]
          (try
            (is (= true (deref ready 30000 :blocked)))
            (change!)
            (finally (deliver resume true)))
          (deref reply 30000 :blocked))))))

(deftest workspace-reads-an-acknowledged-prefix
  (let [hosted (atom nil)]
    (with-server
      (fn [post _]
        (let [{:keys [token actor]} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
              room (get-in (post "/command" token {:op :create-room :title "Reading"
                                                   :command (str (random-uuid))}) [:receipt :id])
              {:keys [state] :as desk} ((:lookup @hosted) room)
              read! #(get-in (post "/observe" token {:rooms [room]}) [:loaded room])
              change! (fn [enabled]
                        (locking state
                          (journal/record! desk @#'operations/fold
                                           {:op :set-guide :actor actor :enabled enabled :command (str (random-uuid))})))
              before (journal/read-basis desk)
              gap (promise) reader (promise) pin journal/read-basis]
          ;; Includes both version checks and the workspace projection.
          (locking state
            (is (true? (:guide-enabled (deref (future (read!)) 15000 :blocked)))))
          ;; Like a worker, hold only the room monitor. Stop after commit
          ;; and before reset! so the reader sees the successor slot.
          (with-redefs [journal/read-basis
                        (fn [target]
                          (let [basis (pin target)]
                            (when (= room (:room-id target)) (deliver gap (nil? basis)))
                            basis))]
            (while-paused #'journal/append! (fn [[target]] (= room (:room-id target)))
              #(change! false)
              #(do (deliver reader (future (read!)))
                   (is (true? (deref gap 15000 :missed)))
                   (is (not (realized? @reader))))))
          (let [view (deref @reader 15000 :blocked)]
            (is (false? (:guide-enabled view)))
            (is (= (inc (:position @(:state before))) (:journal-position view)))
            (is (true? (:guide-enabled @(:state before))))
            (is (some? (journal/read-basis (merge desk before)))))
          ;; Cross a complete publication between samples. Reading the DB
          ;; first would accept the newer fold against the older DB.
          (let [first? (atom true)
                sample (fn [k] @(k (if (compare-and-set! first? true false) before desk)))]
            (is (nil? (journal/read-basis (assoc desk :state (delay (sample :state))
                                                       :conn (delay (sample :conn)))))))
          ;; A direct caller has no HTTP version check. Lose the writer's
          ;; acknowledgement between projection and return.
          (let [append! journal/append!
                reply (while-paused #'operations/observe (constantly true)
                        #(operations/invoke! @hosted actor :workspace {:room room})
                        #(with-redefs [journal/append! (fn [target row]
                                                         (append! target row)
                                                         (throw (ex-info "lost reply" {})))]
                           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"lost reply" (change! true)))))]
            (is (= {:error :unavailable} reply))
            (is (nil? (journal/read-basis desk)))
            (is (nil? (:chat (read!)))))))
      {:test-host hosted})))

(deftest post-demand-includes-timeline-only-rooms
  (let [interest #'reader/post-interest
        data {:independent-wait? true :rooms ["open"] :windows {"pane" {:room "thread"}}
              :activity {:op :calendar-overview :rooms ["calendar"]}}]
    (is (= #{"open" "thread" "calendar"} (interest data)))
    (is ((interest (dissoc data :independent-wait?)) "other-tab"))
    (is ((interest (assoc data :independent-wait? false)) "other-tab"))
    (is (= #{"one"} (interest {:independent-wait? true :activity {:op :calendar :room "one"}})))
    (doseq [broad [{:briefing {}} {:search {}} {:unknown true} {:activity {:op :message-history}}]]
      (is ((interest (merge data broad)) "other")))))

(deftest shared-and-independent-waits
  (with-server
    (fn [post _]
      (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            command #(post "/command" token (assoc %2 :op %1 :command (str (random-uuid))))
            create #(get-in (command :create-room {:title %}) [:receipt :id])
            a (create "First tab") b (create "Second tab")
            say #(get-in (command :post {:room % :text "A plain post"}) [:receipt :message])
            read! #(post "/observe" token %)
            wait! channel/cursor!]
        (doseq [independent? [true false]]
          (let [cursor (:cursor (read! {:rooms [a]}))
                start (promise) inspected (promise)]
            (with-redefs [channel/cursor!
                          (fn [stream before ms interested?]
                            (let [armed (reify clojure.lang.IDeref
                                          (deref [_] (let [prior @stream] (deliver start true) prior)))]
                              (wait! armed before ms
                                     (fn [room]
                                       (let [accept? (boolean (interested? room))]
                                         (deliver inspected [room accept?])
                                         accept?)))))]
              (let [job (future (read! (cond-> {:rooms [a] :cursor cursor}
                                         independent? (assoc :independent-wait? true))))]
                (is (true? (deref start 5000 false)))
                (is (some? (say b)))
                (is (= [b (not independent?)] (deref inspected 5000 nil)))
                (when independent?
                  (is (not (realized? job)))
                  (is (some? (say a))))
                (let [answer (deref job 10000 nil)]
                  (is (= 200 (:status answer)))
                  (is (not= cursor (:cursor answer)))
                  (is (= #{a} (set (keys (:loaded answer))))))))))))))

(deftest revalidate-at-handoff
  ;; An adapter may queue a packet after encoding. Keep only its final
  ;; check, then cross each invalidation without recapturing any data.
  (let [session (atom {:actor "viewer"})
        version (atom 1)
        now (System/currentTimeMillis)
        view {:loaded {} :activity {:data {:schedule {:observed now}}}}
        host {:fence (Object.) :organization (atom :old)}]
    (with-redefs-fn {#'reader/capture (constantly {:cut 1 :view view :organization (java.lang.ref.WeakReference. :old)})
                     #'reader/basis (fn [& _] @version)}
      (fn []
        (let [{:keys [check! packet]} (#'reader/prepare host "viewer" {} nil (fn [_] @session) identity)]
          (is (pos? (get-in packet [:activity :data :schedule :remaining-ms])))
          (is (= :ok (check!)))
          (let [expired? calendar/expired?]
            (with-redefs [calendar/expired? (fn [schedule _] (expired? schedule (+ now 600000)))]
              (is (= :changed (check!)))))
          (reset! version 2)
          (is (= :changed (check!)))
          (reset! session nil)
          (is (= :expired (check!))))))))

(deftest a-publication-retry-has-one-deadline
  (let [slots (java.util.concurrent.Semaphore. 1)
        retry! #'reader/refresh
        attempts (atom 0)
        signal (deliver (promise) true)
        next! #(case (swap! attempts inc)
                 1 {:pending signal}
                 2 {:packet :fresh})]
    (is (= {:error :busy} (retry! slots (System/nanoTime) next!)))
    (is (= {:packet :fresh} (retry! slots (+ (System/nanoTime) 5000000000) next!)))
    (is (= 2 @attempts))
    (is (= 1 (.availablePermits slots)))))

(deftest publication-wait-yields-to-other-rooms
  (let [host (atom nil) pool (reader/pool) stats (:stats pool)]
    (with-server
      (fn [post _]
        (let [{:keys [actor token]} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
              command #(post "/command" token (assoc %2 :op %1 :command (str (random-uuid))))
              create #(get-in (command :create-room {:title %}) [:receipt :id])
              a (create "Publishing") b (create "Independent")
              invitation (:invitation (command :add-person {:name "Kim" :email "kim@example.invalid"}))
              member (post "/join" nil {:invitation invitation :password "second member"})
              scope {:room a :person (:actor member)}
              {:keys [state] :as desk} ((:lookup @host) a)
              read! #(post "/observe" %1 {:rooms %2})
              toggle! #(locking state
                         (journal/record! desk @#'operations/fold
                           {:op :set-guide :actor actor :enabled (not (:guide-enabled @state))
                            :command (str (random-uuid))}))]
          (is (:receipt (command :add-member scope)))
          (doseq [lost? [false true]]
            (let [committed (promise) resume (promise)
                  append journal/append! pin journal/read-basis
                  ;; More waiters than there are rendering slots.
                  arrived (java.util.concurrent.CountDownLatch. 10)]
              (with-redefs [journal/append!
                            (fn [target row]
                              (let [result (append target row)]
                                (when (identical? state (:state target))
                                  (deliver committed true)
                                  (deref resume 30000 false)
                                  (when lost? (throw (ex-info "reply lost" {:lost true}))))
                                result))
                            journal/read-basis
                            (fn [target]
                              (let [basis (pin target)]
                                (when (and (nil? basis) (identical? state (:state target)))
                                  (.countDown arrived))
                                basis))]
                (let [writer (future (try (toggle!) :installed
                                          (catch Exception e (if (:lost (ex-data e)) :lost (throw e)))))]
                  (try
                    (is (true? (deref committed 10000 false)))
                    (let [jobs (mapv (fn [_] (future (read! token [b a]))) (range 9))
                          other (future (read! (if lost? token (:token member)) [a]))]
                      (is (.await arrived 10 java.util.concurrent.TimeUnit/SECONDS))
                      (is (not-any? realized? (conj jobs other)))
                      (is (get-in (deref (future (read! token [b])) 5000 nil) [:loaded b :journal-position]))
                      (is (zero? (:active (stats))))
                      (when-not lost?
                        (is (:receipt (deref (future (command :remove-member scope)) 5000 nil))))
                      (deliver resume true)
                      (is (= (if lost? :lost :installed) (deref writer 10000 nil)))
                      (doseq [job jobs]
                        (let [reply (deref job 10000 nil) view (get-in reply [:loaded a])]
                          (is (get-in reply [:loaded b :journal-position]))
                          (if lost?
                            (is (= {:error :denied} view))
                            (is (= [(:position @state) false] [(:journal-position view) (:guide-enabled view)])))))
                      (let [reply (deref other 10000 nil)]
                        (is (= 200 (:status reply)))
                        (is (nil? (get-in reply [:loaded a :chat])))))
                    (finally (deliver resume true) @writer))))))))
      {:test-host host :observation-pool pool})
    (is (= {:active 0 :queued 0 :occupied 0 :refused 0} (stats)))))

(deftest calendar-and-chat-pin-one-room-value
  (let [host (atom nil)]
    (with-server
      (fn [post _]
        (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" token (assoc %2 :op %1 :command (str (random-uuid))))
              room (get-in (command :create-room {:title "Shared read"}) [:receipt :id])
              desk ((:lookup @host) room)
              say #(get-in (command :post {:room room :text %}) [:receipt :message])
              id (say "First post")
              read! #(post "/observe" token {:rooms [room] :activity %})
              request {:op :calendar-overview :rooms [room]}
              reads (atom 0) pin journal/read-basis]
          (with-redefs [journal/read-basis (fn [h] (swap! reads inc) (pin h))]
            (let [answer (locking (:state desk) (deref (future (read! request)) 10000 nil))]
              (is (= [id] (mapv :id (get-in answer [:activity :data :rows]))))
              (is (= [id] (mapv :id (get-in answer [:loaded room :chat]))))
              (is (= 1 @reads))))
          (doseq [activity [request {:op :calendar :room room}]]
            (let [answer (while-paused #'conversation/calendar
                           (fn [_]
                             (is (not (Thread/holdsLock (:fence @host))))
                             (is (not (Thread/holdsLock (:state desk))))
                             true)
                           #(read! activity)
                           #(is (:receipt (command :change-message
                                                    {:room room :message id :text (str (random-uuid))}))))]
              (is (= {:status 200 :error :changed} answer))))))
      {:test-host host})))

(deftest latest-page-outside-admission
  (let [hosted (atom nil)]
    (with-server
      (fn [post _]
        (let [{:keys [token actor]} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
              write! #(operations/invoke! @hosted actor %1 (assoc %2 :command (str (random-uuid))))
              room (get-in (write! :create-room {:title "Pinned"}) [:receipt :id])
              say #(get-in (write! :post {:room room :text %}) [:receipt :message])
              first-id (say "before")
              read! #(post "/observe" token {:rooms [room]})
              texts #(mapv :text (get-in % [:loaded room :chat]))
              desk ((:lookup @hosted) room)
              during (fn [boundary change!]
                       (let [held (atom nil)]
                         (while-paused boundary
                           (fn [_]
                             (reset! held (or (Thread/holdsLock (:fence @hosted))
                                              (Thread/holdsLock (:state desk))))
                             true)
                           read!
                           #(do (is (false? @held))
                                (when (false? @held) (change!))))))]
          ;; Advance the real database after capture, before decoding any posts.
          (let [old (during #'conversation/chat-id #(is (say "after")))]
            (is (= ["before"] (texts old)))
            (is (= ["before" "after"] (texts (post "/observe" token {:rooms [room] :cursor (:cursor old)})))))
          ;; The second read hits the page cache and skips the chat lookup.
          ;; Pause after sharing rows but before applying this viewer's rights.
          (let [reply (during #'conversation/rows-at
                              #(is (:receipt (write! :change-message
                                                     {:room room :message first-id :text "edited"}))))]
            (is (= :changed (:error reply)))
            (is (nil? (:loaded reply)))
            (is (nil? @@(:latest-page desk))))
          (with-redefs [conversation/window (fn [& _] (throw (ex-info "reader failed" {})))]
            (is (= {:error :unavailable} (get-in (read!) [:loaded room]))))
          (is (= ["edited" "after"] (texts (read!))))))
      {:test-host hosted})))

(deftest owner-activity-uses-one-pinned-read-across-windows
  (let [hosted (atom nil)]
    (with-server
      (fn [post _]
        (let [{:keys [token actor]} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
              write! #(operations/invoke! @hosted actor %1 (assoc %2 :command (str (random-uuid))))
              room (get-in (write! :create-room {:title "Activity"}) [:receipt :id])
              desk ((:lookup @hosted) room)
              read! #(post "/observe" token {:rooms [room] :windows {"other" {:room room :limit 10}}})
              workspaces ws/workspaces
              scans (atom 0)
              reads (atom [])
              lock-held? #(or (Thread/holdsLock (:fence @hosted)) (Thread/holdsLock (:state desk)))]
          (with-redefs [ws/workspaces (fn [control] (swap! scans inc) (workspaces control nil))]
            (let [view (while-paused #'scheduler/activity-at
                         (fn [[db]] (swap! reads conj [(lock-held?) db]) true)
                         read!
                         #(when (false? (ffirst @reads))
                            (is (:receipt (write! :post {:room room :text "after capture"})))))
                  latest (get-in view [:loaded room])
                  other (get-in view [:pages "other" :data])]
              (is (= [false] (mapv first @reads)))
              (is (= 1 @scans))
              (is (some? (:models latest)))
              (is (= (:models latest) (:models other)))
              (is (some? (:automations latest)))
              (is (= (:automations latest) (:automations other)))
              (is (not-any? #(= "after capture" (:text %)) (:chat latest)))
              (is (not= (second (first @reads)) @(:conn desk)))))
          (is (some #(= "after capture" (:text %)) (get-in (read!) [:loaded room :chat])))))
      {:test-host hosted})))

(deftest history-windows-use-the-pinned-room-outside-admission
  (let [hosted (atom nil)]
    (with-server
      (fn [post _]
        (let [{:keys [token actor]} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
              write! #(operations/invoke! @hosted actor %1 (assoc %2 :command (str (random-uuid))))
              room (get-in (write! :create-room {:title "Windows"}) [:receipt :id])
              say #(get-in (write! :post {:room room :text %}) [:receipt :message])
              a (say "first") b (say "second")
              desk ((:lookup @hosted) room)
              requests {"older" {:room room :before b} "one" {:room room :limit 1}
                        "thread" {:room room :thread a}}
              read! #(post "/observe" token {:rooms [room] :windows requests})
              data #(get-in %1 [:pages %2 :data])
              texts #(mapv :text (:chat %))
              pin journal/read-basis
              reads (atom 0)]
          ;; The latest-page cache may already contain both messages.
          (is (= ["first" "second"] (texts (get-in (read!) [:loaded room]))))
          (with-redefs [journal/read-basis (fn [h] (swap! reads inc) (pin h))]
            (let [result (read!)]
              (is (= 1 @reads))
              (is (= ["first"] (texts (data result "older"))))
              (is (= ["second"] (texts (data result "one"))))
              (is (= a (get-in (data result "thread") [:root :id])))))
          (doseq [[pane request] requests]
            (let [held (atom nil)
                  result (while-paused #'conversation/window
                           (fn [[input args]]
                             (when (= (dissoc request :room) (select-keys args [:before :limit :thread]))
                               (is (nil? (::conversation/latest input)))
                               (reset! held (or (Thread/holdsLock (:fence @hosted))
                                                (Thread/holdsLock (:state desk))))
                               true))
                           read!
                           #(when (false? @held)
                              (is (:receipt (write! :change-message {:room room :message a :text pane})))))]
              (is (false? @held))
              (is (= {:status 200 :error :changed} result))))
          (let [bad (post "/observe" token {:windows {"bad" {:room room :anchor (str (random-uuid))}}})]
            (is (= {:error :invalid} (data bad "bad"))))))
      {:test-host hosted})))

(deftest observations-during-a-post-and-deletion
  (with-server
    (fn [post _]
      (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            command #(post "/command" token (assoc %2 :op %1 :command (str (random-uuid))))
            create #(get-in (command :create-room {:title %}) [:receipt :id])
            a (create "Reading") b (create "Posting")
            say #(get-in (command :post {:room %1 :text %2}) [:receipt :message])
            read! #(post "/observe" token {:rooms [%]})
            text #(mapv :text (get-in % [:loaded a :chat]))
            slow #(while-paused #'conversation/window
                                (fn [[input]] (::conversation/latest input)) (fn [] (read! a)) %)
            encoding #(while-paused #'server/encode
                                    (fn [[_ result]] (get-in result [:loaded a :chat])) (fn [] (read! a)) %)
            first-post (say a "before")]
        (is first-post)
        (let [full (post "/observe" token {:rooms [a] :view-heads {}})
              retained (post "/observe" token {:rooms [a] :view-heads (:view-heads full)})
              restored (observation/restore (observation/remember full) retained)]
          (is (get-in retained [:directory :retain]))
          (is (get-in retained [:loaded a :chat :retain]))
          (doseq [path [[:settings :people] [:loaded a :people] [:loaded a :members]]]
            (is (string? (:retain (get-in retained path))))
            (is (= (get-in full path) (get-in restored path))))
          (is (= (select-keys full [:directory :loaded]) (select-keys restored [:directory :loaded])))
          (is (nil? (:view-heads (read! a))))
          (with-redefs [conversation/capture-window (fn [& _] (throw (ex-info "inactive pane" {})))]
            (is (= {} (:loaded (post "/observe" token {:rooms [] :view-heads (:view-heads full)}))))))
        (is (= ["before"] (text (slow (fn []
                                        (is (say b "independent"))
                                        (is (= "independent" (get-in (read! b) [:loaded b :chat 0 :text]))))))))
        (let [reply (encoding #(is (say a "after")))]
          (is (= ["before"] (text reply)))
          (is (= ["before" "after"] (text (post "/observe" token {:rooms [a] :cursor (:cursor reply)})))))
        (is (= :changed (:error (encoding #(is (:receipt (command :change-message
                                                                  {:room a :message first-post :text "edited"})))))))
        ;; Readers decode the replacement once outside admission. An
        ;; edit can retire their slot even before the first decode starts.
        (let [decoded (atom 0) page @#'conversation/read-page]
          (with-redefs-fn {#'conversation/read-page (fn [& args] (swap! decoded inc) (apply page args))}
            (fn []
              (dotimes [_ 2] (is (= ["edited" "after"] (text (read! a)))))
              (is (= 1 @decoded)))))
        ;; The durable write succeeds, but its acknowledgement is lost before
        ;; the journal projection can update the edit marker.
        (let [append! journal/append! committed? (atom false)
              reply (encoding
                      #(with-redefs [journal/append!
                                     (fn [desk event]
                                       (let [r (append! desk event)]
                                         (when (= :change-message (:op event))
                                           (reset! committed? true)
                                           (throw (ex-info "lost reply" {})))
                                         r))]
                         (command :change-message {:room a :message first-post :delete true})))]
          (is @committed?)
          (is (= :changed (:error reply)))
          (is (nil? (get-in (read! a) [:loaded a :chat]))))))))

(deftest model-inputs-are-not-an-admission
  (let [hosted (atom nil)]
    (with-server
      (fn [post _]
        (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" owner (assoc %2 :op %1 :command (str (random-uuid))))
              invite (command :add-person {:name "Kim" :email "kim@example.invalid"})
              {:keys [actor token]} (post "/join" nil {:invitation (:invitation invite) :password "second member"})
              room (get-in (command :create-room {:title "Preparation"}) [:receipt :id])
              scope {:room room :person actor}
              {:keys [state] :as desk} ((:lookup @hosted) room)
              agent (get-in (command :add-agent {:room room :basis 0 :name "Jan" :handle "jan"
                                                 :persona "reviewer" :policy "manual"}) [:receipt :command])
              ^java.util.concurrent.Semaphore slots (:model-preparations @hosted)
              request {:room room :agent agent :text "What changed?"}
              preview #(post "/command" token (assoc request :op :model-context))
              id (str (random-uuid))
              start #(post "/command" token (assoc request :op :ask-model :command id))
              unlocked? (fn [_] (not (or (Thread/holdsLock (:fence @hosted))
                                         (Thread/holdsLock state))))]
          (is (:receipt (command :add-member scope)))
          (is (:receipt (command :set-agent {:room room :agent agent :basis (:agent-version @state)
                                             :policy "contextual" :route "rehearsal" :ask "room"})))
          (testing "preparation has a bound and a failed read releases its slot"
            (let [n (.drainPermits slots)]
              (try (is (= :busy (:error (start)))) (finally (.release slots n)))
              (with-redefs [discovery/summary (fn [_] (throw (ex-info "Read failed" {})))]
                (is (= :unavailable (:error (start)))))
              (is (= n (.availablePermits slots)))
              (is (nil? (get-in @state [:receipts id])))))
          (testing "an intervening post is included, without blocking publication on the reader"
            (let [posted (atom nil)
                  reply (while-paused #'conversation/reading unlocked? preview
                          #(reset! posted (get-in (command :post {:room room :text "New evidence"}) [:receipt :message])))]
              (is (some? @posted))
              (is (some #{@posted} (get-in reply [:context :shared-ids])))
              (is (= (:context reply) (:context (preview))))))
          (testing "a Memory that changes during preparation is read again at admission"
            (let [rooms (:directory (post "/observe" owner {:rooms [room]}))
                  {:keys [id generation]} (some #(when (= room (:id %)) (first (:memories %))) rooms)
                  before (:context (preview))
                  reply (while-paused #'discovery/summary unlocked? preview
                          #(is (:receipt (command :create-book {:room room :memory id :generation generation
                                                               :title "Accounts" :currency "CAD"}))))]
              (is (not= (:digest before) (get-in reply [:context :digest])))
              (is (= (:context (preview)) (:context reply)))))
          (testing "revoking and regranting access cannot revive a request or debit the owner"
            (let [held (atom 0) hold credit/hold!]
              (with-redefs [credit/hold! (fn [& args] (swap! held inc) (apply hold args))]
                (let [reply (while-paused #'discovery/summary unlocked? start
                              #(do (is (:receipt (command :remove-member scope)))
                                   (is (:receipt (command :add-member scope)))))]
                  (is (= :stale (:error reply)))))
              (is (zero? @held))
              (is (nil? (get-in @state [:receipts id])))
              (is (nil? @(get-in desk [:models :active])))))
          ;; Exercise logout before starting any worker. A worker can read
          ;; the same conversation, and a busy desk skips preparation.
          (testing "session loss during preparation also prevents launch"
            (let [session (:token (post "/login" nil {:email "kim@example.invalid" :password "second member"}))
                  id (str (random-uuid))
                  send! #(post "/command" session (assoc request :op :ask-model :command id))
                  reply (while-paused #'conversation/reading unlocked? send!
                          #(is (= 200 (:status (post "/logout" session {})))))]
              (is (= 401 (:status reply)))
              (is (nil? (get-in @state [:receipts id])))))
          (testing "another request can win the same command while the first one reads"
            (let [second-reply (atom nil)
                  launch @#'turn/launch!
                  launches (atom [])
                  reply (with-redefs [turn/launch! (fn [h row]
                                                     (swap! launches conj (contains? h :model-inputs))
                                                     (launch h row))]
                          (while-paused #'conversation/reading unlocked? start
                            #(reset! second-reply (start))))]
              (is (some? (get-in reply [:receipt :run])))
              (is (= (:receipt @second-reply) (:receipt reply)))
              (is (= [false] @launches) "one launch, retaining no prepared snapshots")))))
      {:test-host hosted :credit 10000000 :allowance 10000000})))

(deftest withdrawal-while-a-plain-post-commits
  (let [hosted (atom nil)]
    (with-server
      (fn [post _]
        (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" owner (assoc %2 :op %1 :command (str (random-uuid))))
              invite (command :add-person {:name "Kim" :email "kim@example.invalid"})
              {:keys [actor token]} (post "/join" nil {:invitation (:invitation invite) :password "second member"})
              room (get-in (command :create-room {:title "In flight"}) [:receipt :id])
              scope {:room room :person actor}
              desk ((:lookup @hosted) room)
              ^java.util.concurrent.Semaphore slots (:post-slots desk)
              available (.availablePermits slots)
              cmd {:op :post :room room :command (str (random-uuid)) :text "Already admitted"}
              send! #(post "/command" token %)
              texts #(mapv :text (get-in (post "/observe" owner {:rooms [room]}) [:loaded room :chat]))
              entered (promise) resume (promise)
              append persist/persist-tx-result!]
          (is (:receipt (command :add-member scope)))
          (with-redefs-fn
            {#'persist/persist-tx-result!
             (fn [conn tx & ctx]
               (when (and (identical? (:conn desk) conn) (deliver entered true))
                 (is (true? (deref resume 30000 false))))
               (apply append conn tx ctx))}
            (fn []
              (let [poster (future (send! cmd))]
                (try
                  (is (true? (deref entered 10000 false)))
                  (is (= (dec available) (.availablePermits slots)))
                  ;; Reusing a command cannot race the first write, claim
                  ;; success for different text, or dispatch a speaker.
                  (is (= :unavailable (:error (send! cmd))))
                  (is (= :unavailable (:error (send! (assoc cmd :text "@guide help")))))
                  (is (= :unavailable (:error (send! (assoc (dissoc cmd :text) :op :receipt)))))
                  (is (empty? (texts)))
                  (is (:receipt (command :remove-member scope)))
                  (is (= :denied (:error (send! cmd))))
                  (is (not (realized? poster)))
                  (finally (deliver resume true)))
                (is (= :changed (:error (deref poster 10000 nil)))))))
          (is (= available (.availablePermits slots)))
          (is (= [(:text cmd)] (texts)))
          (is (= :denied (:error (send! cmd))))
          (is (:receipt (command :add-member scope)))
          (is (:receipt (send! cmd)))
          (is (= :conflict (:error (send! (assoc cmd :text "@guide help")))))
          (is (= [(:text cmd)] (texts)))
          (let [next-post (assoc cmd :command (str (random-uuid)) :text "Retry after failure")]
            (with-redefs [persist/persist-tx-result!
                          (fn [conn tx & ctx]
                            (if (identical? (:conn desk) conn) false (apply append conn tx ctx)))]
              (is (= :unavailable (:error (send! next-post)))))
            (is (= available (.availablePermits slots)))
            (is (= [(:text cmd)] (texts)))
            (is (:receipt (send! next-post)))
            (is (= [(:text cmd) (:text next-post)] (texts))))))
      {:test-host hosted})))

(deftest one-organization-value-per-stage
  (with-server
    (fn [post _]
      (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            room (get-in (post "/command" token {:op :create-room :title "One value"
                                                 :command (str (random-uuid))}) [:receipt :id])
            observe reader/observe!
            reads (atom [])
            reply (with-redefs [reader/observe!
                                (fn [{:keys [organization lookup fence] :as host} & args]
                                  (let [counted (reify clojure.lang.IDeref
                                                  (deref [_]
                                                    (swap! reads conj (Thread/holdsLock fence))
                                                    @organization))]
                                    (apply observe (assoc host :organization counted
                                                         :lookup #(some-> (lookup %) (assoc :organization counted)))
                                           args)))]
                    (post "/observe" token {:rooms [room]}))]
        (is (get-in reply [:loaded room]))
        ;; Directory preparation, capture, then a fresh read at handoff.
        (is (= [false true true] @reads))))))

(deftest observing-while-access-changes
  (with-server
    (fn [post _]
      (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            command #(post "/command" owner (assoc %2 :op %1 :command (str (random-uuid))))
            invite (command :add-person {:name "Kim" :email "kim@example.invalid"})
            {:keys [actor token]} (post "/join" nil {:invitation (:invitation invite) :password "second member"})
            room (get-in (command :create-room {:title "Private after removal"}) [:receipt :id])
            scope {:room room :person actor}
            observe #(post "/observe" token {:rooms [room]})
            during #(while-paused #'operations/prepare-directory
                                  (fn [[host who]] (and (= who actor) (not (Thread/holdsLock (:fence host)))))
                                  observe %)]
        (is (:receipt (command :add-member scope)))
        ;; An admin fills the common slot first. The other session must
        ;; receive only the public directory and its own settings.
        (let [admin (:settings (post "/observe" owner {:rooms [room]}))
              reply (observe)
              member (:settings reply)]
          (is (get-in reply [:loaded room]))
          (is (seq (get-in admin [:organization :people])))
          (is (nil? (:organization member)))
          (is (= actor (get-in member [:personal :id])))
          (is (= (:people admin) (:people member)))
          (is (some #(= actor (:id %)) (:people member)))
          (is (every? #(= #{:id :name :handle} (set (keys %))) (:people member))))
        (let [initial (post "/observe" token {:rooms [room] :view-heads {}})
              reply (while-paused #'server/encode
                                  (fn [[_ result]] (get-in result [:loaded room]))
                                  #(post "/observe" token {:rooms [room] :view-heads (:view-heads initial)})
                                  #(do (is (:receipt (command :remove-member scope)))
                                       (is (:receipt (command :add-member scope)))))
              fresh (post "/observe" token {:rooms [room] :view-heads (:view-heads initial)})]
          (is (= :changed (:error reply)))
          (is (vector? (:directory fresh)))
          (is (vector? (get-in fresh [:settings :people])))
          (is (vector? (get-in fresh [:loaded room :members])))
          (is (contains? (get-in fresh [:loaded room :people]) actor))
          (is (vector? (get-in fresh [:loaded room :chat]))))
        ;; A captured page cannot be sent to a member removed and re-added
        ;; while the page is being rendered, even if its text is unchanged.
        (let [reply (while-paused #'conversation/window (constantly true) observe
                                  #(do (is (:receipt (command :remove-member scope)))
                                       (is (:receipt (command :add-member scope)))))]
          (is (= :changed (:error reply)))
          (is (nil? (:loaded reply))))
        ;; Superseded directory preparation must start over outside admission.
        (let [prepare operations/prepare-directory
              held (atom [])
              r (with-redefs [operations/prepare-directory
                              (fn [host who]
                                (when (= actor who) (swap! held conj (Thread/holdsLock (:fence host))))
                                (prepare host who))]
                  (during #(is (:receipt (command :remove-member scope)))))]
          (is (<= 2 (count @held)))
          (is (not-any? true? @held))
          (is (= 200 (:status r)))
          (is (nil? (get-in r [:loaded room])))
          (is (not (str/includes? (pr-str r) "Private after removal"))))
        (is (= 401 (:status (during #(is (= 200 (:status (post "/logout" token {}))))))))))))

(deftest book-titles-follow-room-access
  (with-server
    (fn [post _]
      (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            command #(post "/command" owner (assoc %2 :op %1 :command (str (random-uuid))))
            invite (command :add-person {:name "Kim" :email "kim@example.invalid"})
            {:keys [actor token]} (post "/join" nil {:invitation (:invitation invite) :password "second member"})
            room (get-in (command :create-room {:title "Finance"}) [:receipt :id])
            scope {:room room :person actor}
            observe #(post "/observe" token {:rooms [room] :view-heads {}})
            attached #(some (fn [r] (when (= room (:id r)) (first (:memories r)))) (:directory %))]
        (is (:receipt (command :add-member scope)))
        (let [{:keys [id generation book]} (attached (observe))]
          (is (nil? book))
          (is (:receipt (command :create-book {:room room :memory id :generation generation
                                               :title "Private accounts" :currency "CAD"})))
          (is (= "Private accounts" (:book (attached (observe)))))
          ;; Hold a title read outside admission. Removal must make progress,
          ;; and the prepared directory must then be discarded.
          (let [reply (while-paused #'books/title (fn [[conn]] (files/connection-for? conn id))
                                    observe #(is (:receipt (command :remove-member scope))))]
            (is (= 200 (:status reply)))
            (is (nil? (attached reply)))
            (is (not (str/includes? (pr-str reply) "Private accounts")))))))))

(deftest bounded-observation
  (let [waiting (promise) queued (promise)
        readers (proxy [java.util.concurrent.Semaphore] [1 true]
                  (tryAcquire [timeout unit]
                    (when (zero? (.availablePermits this)) (deliver waiting true))
                    (proxy-super tryAcquire timeout unit)))
        slots (java.util.concurrent.Semaphore. 2)
        refused (atom 0)]
    (with-server
      (fn [post _]
        (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              room (get-in (post "/command" token {:op :create-room :title "Live" :command (str (random-uuid))})
                           [:receipt :id])
              poll #(post "/observe" token {:rooms [room] :view-heads {}})]
          (is (= 400 (:status (post "/observe" token {:rooms (vec (repeat 4 room))}))))
          (let [reply (while-paused
                        #'server/encode (fn [[_ result]] (:view-heads result)) poll
                        (fn []
                          (is (zero? (.availablePermits readers)))
                          (deliver queued (future (poll)))
                          (is (= true (deref waiting 10000 :timeout)))
                          (when (realized? waiting)
                            (is (= 503 (:status (poll)))))
                          (is (:receipt (post "/command" token {:op :post :room room :text "Still writing"
                                                                :command (str (random-uuid))})))))]
            (is (= 200 (:status reply))))
          (when (realized? queued)
            (is (= "Still writing" (get-in (deref @queued 10000 nil) [:loaded room :chat 0 :text]))))
          (let [encode @#'server/encode]
            (with-redefs [server/encode (fn [exchange result]
                                         (if (:view-heads result)
                                           (throw (ex-info "Encoding failed" {}))
                                           (encode exchange result)))]
              (is (= 500 (:status (poll))))))
          (is (= 200 (:status (poll))))
          (is (= 1 @refused))
          (is (= 1 (.availablePermits readers)))
          (is (= 2 (.availablePermits slots)))))
      {:observation-pool {:readers readers :observers slots :refused refused}})))

(deftest health-and-measurements
  (with-server
    (fn [_ port]
      (testing "anybody may ask whether it works, under any name"
        (is (= [200 "live\n"] (look! port "/health/live")))
        (is (= [200 "ready\n"] (look! port "/health/ready"))))
      (testing "other paths still need the right name"
        (is (= 403 (first (look! port "/")))))
      (testing "measurements need the token"
        (is (= [401 ""] (look! port "/prometheus")))
        (is (= [401 ""] (look! port "/prometheus" (str measuring-token "m")))))
      (let [[status text] (look! port "/prometheus" measuring-token)]
        (is (= 200 status))
        (doseq [name ["simmis_disk_free_bytes" "simmis_sessions" "jvm_memory_used_bytes" "datahike_connections"]]
          (is (str/includes? text (str "\n" name)) name))
        (is (not (re-find #"(?i)\bada\b|correct horse" text)) "no names, though an id may have these letters"))))
  (testing "without a token there are no measurements"
    (is (= [404 ""] ((health/service "." {} nil) "/prometheus" "Bearer ")))))

(deftest warnings-are-counted-by-kind
  (let [written (atom []) before trove/*log-fn*
        text #(second ((health/service "." {:sessions (atom {}) :streams (atom {})} measuring-token) "/prometheus" (str "Bearer " measuring-token)))]
    (try
      (trove/set-log-fn! (fn [_ _ level id _] (swap! written conj [level id])))
      (let [end! (health/measure!)]
        (log/info ::quiet "Nothing") (log/warn ::odd "Ada wrote this" {:by "Ada"}) (log/error ::odd "Ada again")
        (end!))
      (log/error ::odd "After the end")
      (is (= [[:info ::quiet] [:warn ::odd] [:error ::odd] [:error ::odd]] @written) "all is still written")
      (is (= ["simmis_log_total{kind=\"is.simm.desktop.server-test/odd\",level=\"error\"} 1"
              "simmis_log_total{kind=\"is.simm.desktop.server-test/odd\",level=\"warn\"} 1"]
             (re-seq #"(?m)^simmis_log_total.*server-test.*$" (text))))
      (finally (trove/set-log-fn! before)))))

(deftest store-measurements-are-grouped-before-export
  (let [end! (health/measure!)
        service (health/service "." {:sessions (atom {}) :streams (atom {})} measuring-token)
        samples #(second (service "/prometheus" (str "Bearer " measuring-token)))
        pattern #"(?m)^konserve_operation_seconds_count\{backend=\"trial\",level=\"api\",op=\"get\",store_id=\"all\"\} (\d+)"
        total #(or (some-> (re-find pattern (samples)) second parse-long) 0)
        before (total)
        ids (repeatedly 20 random-uuid)]
    (try
      (doseq [id ids]
        (store-metrics/report! @store-metrics/sinks {::store-metrics/backend :trial ::store-metrics/store-id id}
                               :get :api (System/nanoTime) nil))
      (is (= (+ before 20) (total)))
      (let [text (samples)]
        (is (not-any? #(str/includes? text (str %)) ids)))
      (finally (end!)))))

(defn- instance-memory [group]
  (let [metrics (into {} (map (juxt :name :value)) (#'health/cgroup-samples :instance group))]
    [(:simmis_memory_used_bytes metrics) (:simmis_memory_limit_bytes metrics)]))

(deftest instance-and-machine-pressure
  (let [pool (.toFile (java.nio.file.Files/createTempDirectory "pool" (make-array java.nio.file.attribute.FileAttribute 0)))
        options {:sessions (atom {}) :streams (atom {}) :machine-group pool
                 :pool-stats (constantly {:slots 4 :occupied 2 :refusals 3})
                 :observation-stats (constantly {:active 5 :queued 3 :occupied 9 :refused 2})
                 :dispatch-stats (constantly {:queued 3 :oldest 1.25 :started 12 :delay 2.5})}
        scrape (fn [host] (second ((health/service "." host "test") "/prometheus" "Bearer test")))]
    (try
      (doseq [[file content] {"cpu.stat" "usage_usec 1500000\nthrottled_usec 1000\n"
                              "memory.events" "high 4\nmax 8\noom_kill 1\nprivate 55\n"
                              "memory.stat" "inactive_file 400\n" "memory.max" "800"
                              "memory.current" "700" "cpu.max" "50000 100000"}]
        (spit (io/file pool file) content))
      (is (= [300 800] (instance-memory pool)))
      (let [body (scrape options)]
        (doseq [line ["simmis_pool_slots 4" "simmis_pool_occupied 2" "simmis_pool_refusals_total 3"
                      "simmis_pool_memory_used_bytes 300" "simmis_pool_memory_limit_bytes 800"
                      "simmis_observations_rendering 5" "simmis_observations_queued 3"
                      "simmis_observations_occupied 9" "simmis_observations_refused_total 2"
                      "simmis_dispatch_queued 3" "simmis_dispatch_oldest_seconds 1.25"
                      "simmis_dispatch_started_total 12" "simmis_dispatch_wait_seconds_total 2.5"
                      "simmis_cpu_limit_cores{scope=\"pool\"} 0.5"
                      "simmis_cpu_seconds_total{scope=\"pool\"} 1.5"
                      "simmis_cpu_throttled_seconds_total{scope=\"pool\"} 0.001"
                      "simmis_memory_events_total{event=\"oom_kill\",scope=\"pool\"} 1"]]
          (is (str/includes? body (str line "\n")) line))
        (is (not (str/includes? body "event=\"private\""))))
      (spit (io/file pool "memory.max") "max")
      (is (= [nil nil] (instance-memory pool)))
      (spit (io/file pool "cpu.max") "max 100000")
      (let [body (scrape (dissoc options :pool-stats :dispatch-stats))]
        (is (not (re-find #"simmis_(dispatch_|pool_slots|pool_memory_limit|cpu_limit_cores\{scope=\"pool)" body))))
      (finally (run! io/delete-file (reverse (file-seq pool)))))))

(deftest outstanding-work-has-bounded-labels
  (let [now (System/currentTimeMillis)
        models {:active (atom {:run "private" :phase :execute :since-ns (System/nanoTime)})
                :blocked? (atom false) :recovery-since (atom nil)}
        state (atom {:turns {"private" {:requests ["ask"] :ended (- now 9000)}}
                     :requests {"ask" {:status :open}}})
        desk {:state state :models models}
        sample #(let [rows (#'health/samples "." {:sessions (atom {}) :streams (atom {})
                                                 :desks (constantly {"room" desk})})]
                   (into {} (for [{:keys [name labels value]} rows] [[name (:phase labels)] value])))]
    (is (zero? (get (sample) [:simmis_work "answer"])))
    (swap! state turn/fold {:op :model-published :run "private"})
    (is (= 1 (get (sample) [:simmis_work "answer"])))
    (is (<= 9 (get (sample) [:simmis_work_oldest_seconds "answer"])))
    (swap! state requests/project {:op :answer-request :request "ask" :outcome {:status :done}})
    (is (zero? (get (sample) [:simmis_work "answer"])))
    (#'turn/phase! desk "other" :publish)
    (is (= 1 (get (sample) [:simmis_work "execute"])))
    (doseq [phase [:provider :tool :checkpoint]]
      (#'turn/stage! desk "private" phase nil)
      (is (= 1 (get (sample) [:simmis_work (name phase)])))
      (#'turn/stage! desk "private" phase 4500000)
      (is (= 1 (get (sample) [:simmis_work "execute"]))))
    (let [service (health/service "." {:sessions (atom {}) :streams (atom {})} "test")
          body (second (service "/prometheus" "Bearer test"))]
      (doseq [stage ["provider" "tool" "checkpoint"]]
        (is (str/includes? body (str "simmis_run_stage_seconds_count{stage=\"" stage "\"} ")))))
    (doseq [phase [:restore :handover :record :publish :settle :evaluate]]
      (#'turn/phase! desk "private" phase)
      (is (= 1 (get (sample) [:simmis_work (name phase)]))))
    (#'turn/block! models)
    (is (= 1 (get (sample) [:simmis_work "recovery"])))))

(deftest model-progress-is-sampled-without-room-labels
  (let [active (atom {:run "test" :progress-ns (- (System/nanoTime) 3000000000) :waiting-for-helpers? true})
        blocked (atom true)
        desks (constantly {"private" {:models {:active active :blocked? (atom false)}}
                           "other" {:models {:active (atom nil) :blocked? blocked}}})
        service (health/service "." {:sessions (atom {}) :streams (atom {}) :desks desks} measuring-token)
        samples #(second (service "/prometheus" (str "Bearer " measuring-token)))]
    (let [text (samples)]
      (is (re-find #"(?m)^simmis_runs_active 1$" text))
      (is (re-find #"(?m)^simmis_runs_waiting_for_helpers 1$" text))
      (is (re-find #"(?m)^simmis_rooms_blocked 1$" text))
      (is (<= 3 (parse-double (second (re-find #"simmis_run_silence_seconds ([0-9.]+)" text))))))
    (let [host {:models {:active active} :notify! (fn [])}
          old (:progress-ns @active)]
      (#'turn/waiting! host "test" true)
      (#'turn/preview! host "previous" 1 "late")
      (is (= old (:progress-ns @active)))
      (#'turn/waiting! host "test" false)
      (is (< old (:progress-ns @active)))
      (is (re-find #"(?m)^simmis_runs_waiting_for_helpers 0$" (samples)))
      (let [before (:progress-ns @active)]
        (#'turn/preview! host "test" 1 "new text")
        (is (< before (:progress-ns @active)))))
    (reset! blocked false)
    (reset! active nil)
    (is (= 4 (count (re-seq #"(?m)^simmis_(?:rooms_blocked|runs_active|runs_waiting_for_helpers|run_silence_seconds) 0$" (samples)))))))

(deftest the-limit-of-memory-is-found
  (when (.exists (io/file "/sys/fs/cgroup/cgroup.controllers"))
    (is (= (io/file "/sys/fs/cgroup") (last (#'health/groups))))
    (let [group (#'health/instance-group)
          [used limit] (instance-memory group)]
      (is (= (#'health/amount group "memory.max") limit))
      (if limit
        (is (<= 0 used limit))
        (is (nil? used))))))

(deftest a-server-that-cannot-write-is-not-ready
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read}]
    (d/create-database config)
    (let [conn (d/connect config)]
      (try
        (is (health/ready? "."))
        (clojure.core.async/close! (:transaction-queue (:writer @(:wrapped-atom conn))))
        (is (not (health/ready? ".")))
        (finally (d/release conn) (d/delete-database config))))
    (is (health/ready? "."))))

(deftest large-files-and-tickets
  (with-server
    (fn [post port]
      (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            home (some #(when (:personal? %) %) (:directory (post "/observe" token {})))
            {:keys [id generation]} (first (:memories home))
            scope {:room (:id home) :memory id :generation generation}
            raw (byte-array (* 5 1024 1024) (byte 7))
            save! (fn [token path raw]
                    (post "/command" token
                          (merge scope {:op :save-file :command (str (random-uuid)) :path path
                                        :basis (:revision (post "/command" token (merge scope {:op :files :folder "/"})))
                                        :base64 (.encodeToString (java.util.Base64/getEncoder) raw)})))
            fetch (fn [ticket]
                    (let [reply (.send ^HttpClient @client
                                       (.build (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/file/" ticket))))
                                       (HttpResponse$BodyHandlers/ofByteArray))]
                      [(.statusCode reply) (.body reply)]))
            file (assoc scope :path "Scan.pdf")
            ticket! (fn [token file] (let [t (str (random-uuid))] [t (:status (post "/ticket" token {:ticket t :file file}))]))]
        (is (= 400 (:status (save! nil "Scan.pdf" raw))) "a stranger cannot send much")
        (is (:receipt (save! token "Scan.pdf" raw)))
        (is (= :limit (:error (save! token "Scan.docx" raw))) "Office files are unpacked, so they stay smaller")
        (testing "a ticket fetches one file once"
          (let [[t status] (ticket! token file) [code body] (fetch t)]
            (is (= [200 200] [status code]))
            (is (java.util.Arrays/equals ^bytes raw ^bytes body))
            (is (= 404 (first (fetch t))))))
        (is (= 404 (first (fetch (str (random-uuid))))))
        (is (= 401 (second (ticket! nil file))))
        (is (= 404 (first (fetch (first (ticket! token (assoc file :memory (str (random-uuid)))))))) "it grants nothing the person lacks")
        (testing "what is too large for the history goes beside it, and is played in parts"
          (let [video (byte-array (* 17 1024 1024)) _ (.nextBytes (java.util.Random. 1) video)
                size (alength video)
                head #(:revision (post "/command" token (merge scope {:op :files :folder "/"})))
                cmd (fn [path] (merge scope {:op :save-file :command (str (random-uuid)) :path path :basis (head) :create-only true}))
                ask (fn [token cmd size] (let [t (str (random-uuid))] [t (post "/ticket" token {:ticket t :upload cmd :size size})]))
                send! (fn [ticket ^bytes body]
                        (let [reply (.send ^HttpClient @client
                                           (.build (.POST (.header (.header (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/upload/" ticket)))
                                                                            "Origin" (str "http://127.0.0.1:" port))
                                                                   "Content-Type" "application/octet-stream")
                                                          (HttpRequest$BodyPublishers/ofByteArray body)))
                                           (HttpResponse$BodyHandlers/ofString))]
                          [(.statusCode reply) (edn/read-string (.body reply))]))
                get! (fn [path & [part]]
                       (let [reply (.send ^HttpClient @client
                                          (.build (cond-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path))) part (.header "Range" (str "bytes=" part))))
                                          (HttpResponse$BodyHandlers/ofByteArray))]
                         {:status (.statusCode reply) :body (.body reply) :header #(.orElse (.firstValue (.headers reply) %) nil)}))
                watch (assoc scope :path "Calls/Team.webm")
                play! (fn [token] (let [t (str (random-uuid))] (post "/ticket" token {:ticket t :file watch :play true}) (str "/play/" t)))]
            (is (= :limit (:error (second (ask token (cmd "Huge.webm") (* 3 1024 1024 1024))))) "refused before it is sent")
            (is (= :stale (:error (second (ask token (assoc (dissoc (cmd "Old.webm") :create-only) :basis (str (random-uuid))) 5)))))
            (is (= 401 (:status (second (ask nil (cmd "Calls/Team.webm") size)))))
            (is (:error (second (ask token (assoc (cmd "Calls/Team.webm") :memory (str (random-uuid))) size))))
            (let [[t] (ask token (cmd "Calls/Team.webm") size)]
              (is (= 400 (first (send! t (byte-array 5)))) "of the size that was asked for"))
            (let [command (cmd "Calls/Team.webm") [t] (ask token command size)
                  _ (is (:receipt (save! token "Meanwhile.pdf" (byte-array 9))))
                  [status reply] (send! t video)]
              (is (= [200 "Calls/Team.webm"] [status (get-in reply [:receipt :path])]) (str "onto what was saved meanwhile " (:error reply)))
              (let [again (fn [command raw] (second (send! (first (ask token command (alength ^bytes raw))) raw)))
                    other (doto (aclone video) (aset 7 (byte (if (= 1 (aget video 7)) 2 1))))]
                (is (= (:receipt reply) (:receipt (again command video))) "sent again, it is the first result")
                (is (= :conflict (:error (again (assoc command :path "Other.webm") video))) "for this file only")
                (is (= :conflict (:error (again command other))) "also of the same size"))
            (is (= :limit (:error (second (ask token (cmd "Huge.xlsx") size)))) "Office files are read")
            (testing "who signs out meanwhile saves nothing"
              (let [other (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                    [t] (ask other (cmd "Late.webm") size) stored large/put!]
                (with-redefs [large/put! (fn [& args] (post "/logout" other {}) (apply stored args))]
                  (is (= :denied (:error (second (send! t video))))))))
              (is (= 404 (first (send! t (byte-array 5))))))
            (testing "what an admin decides about erasing is answered with a receipt"
              (let [command (cmd "Gone.webm") [t] (ask token command 9) _ (send! t (byte-array 9 (byte 3)))
                    asked (post "/command" token (merge scope {:op :ask-erasure :command (str (random-uuid)) :path "Gone.webm" :revision (head)}))
                    decide #(post "/command" token {:op :decide-erasure :command (str (random-uuid)) :erasure (get-in asked [:receipt :id]) :decision %})]
                (is (= ["refused" :decided] [(get-in (decide "refused") [:receipt :decision]) (:error (decide "approved"))]))))
            (is (= [{:path "Calls/Team.webm" :size size}] (:files (post "/command" token (merge scope {:op :files :folder "Calls"})))))
            (is (= {:binary true :size size} (select-keys (:document (post "/command" token (assoc watch :op :files))) [:binary :size :state])))
            (let [address (play! token)]
              (let [{:keys [status body header]} (get! address "10-19")]
                (is (= [206 "video/webm" (str "bytes 10-19/" size)] [status (header "content-type") (header "content-range")]))
                (is (java.util.Arrays/equals (java.util.Arrays/copyOfRange video 10 20) ^bytes body)))
              (is (java.util.Arrays/equals video ^bytes (:body (get! address))) "as often as the player asks")
              (is (= 404 (:status (get! (str/replace address "/play/" "/file/")))))
              (let [[t] (ticket! token watch) {:keys [status body header]} (get! (str "/file/" t))]
                (is (= [200 "attachment"] [status (header "content-disposition")]))
                (is (java.util.Arrays/equals video ^bytes body))
                (is (= 404 (:status (get! (str "/file/" t))))))
              (is (:receipt (post "/command" token (merge scope {:op :arrange-files :kind "hide" :command (str (random-uuid)) :basis (head) :files [{:path "Calls/Team.webm"}]}))))
              (is (= 404 (:status (get! address))) "hidden while it plays"))))
        (let [[t] (ticket! token file)]
          (post "/logout" token {})
          (is (= 404 (first (fetch t))) "it ends with the session"))))))

(deftest people-over-http
  (with-server
    (fn [post _]
      (let [login #(post "/login" nil {:email %1 :password %2})
            command (fn [token op args] (post "/command" token (merge {:op op :command (str (random-uuid))} args)))
            ada (login "ada@example.invalid " "correct horse")
            home #(some (fn [r] (when (:personal? r) (:id r))) (:directory (post "/observe" % {})))]
        (testing "signing in"
          (is (= ["Ada" 200] ((juxt :name :status) ada)))
          (is (= [:login 401] ((juxt :error :status) (login "ada@example.invalid" "wrong horse!"))))
          (is (= [:login 401] ((juxt :error :status) (login "nobody@example.invalid" "wrong horse!"))))
          (is (= 401 (:status (login "other@example.invalid" "second admin"))) "only an empty instance takes a first admin")
          (is (= 401 (:status (login nil nil))))
          (is (= 401 (:status (post "/observe" nil {}))))
          (is (= 401 (:status (post "/command" "forged" {:op :rooms}))))
          (is (= 403 (:status (post "/login" nil {} "https://elsewhere.invalid")))))
        (let [invite (command (:token ada) :add-person {:name "Kim" :email "kim@example.invalid"})
              secret (:invitation invite)
              kim-id (get-in invite [:receipt :id])
              join #(post "/join" nil {:invitation %1 :password %2})]
          (testing "an invitation works once, for whoever holds it"
            (is (= [:login 401] ((juxt :error :status) (login "kim@example.invalid" ""))))
            (is (= [:password 400] ((juxt :error :status) (join secret "short"))))
            (is (= [:invitation 401] ((juxt :error :status) (join "guess" "long enough password"))))
            (let [kim (join secret "long enough password")]
              (is (= ["Kim" kim-id 200] ((juxt :name :actor :status) kim)))
              (is (= :invitation (:error (join secret "another password"))))
              (is (= :joined (:error (command (:token ada) :invite {:person kim-id}))))
              (testing "each sees only their own room, whatever they ask for"
                (let [[a k] (map (comp home :token) [ada kim])]
                  (is (and a k (not= a k)))
                  (doseq [[who other] [[ada k] [kim a]]]
                    (is (= :denied (:error (command (:token who) :post {:room other :text "Hello"}))))
                    (is (nil? (get-in (post "/observe" (:token who) {:rooms [other]}) [:loaded other]))))))
              (testing "only admins see accounts"
                (is (re-find #"kim@example" (pr-str (:settings (post "/observe" (:token ada) {})))))
                (is (not (re-find #"@example" (pr-str (:settings (post "/observe" (:token kim) {})))))))
              (testing "changing a password ends the other sessions"
                (let [second-kim (login "kim@example.invalid" "long enough password")
                      change #(post "/password" (:token kim) {:current %1 :password %2})]
                  (is (= :login (:error (change "not this one" "a brand new password"))))
                  (is (= :password (:error (change "long enough password" "short"))))
                  (is (= 200 (:status (post "/observe" (:token second-kim) {}))))
                  (is (:changed (change "long enough password" "a brand new password")))
                  (is (= 401 (:status (post "/observe" (:token second-kim) {}))))
                  (is (= 200 (:status (post "/observe" (:token kim) {}))))
                  (is (= 401 (:status (login "kim@example.invalid" "long enough password"))))))
              (testing "suspension ends the session at once, and restoring does not revive it"
                ;; Restoring the account cannot revive a packet already
                ;; encoded for the suspended session.
                (let [reply (while-paused #'server/encode
                                          (fn [[_ result]] (seq (:directory result)))
                                          #(post "/observe" (:token kim) {})
                                          #(doseq [status ["suspended" "active"]]
                                             (is (:receipt (command (:token ada) :set-status
                                                                    {:person kim-id :status status})))))]
                  (is (= 401 (:status reply)))
                  (is (nil? (:directory reply))))
                (is (:receipt (command (:token ada) :set-status {:person kim-id :status "suspended"})))
                (is (= 401 (:status (post "/observe" (:token kim) {}))))
                (is (= 401 (:status (login "kim@example.invalid" "a brand new password"))))
                (is (:receipt (command (:token ada) :set-status {:person kim-id :status "active"})))
                (is (= 401 (:status (post "/observe" (:token kim) {}))))
                (is (= 200 (:status (login "kim@example.invalid" "a brand new password")))))
              (testing "signing out"
                (is (= 200 (:status (post "/logout" (:token ada) {}))))
                (is (= 401 (:status (post "/observe" (:token ada) {}))))))))))))

(deftest a-forgotten-password
  (let [sent (java.util.concurrent.LinkedBlockingQueue.) running (atom nil)
        arrives #(.poll sent 10 java.util.concurrent.TimeUnit/SECONDS)
        link #(second (re-find #"/#reset=([A-Za-z0-9_-]+)\n" (:text %)))]
    (with-server
      (fn [post port]
        (let [login #(post "/login" nil {:email %1 :password %2})
              forgot #(post "/forgot" nil {:email %})
              reset #(post "/reset" nil {:reset %1 :password %2})
              command (fn [token op args] (post "/command" token (merge {:op op :command (str (random-uuid))} args)))
              ada (login "ada@example.invalid" "correct horse")
              {:keys [invitation receipt]} (command (:token ada) :add-person {:name "Kim" :email "kim@example.invalid"})]
          (testing "the reply is the same whether or not somebody has such an account"
            (is (= (forgot "nobody@example.invalid") (forgot "kim@example.invalid") (forgot " Ada@example.invalid ")))
            (is (= {:to :mail :status 200} (forgot "ada@example.invalid")))
            (is (= 400 (:status (forgot nil)))))
          (let [[one two] [(arrives) (arrives)]]
            (testing "only who has a password gets a link, at their own address"
              (is (= ["ada@example.invalid" "ada@example.invalid"] (map :to [one two])))
              (is (str/includes? (:text one) (str "http://127.0.0.1:" port "/#reset=")))
              (is (not= (link one) (link two)))
              (is (not (str/includes? (pr-str (d/datoms @(:organization @running) :eavt)) (link one)))))
            (testing "nothing changes until a link is used"
              (is (= 200 (:status (post "/observe" (:token ada) {}))))
              (is (= [:password 400] ((juxt :error :status) (reset (link one) "short"))))
              (is (= [:link 401] ((juxt :error :status) (reset "guess" "a brand new password")))))
            (testing "a link sets the password once, signs in, and ends every other session and link"
              (let [again (reset (link one) "a brand new password")]
                (is (= ["Ada" 200] ((juxt :name :status) again)))
                (is (= 200 (:status (post "/observe" (:token again) {}))))
                (is (= 401 (:status (post "/observe" (:token ada) {}))))
                (is (= 401 (:status (login "ada@example.invalid" "correct horse"))))
                (is (= :link (:error (reset (link one) "one more password"))))
                (is (= :link (:error (reset (link two) "one more password"))))
                (is (str/includes? (:subject (arrives)) "was changed"))
                (testing "an admin can have a link sent, but does not see it"
                  (let [send! (fn [token] (post "/reset-link" token {:person (:id receipt)}))
                        kim (:token (post "/join" nil {:invitation invitation :password "long enough password"}))
                        reply (send! (:token again)) mail (arrives)]
                    (is (= {:person (:id receipt) :to :mail :status 200} reply))
                    (is (= "kim@example.invalid" (:to mail)))
                    (is (str/includes? (:text mail) "Ada asked Simmis"))
                    (is (= :denied (:error (send! kim))))
                    (is (= 401 (:status (send! nil))))
                    (testing "and a suspended person cannot use one"
                      (is (:receipt (command (:token again) :set-status {:person (:id receipt) :status "suspended"})))
                      (is (= :link (:error (reset (link mail) "a brand new password"))))
                      (is (= :limit (:error (send! (:token again)))))))))))
          (testing "one address can ask for it only so often"
            (is (= 429 (:status (last (repeatedly 11 #(forgot "ada@example.invalid"))))))
            (is (= 5 (count (take-while some? (repeatedly #(.poll sent 1 java.util.concurrent.TimeUnit/SECONDS)))))
                "nor do more than a few links work at a time"))
          (testing "but links for an earlier password do not count"
            (let [conn (:organization @running) links (atom {}) id (:id (organization/account @conn "ada@example.invalid"))]
              (is (= 5 (count (keep identity (repeatedly 7 #(accounts/reset-link! conn links id))))))
              (organization/set-password! conn id (organization/password-hash @conn id) (accounts/hash-password "yet another password"))
              (is (some? (accounts/reset-link! conn links id)))
              (is (= 1 (count @links)))))))
      {:account-mail {:to :mail :send! #(.put sent %)} :test-host running})))

(deftest account-mail-without-a-mail-account
  (let [folder (io/file (.toFile (Files/createTempDirectory "account-mail-" (make-array FileAttribute 0))) "mail")
        {:keys [to send!]} (account-mail/service folder nil)
        mail {:to "Ada/../x@example.invalid" :subject "Hello" :text "First"}
        permissions #(PosixFilePermissions/toString (Files/getPosixFilePermissions (.toPath ^java.io.File %) (make-array java.nio.file.LinkOption 0)))]
    (is (= :server to))
    (send! mail)
    (send! (assoc mail :text "Second"))
    (let [[file & more] (.listFiles folder)]
      (is (nil? more))
      (is (re-matches #"Ada_\.\._x@example\.invalid-[a-f0-9]{8}\.txt" (.getName ^java.io.File file)))
      (is (str/ends-with? (slurp file) "Second"))
      (is (= ["rwx------" "rw-------"] (map permissions [folder file]))))
    (testing "messages at the same time do not get into each other's way"
      (run! deref (mapv #(future (send! (assoc mail :to (str (rem % 2) "'\"" "a@example.invalid")))) (range 40)))
      (send! (assoc mail :to "a'b@example.invalid"))
      (send! (assoc mail :to "a_b@example.invalid"))
      (is (= 5 (count (.listFiles folder)))))
    (is (nil? (account-mail/configuration nil)))))

(deftest account-mail-needs-an-encrypted-connection
  ;; A server that offers no encryption must not be told the password.
  (with-open [server (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))]
    (let [heard (future (with-open [socket (.accept server)]
                          (let [in (io/reader (.getInputStream socket)) out (io/writer (.getOutputStream socket))
                                say! (fn [s] (.write out (str s "\r\n")) (.flush out))]
                            (say! "220 mail")
                            (loop [lines []]
                              (if-let [line (.readLine ^java.io.BufferedReader in)]
                                (do (say! (if (str/starts-with? line "EHLO") "250-mail\r\n250 AUTH PLAIN LOGIN" "250 ok"))
                                    (recur (conj lines line)))
                                lines)))))
          {:keys [send!]} (account-mail/service nil {:host "127.0.0.1" :port (.getLocalPort server) :username "simmis" :password "secret" :from "simmis@example.invalid"})]
      (is (thrown? javax.mail.MessagingException (send! {:to "ada@example.invalid" :subject "Hello" :text "Link"})))
      (is (not-any? #(re-find #"AUTH|MAIL" %) (deref heard 10000 [])) "neither the password nor the message"))))

(deftest git-over-http
  (with-server
    (fn [post port]
      (let [{session :token} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
            command (fn [op args] (post "/command" session (merge {:op op :command (str (random-uuid))} args)))
            {:keys [token receipt]} (command :create-token {:name "Laptop"})
            {:keys [id git]} (first (:memories (first (:directory (post "/observe" session {})))))]
        (is (str/ends-with? git (str (subs id 0 8) ".git")))
        (is (= 200 (first (fetch! port git token))))
        (is (= 401 (first (fetch! port git nil))))
        (is (= 401 (first (fetch! port git session))) "a session is not a token")
        (is (= 404 (first (fetch! port "/git/other-00000000.git" token))))
        (is (= 403 (first (fetch! port git token "Origin" (str "http://127.0.0.1:" port)))) "not from a page")
        (is (= 401 (:status (post "/observe" token {}))) "a token is not a session")
        (let [missing {:memory id :proposal (str (random-uuid))}]
          (is (= :missing (:error (post "/command" session (assoc missing :op :read-proposal)))))
          (is (= :denied (:error (post "/command" session {:op :read-proposal :memory (str (random-uuid)) :proposal id})))))
        (is (:receipt (command :revoke-token {:token (:id receipt)})))
        (is (= 401 (first (fetch! port git token))))))))

(deftest whole-numbers-of-json-can-be-stored
  (is (= [Long Long] (map class (vals (json/read-value "{\"microdollars\":64,\"megabytes\":5000000000}" server/mapper))))))

(deftest private-review-socket
  (when (= "Linux" (System/getProperty "os.name"))
    (let [dir (Files/createTempDirectory "review-" (make-array FileAttribute 0))
          path (.resolve dir "review.sock")
          prompt {:id (str (random-uuid)) :review {:label "One\ntwo"}}
          ask #(#'review/ask! path prompt)]
      (try
        (with-open [listener (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                               (.bind (UnixDomainSocketAddress/of path)))]
          (Files/setPosixFilePermissions dir (PosixFilePermissions/fromString "rwxr-xr-x"))
          (is (nil? (ask)))
          (Files/setPosixFilePermissions dir (PosixFilePermissions/fromString "rwx------"))
          (let [peer (future
                       (with-open [socket (.accept listener)]
                         (let [request (json/read-value (.readAllBytes (Channels/newInputStream socket)) server/mapper)]
                           (.write (Channels/newOutputStream socket) (.getBytes ^String (:id request) "US-ASCII"))
                           request)))]
            (is (= (:id prompt) (ask)))
            (is (= prompt (deref peer 5000 :timeout)))))
        (finally (Files/deleteIfExists path) (Files/deleteIfExists dir))))))

(defn- paired [answer]
  (fn [conn]
    {(str (:id (organization/account @conn "ada@example.invalid"))) #(@answer %)}))

(deftest paired-client-grant
  (let [answer (atom (constantly nil))]
    (with-server
      (fn [post _]
        (let [login #(:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              owner (login)
              room (first (:directory (post "/observe" owner {})))
              memory (first (:memories room))
              path {:room (:id room) :memory (:id memory) :generation (:generation memory)}
              ask #(post "/mcp-client" owner %)
              grant (assoc path :action "grant" :label "Hermes" :minutes 15 :reference "ab01f012")
              clients #(-> (post "/mcp-client" % {:action "list"}) :clients)
              prior (atom nil)]
          (is (= :denied (:error (ask (dissoc grant :reference)))))
          (is (= :denied (:error (ask (assoc grant :confirmed true)))))
          (is (= :unavailable (:error (ask grant))))
          (reset! answer (fn [{:keys [id]}] (reset! prior id) ""))
          (is (= :declined (:error (ask grant))))
          (reset! answer (fn [_] @prior))
          (is (= :declined (:error (ask grant))))
          (reset! answer :id)
          (with-redefs [review/lifetime-ms 0]
            (is (= :changed (:error (ask grant)))))
          (is (empty? (clients owner)))
          (let [seen (atom nil)
                nested (atom nil)]
            (reset! answer (fn [prompt]
                             (reset! seen (:review prompt))
                             (reset! nested (ask grant))
                             (:id prompt)))
            (let [{:keys [token id]} (ask grant)]
              (is (= :denied (:error @nested)))
              (is (= {:action "mcp-read" :path path :label "Hermes" :minutes 15 :reference "ab01f012"
                      :room (:title room) :memory (:title memory)} @seen))
              (is (string? token))
              (is (= [id] (mapv :id (clients owner))))
              (is (= id (:revoked (ask {:action "revoke" :id id}))))))
          (reset! answer (fn [{:keys [id]}] (post "/logout" owner {}) id))
          (is (= 401 (:status (ask grant))))
          (is (empty? (clients (login))))))
      {:review-setup
       (fn [conn]
         (let [actor (str (:id (organization/account @conn "ada@example.invalid")))
               file (str "/tmp/" (random-uuid) "/review.sock")]
           (doseq [invalid [nil {} {actor "relative"} {(str (random-uuid)) file}
                            {actor file (str (random-uuid)) file}]]
             (is (thrown? clojure.lang.ExceptionInfo (review/reviewers conn invalid))))
           (reset! answer (get (review/reviewers conn {actor file}) actor))
           ((paired answer) conn)))})))

(deftest an-assistant-reads-one-memory-until-disconnected
  (with-server
    (fn [post port]
      (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            home (first (:directory (post "/observe" owner {})))
            {:keys [id generation]} (first (:memories home))
            path {:room (:id home) :memory id :generation generation}
            grant (assoc path :label "Hermes" :action "grant" :minutes 15)
            {token :token client-id :id} (post "/mcp-client" owner grant)
            rpc (fn [method params]
                  (let [origin (str "http://127.0.0.1:" port)
                        body (json/write-value-as-string {:jsonrpc "2.0" :id 1 :method method :params params})
                        request (-> (HttpRequest/newBuilder (URI. (str origin "/mcp")))
                                    (.header "Origin" origin)
                                    (.header "Content-Type" "application/json")
                                    (.header "Authorization" (str "Bearer " token))
                                    (.POST (HttpRequest$BodyPublishers/ofString body)) .build)
                        response (.send ^HttpClient @client request (HttpResponse$BodyHandlers/ofString))]
                    (assoc (json/read-value (.body response) server/mapper) :status (.statusCode response))))
            call #(rpc "tools/call" {:name %1 :arguments %2})
            result #(json/read-value (get-in % [:result :content 0 :text]) server/mapper)]
        (is (string? token))
        (is (some #(= path (select-keys % (keys path))) (:choices (post "/mcp-client" owner {:action "choices"}))))
        (is (= :denied (:error (post "/mcp-client" owner (update grant :generation inc)))))
        (is (= 401 (:status (post "/command" token {:op :rooms}))))
        (is (= 401 (:status (post "/mcp-client" token grant))))
        (is (:result (rpc "initialize" {:protocolVersion "2025-03-26" :clientInfo {:name "Test" :version "1"} :capabilities {}})))
        (rpc "notifications/initialized" {})
        (is (= #{"simmis_rooms" "simmis_files"} (set (map :name (get-in (rpc "tools/list" {}) [:result :tools])))))
        (is (= [(:id home)] (map :id (:directory (result (call "simmis_rooms" {}))))))
        (is (:error (call "simmis_ask-model" {})))
        (let [head (:revision (result (call "simmis_files" path)))
              file (assoc path :path "Assistant.md")]
          (is (string? head))
          (is (:receipt (post "/command" owner
                              (assoc file :op :save-file :command (str (random-uuid)) :basis head :text "Read this"))))
          (is (= {:error "changed"} (result (call "simmis_files" (assoc file :revision head)))))
          (is (= "Read this" (:text (result (call "simmis_files" file)))))
          (testing "publishing while encoding discards the stale answer and keeps the grant"
            (let [encode @#'server/encode
                  once (atom true)
                  before (:revision (result (call "simmis_files" path)))
                  changed (with-redefs [server/encode
                                        (fn [exchange value]
                                          (let [out (encode exchange value)]
                                            (when (and (:result value) (compare-and-set! once true false))
                                              (post "/command" owner
                                                    (assoc file :op :save-file :command (str (random-uuid))
                                                           :basis before :text "Second")))
                                            out))]
                            (call "simmis_files" file))]
              (is (= [200 -32000] [(:status changed) (get-in changed [:error :code])]))
              (is (= "Second" (:text (result (call "simmis_files" file)))))))
          (is (= {:error "denied"} (result (call "simmis_files" (assoc file :path "../Assistant.md"))))))
        (doseq [invalid [(update path :generation inc) (dissoc path :room) (assoc path :actor "owner")
                         (assoc path :memory (str (random-uuid)))]]
          (is (true? (get-in (call "simmis_files" invalid) [:result :isError]))))
        (testing "restarting the relay can negotiate again on the same grant"
          (is (:result (rpc "initialize" {:protocolVersion "2025-03-26" :clientInfo {:name "Test" :version "2"} :capabilities {}})))
          (rpc "notifications/initialized" {})
          (is (= [(:id home)] (map :id (:directory (result (call "simmis_rooms" {})))))))
        (is (= client-id (:id (first (:clients (post "/mcp-client" owner {:action "list"}))))))
        (is (= client-id (:revoked (post "/mcp-client" owner {:action "revoke" :id client-id}))))
        (is (= 401 (:status (rpc "tools/list" {}))))))))

(deftest what-an-mcp-call-may-hold
  (let [call (fn [name] (mcp/slow? {:method "tools/call" :params {:name name}}))]
    (is (call "simmis_read-proposal"))
    (is (call "simmis_decide-proposal"))
    (is (not-any? call ["simmis_rooms" "read-proposal" nil 7]))
    (is (not (mcp/slow? {:method "tools/list"})))))

(deftest a-password-changed-during-sign-in
  (with-server
    (fn [post _]
      (let [login #(post "/login" nil {:email "ada@example.invalid" :password %})
            token (:token (login "correct horse")) checked (promise) resume (promise)
            matches? accounts/matches?
            late (with-redefs [accounts/matches? (fn [password stored]
                                                   (let [ok (matches? password stored)]
                                                     (when-not (realized? checked) (deliver checked true) (deref resume 30000 nil))
                                                     ok))]
                   (let [late (future (login "correct horse"))]
                     (is (deref checked 30000 false))
                     (is (:changed (post "/password" token {:current "correct horse" :password "battery staple"})))
                     (deliver resume true)
                     @late))]
        (is (= [:login 401] ((juxt :error :status) late)))
        (is (= 200 (:status (login "battery staple"))))))))

(deftest a-browser-stays-signed-in-over-a-restart
  (let [running (atom nil)]
    (with-server
      (fn [_ _]
        (let [restarted #(assoc @running :origin "https://simmis.example" :authority "simmis.example"
                                :fence (Object.) :sessions (atom {}) :limiter (accounts/limiter))
              conn (:organization @running)
              ada {:email "ada@example.invalid" :password "correct horse"}
              eve {:email "eve@example.invalid" :password "second person"}
              invitation (organization/secret)
              _ (organization/change! conn (:id (organization/account @conn (:email ada)))
                  {:op :add-person :command (random-uuid) :name "Eve" :email (:email eve) :role :user
                   :id (random-uuid) :home (random-uuid) :memory (random-uuid)
                   :invite {:secret-hash (organization/digest invitation) :until (java.util.Date. Long/MAX_VALUE)}})
              _ (accounts/join! conn {:invitation invitation :password (:password eve)})
              browser (fn [& [site]]
                        (let [request (doto (com.sun.net.httpserver.Headers.) (.set "Host" (or site "simmis.example")))
                              response (com.sun.net.httpserver.Headers.)]
                          {:cookie #(.getFirst response "Set-Cookie")
                           :keep! #(.set request "Cookie" (first (str/split (.getFirst response "Set-Cookie") #";")))
                           :exchange (proxy [com.sun.net.httpserver.HttpExchange] []
                                       (getRequestHeaders [] request) (getResponseHeaders [] response))}))
              login! (fn [host {:keys [exchange]} data] (#'server/browser-login! host exchange data))
              signed-in? (fn [host {:keys [token]}] (some? (#'server/active host (str "Bearer " token))))
              remembered (fn [host] (let [b (browser)] (is (:token (login! host b (assoc ada :remember true)))) ((:keep! b)) b))]
          (testing "only under the public https address"
            (is (#'server/remember? (restarted) (:exchange (browser))))
            (is (not (#'server/remember? (assoc (restarted) :origin "http://simmis.example") (:exchange (browser)))))
            (is (not (#'server/remember? (restarted) (:exchange (browser "127.0.0.1:47295"))))))
          (testing "only when asked for"
            (let [b (browser)]
              (is (:token (login! (restarted) b ada)))
              (is (nil? ((:cookie b))))
              (is (= {:error :login} (login! (restarted) b {:resume true})))
              (is (= {:error :login} (login! (restarted) b (assoc ada :password "wrong" :remember true))))
              (is (nil? ((:cookie b))))))
          (testing "tabs share a session, and a restart ends only that"
            (let [host (restarted) b (remembered host) secret (second (re-find #"remember=([^;]+)" ((:cookie b))))
                  tab (login! host b {:resume true}) later (restarted) again (login! later b {:resume true})]
              (is (str/includes? ((:cookie b)) "; Secure; HttpOnly; Path=/; SameSite=Lax; Max-Age=2592000"))
              (is (= tab (login! host b {:resume true})))
              (is (= "Ada" (:name again)))
              (is (signed-in? later again))
              (is (not= (:token tab) (:token again)))
              (is (some? (organization/browser-account @conn (organization/digest secret))))
              (is (nil? (organization/browser-account @conn secret)) "a copy of the database signs nobody in")
              (testing "signing out ends it in every tab"
                (#'server/sign-out! later (:exchange b) (str "Bearer " (:token again)))
                (is (str/ends-with? ((:cookie b)) "Max-Age=0"))
                (is (not (signed-in? later again)))
                (is (= {:error :login} (login! (restarted) b {:resume true}))))))
          (testing "another sign-in on this browser replaces it"
            (let [host (restarted) b (remembered host)
                  old (doto (browser) (-> :exchange .getRequestHeaders
                                          (.set "Cookie" (.getFirst (.getRequestHeaders (:exchange b)) "Cookie"))))]
              (is (:token (login! host b eve)))
              (is (str/ends-with? ((:cookie b)) "Max-Age=0"))
              (is (= {:error :login} (login! host old {:resume true})))))
          (testing "it ends in time"
            (let [b (with-redefs [server/remember-seconds -1] (remembered (restarted)))]
              (is (= {:error :login} (login! (restarted) b {:resume true})))))
          (testing "a new password ends all of them"
            (let [host (restarted) b (remembered host) other (remembered host)
                  id (:id (organization/account @conn "ada@example.invalid"))]
              (is (:changed (accounts/change-password! conn (accounts/limiter) nil id {:current "correct horse" :password "battery staple"})))
              (is (nil? (organization/remember-browser! conn id "an old hash" "a hash" (java.util.Date. Long/MAX_VALUE))))
              (doseq [b [b other]] (is (= {:error :login} (login! (restarted) b {:resume true}))))))
          (testing "so does a suspension, for good"
            (let [b (browser)
                  id (:id (organization/account @conn (:email eve)))
                  by (:id (organization/account @conn "ada@example.invalid"))
                  status! #(organization/change! conn by {:op :set-status :command (random-uuid) :person id :status %})]
              (is (:token (login! (restarted) b (assoc eve :remember true))))
              ((:keep! b))
              (status! :suspended)
              (is (= {:error :login} (login! (restarted) b {:resume true})))
              (status! :active)
              (is (= {:error :login} (login! (restarted) b {:resume true})))))))
      {:test-host running})))

(deftest who-is-asking
  (let [address (fn [host from]
                  (#'server/client-address {:authority "simmis.example"}
                   (proxy [com.sun.net.httpserver.HttpExchange] []
                     (getRequestHeaders [] (doto (com.sun.net.httpserver.Headers.)
                                             (.add "Host" host) (.add "X-Forwarded-For" from))))))]
    (is (= "203.0.113.7" (address "simmis.example" "10.0.0.1, 203.0.113.7")) "only what the proxy itself saw")
    (is (nil? (address "127.0.0.1:47295" "203.0.113.7")) "nobody else is believed")
    (is (= (address "simmis.example" "2001:db8:1:2::1") (address "simmis.example" "2001:db8:1:2:ffff::9")))
    (is (not= (address "simmis.example" "2001:db8:1:2::1") (address "simmis.example" "2001:db8:1:3::1")))))

(deftest guessing-is-limited
  (let [limiter (accounts/limiter)
        [config elsewhere] (repeatedly 2 (fn [] {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}))]
    (d/create-database config)
    (d/create-database elsewhere)
    (let [conn (d/connect config) crowd (d/connect elsewhere)
          try! #(accounts/sign-in conn limiter %1 {:email %2 :password "anything at all"})
          errors #(frequencies (map :error (pmap (fn [_] (try! %1 %2)) (range %3))))]
      (try
        (doseq [c [conn crowd]] (d/transact c system/schema) (organization/install! c))
        (is (string? (accounts/ensure-admin! conn {:email "sam@example.invalid" :name "Sam"})) "no password gives an invitation")
        (is (= {:error :login} (try! "here" "sam@example.invalid")) "nobody signs in before joining")
        (testing "attempts made at once count as much as one after another"
          ;; Exercise concurrent admission independently of the hash queue's timeout.
          (with-redefs [accounts/matches? (constantly false)]
            (is (= {:login 9 :limit 6} (errors "here" "Sam@example.invalid" 15)))))
        (is (= {:error :login} (try! "here" "ada@example.invalid")) "other accounts are not affected")
        (is (= {:error :login} (try! "there" "sam@example.invalid")) "nor is the same person elsewhere")
        (testing "trying many accounts from one address is limited too"
          (is (= {:login 39 :limit 3} (frequencies (map #(:error (try! "here" (str % "@example.invalid"))) (range 42))))))
        (testing "but not signing in often"
          (organization/bootstrap! crowd {:id (random-uuid) :home (random-uuid) :memory (random-uuid) :name "Kim"
                                          :email "kim@example.invalid" :password-hash "stored"})
          (with-redefs [accounts/matches? (constantly true)]
            (is (every? :id (repeatedly 60 #(accounts/sign-in crowd limiter "office" {:email "kim@example.invalid" :password "x"}))))))
        (finally (run! d/release [conn crowd]) (run! d/delete-database [config elsewhere]))))))

(deftest a-calendar-is-read-through-the-selected-room
  (let [called (atom [])]
    (with-server
      (fn [post _]
        (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              home (:id (first (:directory (post "/observe" token {}))))
              calendar #(post "/command" token {:op :calendar :date "2026-04-02" :room %})]
          (is (= :denied (:error (calendar (str (random-uuid))))))
          (is (empty? @called))
          (is (= [{:title "Standup"}] (get-in (calendar home) [:schedule :events])))
          (is (= [[home "2026-04-02"]] @called))))
      {:room-events (fn [room interval]
                      (swap! called conj [room (:date interval)])
                      {:events [{:title "Standup"}]})})))

(def ^:private google-account (str (random-uuid)))

(defn- private-mail [file work]
  {:mail-sources
   (fn [conn]
     {(str (:id (organization/account @conn "ada@example.invalid")))
      [{:address "personal@example.invalid" :folder "INBOX" :provider "gmail" :google-account google-account :file (.getAbsolutePath file)}
       {:address "work@example.invalid" :folder "INBOX" :provider "briefkasten" :file (.getAbsolutePath work)}]})})

(def ^:private sample-mail
  {:address "personal@example.invalid" :folder "INBOX" :provider "gmail" :google-account google-account :observed 1000
   :messages (mapv (fn [id thread date text]
                     {:id id :thread thread :date date :from "Bob" :to "Ada" :subject "Review" :text text
                      :hidden "unprojected" :attachments [{:name "notes.txt" :data "SGk="}]})
                   ["b" "a" "c"] ["pair" "pair" "different"] [2000 1000 1500]
                   ["Later" "Private agenda" "Unrelated"])})

(deftest gmail-withdrawal-interrupts-a-stalled-response
  (let [owner (random-uuid)
        offer (assoc (select-keys sample-mail [:address :provider :folder :google-account]) :file "/unused")
        base {:fence (Object.) :organization (atom nil)}
        connection {:connected? true :generation 1 :revision (random-uuid)}
        limits {:now #(System/currentTimeMillis) :permitted? (constantly true) :max-age-ms 60000
                :expires-at (+ (System/currentTimeMillis) 120000) :purge-by (+ (System/currentTimeMillis) 130000)}]
    (with-open [service (mail/service base {(str owner) [offer]} identity)
                listener (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))]
      (.setSoTimeout listener 5000)
      (with-redefs [organization/mail-connection (fn [_ _ _] connection)]
        (let [folder (get-in service [:sources (str owner) 0 :id])
              source (#'controlled/gmail-authority (assoc base :mail service) owner folder ["b"] limits)
              origin (str "http://127.0.0.1:" (.getLocalPort listener))
              fetch (#'google/fixed-reader origin #"/profile" (constantly "fixture"))
              stopped (promise)
              pending (future ((:refresh! source)
                               (fn [& _]
                                 (try (fetch "/profile" {} 1024)
                                      (finally (deliver stopped true))))))]
          (try
            (with-open [peer (.accept listener)]
              (.setSoTimeout peer 5000)
              (let [reader (io/reader (.getInputStream peer))
                    out (.getOutputStream peer)]
                (is (str/starts-with? (.readLine reader) "GET /profile"))
                (loop []
                  (when (seq (.readLine reader)) (recur)))
                ;; A partial body keeps the real Google transport in I/O.
                (.write out (.getBytes "HTTP/1.1 200 OK\r\nContent-Length: 80\r\n\r\n{" "US-ASCII"))
                (.flush out)
                (is (nil? ((:current source) owner folder)))
                (is (= 1 (count @(:withdrawals service))))
                ((:withdraw! source))
                (is (false? (deref pending 5000 :timeout)))
                (is (true? (deref stopped 5000 false)))
                (is (= -1 (try (.read reader) (catch java.net.SocketException _ -1))))
                (is (empty? @(:withdrawals service)))
                (is (not ((:refresh! source) (constantly nil))))))
            (finally ((:withdraw! source)))))))))

(deftest gmail-withdrawal-is-final
  (let [owner (random-uuid)
        offer (assoc (select-keys sample-mail [:address :provider :folder :google-account])
                     :file "/unused")
        base {:fence (Object.) :organization (atom nil)}
        connection (atom {:connected? true :generation 1 :revision (random-uuid)})
        clock (atom 100000)
        limits {:now #(deref clock) :permitted? (constantly true) :max-age-ms 30000 :expires-at 500000 :purge-by 510000}
        rows [(first (:messages sample-mail))]
        cursors (atom [])
        reply {:messages rows :cursor "101"}
        verify (fn [_ source ids previous]
                 (is (not (Thread/holdsLock (:fence base))))
                 (is (= (dissoc offer :file) source))
                 (is (= ["b"] ids))
                 (swap! cursors conj previous)
                 reply)]
    (with-open [service (mail/service base {(str owner) [offer]} identity)]
      (with-redefs [organization/mail-connection (fn [_ _ _] @connection)]
        (let [folder (get-in service [:sources (str owner) 0 :id])
              host (assoc base :mail service)
              open #(#'controlled/gmail-authority host owner folder ["b"] limits)
              current #((:current %) owner folder)
              first-source (open)]
          (testing "the first verification expires without any published rows"
            (let [source (#'controlled/gmail-authority host owner folder ["b"] (assoc limits :max-age-ms 500))
                  entered (promise)
                  interrupted (promise)
                  pending (future ((:refresh! source)
                                   (fn [& _]
                                     (deliver entered true)
                                     (try (deref (promise) 10000 nil)
                                          (catch InterruptedException _ (deliver interrupted true)))
                                     reply)))]
              (is (true? (deref entered 5000 false)))
              (is (false? (deref pending 5000 :timeout)))
              (is (true? (deref interrupted 5000 false)))
              (is (nil? (current source)))
              (is (not ((:refresh! source) verify)))))
          (testing "stalled private reads do not delay removal of an idle snapshot"
            (let [entered (promise)
                  resume (promise)
                  removed (promise)
                  short (#'controlled/gmail-authority host owner folder ["b"] (assoc limits :max-age-ms 100))
                  active (:withdrawals service)]
              (.execute ^java.util.concurrent.Executor (:worker service)
                        ^Runnable (fn [] (deliver entered true) (deref resume 10000 nil)))
              (try
                (is (true? (deref entered 5000 false)))
                (add-watch active :idle (fn [_ _ before after]
                                           (when (and (seq before) (empty? after)) (deliver removed true))))
                (is ((:refresh! short) verify))
                (is (true? (deref removed 5000 false)))
                (is (nil? (current short)))
                (is (not ((:refresh! short) verify)))
                (finally
                  (remove-watch active :idle)
                  (deliver resume true)
                  (reset! cursors [])))))
          (is (nil? (current first-source)))
          (is (true? ((:refresh! first-source) verify)))
          (is (not (contains? (first (:messages (current first-source))) :attachments)))
          (is (nil? ((:current first-source) (random-uuid) folder)))
          (is (nil? ((:current first-source) owner (random-uuid))))
          (let [before (current first-source)]
            (swap! clock + 20000)
            (is ((:refresh! first-source) verify))
            (is (= [nil "101"] @cursors))
            (is (not-any? (current first-source) [:cursor :timer]))
            (is (= 1 (.size (.getQueue ^java.util.concurrent.ScheduledThreadPoolExecutor (:deadlines service)))))
            (swap! clock + 15000)
            (is (= (:authorization before) (:authorization (current first-source))))
            (is (< (:verified-at before) (:verified-at (current first-source))))
            (swap! (:approvals first-source) assoc (random-uuid) {:audience {:readers #{owner}}})
            (swap! clock + 15000)
            (is (nil? (current first-source)))
            (is (empty? @(:approvals first-source)))
            (is (not ((:refresh! first-source) verify)))
            (let [fresh (open)]
              (is ((:refresh! fresh) verify))
              (is (not= (:authorization before) (:authorization (current fresh))))))
          (doseq [lost [(fn [& _] (throw (ex-info "source unavailable" {})))
                        (constantly {:messages rows}) (constantly (assoc reply :messages []))
                        (constantly (assoc-in reply [:messages 0 :thread] "moved"))
                        (constantly (assoc-in reply [:messages 0 :text] "edit"))]]
            (let [source (open)]
              (is ((:refresh! source) verify))
              (is (false? ((:refresh! source) lost)))
              (is (nil? (current source)))
              (is (not ((:refresh! source) verify)))))
          (testing "withdrawal wins over a verification already in flight"
            (let [source (open)
                  entered (promise)
                  resume (promise)
                  pending (future ((:refresh! source) (fn [& _] (deliver entered true) (deref resume 5000 nil))))]
              (is (= true (deref entered 5000 false)))
              ((:withdraw! source))
              (deliver resume reply)
              (is (false? (deref pending 5000 :timeout)))
              (is (nil? (current source)))))
          (testing "a late reply cannot follow a replacement connection"
            (let [source (open)]
              (is (false? ((:refresh! source) (fn [& _]
                                                (swap! connection assoc :revision (random-uuid) :generation 3)
                                                reply))))
              (is (nil? (current source))))))))))

(defn- with-mail-organization [config owner room f]
  (let [new? (not (d/database-exists? config))]
    (when new? (d/create-database config))
    (let [conn (d/connect config)]
      (try
        (when new?
          (d/transact conn system/schema)
          (organization/install! conn)
          (organization/bootstrap! conn {:id owner :home (random-uuid) :memory (random-uuid)
                                         :name "Ada" :email "ada@example.invalid" :password-hash "set"})
          (organization/change! conn owner {:op :create-room :command (random-uuid) :title "Sales"
                                            :id room :memory (random-uuid)}))
        (let [host {:fence (Object.) :organization conn :reviewing (atom #{}) :reviewers {(str owner) :id}}
              offer (assoc (select-keys sample-mail [:address :provider :folder :google-account]) :file "/unused")]
          (with-open [mailbox (mail/service host {(str owner) [offer]} identity)]
            (let [folder (get-in mailbox [:sources (str owner) 0 :id])]
              (when new?
                (organization/change! conn owner {:op :select-mail :command (random-uuid)
                                                  :source folder :connect true}))
              (let [actor (str owner)
                    key [actor (str folder)]
                    snapshot (with-redefs [fmt/read-copy (fn [_] {:messages (fmt/validate offer sample-mail)
                                                                  :observed 1000 :partial? false})]
                               (mail/load-folder offer))]
                (swap! (:cache mailbox) assoc key {:snapshot snapshot :last-read (System/currentTimeMillis)
                                                   :connection (str (:revision (organization/mail-connection @conn owner folder)))})
                (f (assoc host :mail mailbox) folder)))))
        (finally (d/release conn))))))

(deftest wider-private-copy-keeps-the-room-review-limit
  (let [owner (random-uuid) actor (str owner) room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [{:keys [mail] :as host} folder]
          (let [key [actor (str folder)]
                path [:snapshot :threads]
                request {:memory (str folder) :generation 1 :conversations? true
                         :revision (get-in @(:cache mail) [key :snapshot :revision])
                         :preview {:room (str room) :scope :folder}}
                read! #(mail/observe host actor % nil)
                message (first (:messages sample-mail))]
            (swap! (:cache mail) assoc-in (into [key] path)
                   [(mapv #(assoc message :id (str %)) (range 51))])
            (let [full (read! request)]
              (is (= 51 (count (:messages full))))
              (is (false? (:can-review? full)))
              (is (nil? (mail/review-plan host actor {:request request :head (:head full)}))))
            (is (:can-review? (read! (assoc request :thread "pair" :preview {:room (str room) :message "3"})))))))
      (finally (d/delete-database config)))))

(deftest standing-private-mail-sync
  (let [owner (random-uuid) actor (str owner)
        root (.toFile (Files/createTempDirectory "sync" (make-array FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        now (atom 1000) copies (atom []) before (atom (fn [])) answer (atom (constantly ""))
        file (io/file root "stage")]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (with-mail-organization config owner (random-uuid)
        (fn [host _]
          (let [offer (assoc (select-keys sample-mail [:address :provider :folder :google-account])
                             :file (str (io/file root "copy")) :window 150 :sync {:credential-file "/private"})
                h (assoc host :mail-root root :organization-id (random-uuid)
                         :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
                         :reviewers {actor #(@answer %)}
                         :refresh-mail! (fn [_ _ allowed? commit!]
                                          (is (allowed?))
                                          (@before)
                                          (commit! file #(swap! copies conj @now))
                                          {:partial true}))]
            (with-open [m (mail/service h {actor [offer]} identity)]
              (let [host (assoc h :mail m)
                    start #(assoc host :mail-sync (sync/service host (fn [] @now)))
                    id (str (get-in m [:sources actor 0 :id]))
                    tick #(get-in % [:mail-sync :tasks [actor id] :tick!])
                    status #(first (mail/settings % actor))
                    initial (start)
                    change #(sync/change! %1 actor (constantly true) %2)]
                (is (:changed (mail/change! host actor {:selection id :connect true})))
                (let [request (select-keys (status initial) [:selection :revision])]
                  (is (= :declined (:error (change initial request))))
                  (is (empty? @copies))
                  (reset! answer (fn [p]
                                   (is (= "mail-sync-v1" (get-in p [:review :action])))
                                   (is (= 150 (get-in p [:review :limit])))
                                   (:id p)))
                  (is (:changed (change initial request)))
                  ((tick initial))
                  (is (= [1000] @copies))
                  (is (true? (get-in (status initial) [:sync :partial])))
                  (is (not (str/includes? (pr-str (status initial)) "/private")))
                  ((get-in initial [:mail-sync :stop!]))
                  (let [bad (assoc host :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array (repeat 32 1)) "AES"))
                        locked (assoc bad :mail-sync (sync/service bad #(deref now)))]
                    (is (get-in (status locked) [:sync :locked?]))
                    (is (= :denied (:error (change locked request))))
                    ((tick locked)))
                  (let [restarted (start)
                        stop (assoc request :stop (get-in (status restarted) [:sync :id]))]
                    ((tick restarted))
                    (is (= [1000] @copies))
                    (swap! now + sync/interval)
                    ((tick restarted))
                    (is (= [1000 @now] @copies))
                    (reset! before #(is (:changed (change restarted stop))))
                    (swap! now + sync/interval)
                    ((tick restarted))
                    (is (= 2 (count @copies)))
                    (is (= {} (:sync (status restarted))))
                    (is (:changed (change restarted request)))
                    (is (= :changed (:error (change restarted stop))))
                    (swap! now + sync/lifetime)
                    ((tick restarted))
                    (is (= {} (:sync (status restarted))))
                    (is (:changed (change restarted request)))
                    (is (:changed (mail/change! host actor (assoc request :connect false))))
                    ((tick restarted))
                    (is (= 2 (count @copies)))
                    (testing "changing the approved window and back cannot revive a schedule"
                      (let [fresh (select-keys (status restarted) [:selection :revision])]
                        (is (:changed (mail/change! host actor (assoc fresh :connect true)))))
                      (is (:changed (change restarted (select-keys (status restarted) [:selection :revision]))))
                      ((get-in restarted [:mail-sync :stop!]))
                      (doseq [size [120 150]]
                        (with-open [next-mail (mail/service h {actor [(assoc offer :window size)]} identity)]
                          (let [next-host (assoc h :mail next-mail)
                                next-host (assoc next-host :mail-sync (sync/service next-host #(deref now)))]
                            (is (= id (:selection (status next-host))))
                            (is (false? (:connected? (status next-host))))
                            (is (nil? (get-in (status next-host) [:sync :id])))
                            ((get-in next-host [:mail-sync :stop!])))))))))))))
      (finally
        (d/delete-database config)
        (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest private-delivery-through-the-desktop
  (when (Boolean/getBoolean "simmis.test.room-mail")
    (let [root (.toFile (Files/createTempDirectory "mail-desktop" (make-array FileAttribute 0)))
          file (io/file root "copy.json")
          source (assoc (select-keys sample-mail [:address :folder :provider :google-account])
                        :file (.getAbsolutePath file) :sync {:credential-file "/read"}
                        :delivery {:via :gmail :credential-file "/send"})
          reviews (atom [])
          submitted (atom [])]
      (try
        (spit file (json/write-value-as-string sample-mail))
        (with-server
          (fn [post port]
            (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  item #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))]
              (is (:changed (post "/mail-connection" owner (assoc (select-keys (item) [:selection :revision]) :connect true))))
              (is (= :gmail (get-in (item) [:delivery :via])))
              (let [{:keys [exit err]} (shell/sh "node" "test/mail-reply.cjs" (str port) "delivery")]
                (is (zero? exit) err))
              (is (= ["mail-send-v1"] (mapv :action @reviews)))
              (is (= [["personal@example.invalid" "sam@example.invalid" "Final text"]]
                     (mapv (juxt :from :to :text) @submitted)))
              (is (= @reviews @submitted))
              (is (= :accepted (get-in (item) [:delivery :outcome])))
              ;; Simulate withdrawal after the second claim while the sender loses
              ;; its acknowledgement. The thread can now only simulate replies.
              (with-redefs [mail/delivery-ready? (fn [account] (and account (< (count @submitted) 2)))]
                (let [{:keys [exit err]} (shell/sh "node" "test/mail-reply.cjs" (str port) "uncertain")]
                  (is (zero? exit) err))
                (is (= :unknown (get-in (item) [:delivery :outcome]))))))
          {:mail-sources (fn [conn] {(str (:id (organization/account @conn "ada@example.invalid"))) [source]})
           :mail-root root :organization-id (random-uuid)
           :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
           :review-setup (paired (atom (fn [{:keys [review id]}] (swap! reviews conj review) id)))
           :prepare-send! (fn [_ _ envelope allowed?]
                            (when (allowed?) (fn [] (= 1 (count (swap! submitted conj envelope))))))})
        (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true)))))))

(deftest reviewed-private-mail-delivery
  (let [owner (random-uuid) actor (str owner)
        root (.toFile (Files/createTempDirectory "mail-send" (make-array FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        sending (atom nil) sends (atom []) check! (atom (fn [])) result (atom false) answer (atom (constantly ""))]
    (try
      (with-mail-organization config owner (random-uuid)
        (fn [{:keys [mail organization] :as host} id]
          (let [selection (str id)
                k [actor selection]
                offer (assoc (get-in mail [:sources actor 0]) :sync {:credential-file "/read"}
                             :delivery {:via :gmail :credential-file "/send"})
                h (assoc host :mail (assoc-in mail [:sources actor 0] offer)
                         :mail-root root :organization-id (random-uuid)
                         :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
                         :reviewers {actor #(@answer %)}
                         :mail-sync {:tasks {k {:prepare true}}}
                         :prepare-send! (fn [_ target envelope allowed?]
                                          (is (= "a" (:id target)))
                                          (is (allowed?))
                                          (@check!)
                                          (fn [] (when @sending (@sending)) (swap! sends conj envelope) @result)))
                start #(assoc h :delivery (mail-delivery/service h))
                host (start)
                status #(get-in (first (mail/settings % actor)) [:delivery])
                request {:memory selection :generation 1 :thread "pair" :conversations? true
                         :revision (get-in @(:cache mail) [k :snapshot :revision])}
                call (fn [action]
                       {:action action :request request :message "a"
                        :basis (get-in @(:cache mail) [k :replies "a" :version])})
                draft! #(do (is (:changed (mail/rehearse-reply! host actor (call :edit))))
                            (is (:changed (mail/rehearse-reply! host actor
                                          (assoc (call :review) :to "bob@example.invalid" :text "Hi Sam")))))
                send! #(mail-delivery/change! %1 actor (constantly true) %2)]
            (is (some? (organization/mail-connection @organization owner id)))
            (testing "An open thread follows access changes and uncertain attempts stay recoverable"
              (let [available (atom true)
                    managed (-> host
                                (assoc-in [:mail :sources actor 0 :delivery] {:via :gmail :connection true})
                                (assoc :external-accounts {:revision (fn [_] (when @available "grant"))}))
                    managed (assoc managed :delivery (mail-delivery/service managed))
                    thread (mail/observe managed actor request nil)]
                (is (= :gmail (:send-via thread)))
                (reset! available false)
                (is (:needs-connection? (status managed)))
                (let [updated (mail/observe managed actor request (:head thread))]
                  (is (not (:unchanged? updated)))
                  (is (nil? (:send-via updated))))
                (reset! (get-in managed [:delivery k :state]) {:outcome :unknown :attempt "old"})
                (is (= :unknown (:outcome (status managed))))))
            (draft!)
            (is (= :declined (:error (send! host (call :send)))))
            (reset! answer (fn [{:keys [id review]}]
                             (is (= ["mail-send-v1" "bob@example.invalid" "Hi Sam"]
                                    ((juxt :action :to :text) review)))
                             id))
            (reset! check! #(is (:changed (mail/rehearse-reply! host actor (call :edit)))))
            (is (= :unavailable (:error (send! host (call :send)))))
            (is (empty? @sends))
            (reset! check! (fn []))
            (is (:changed (mail/rehearse-reply! host actor (call :discard))))
            (draft!)
            (let [attempt (call :send)]
              (let [broken (assoc-in (start) [:delivery k :write!] (fn [_] (throw (java.io.IOException.))))]
                (is (= :unavailable (:error (send! broken attempt))))
                (is (= :locked (:outcome (status broken))))
                (is (= attempt (call :send)))
                (is (empty? @sends)))
              (reset! sending #(is (= :sending (:outcome (status host)))))
              (is (= :unknown (:error (send! host attempt))))
              (reset! sending nil)
              (is (= :denied (:error (send! host attempt))))
              (is (= 1 (count @sends)))
              (let [again (start)]
                (is (= :unknown (:outcome (status again))))
                (is (not (str/includes? (pr-str (status again)) "Hi Sam")))
                (draft!)
                (is (= :denied (:error (send! again (call :send)))))
                (reset! answer :id)
                (is (:changed (send! again {:action :resolve :attempt (:basis attempt) :selection selection})))
                (reset! result true)
                (let [last-send (call :send)]
                  (is (:accepted (send! again last-send)))
                  (is (= :denied (:error (send! again last-send))))
                  (is (= :accepted (:outcome (status (start)))))
                  (is (= 2 (count @sends)))))))))
      (finally
        (d/delete-database config)
        (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(defn- google-fixture [response calls]
  {:client-id "synthetic.apps.googleusercontent.com"
   :now #(System/currentTimeMillis)
   :exchange! (fn [params] (swap! calls conj params) @response)
   :reader (fn [token]
             (is (= "synthetic-access" token))
             (fn [path _ _]
               (swap! calls conj path)
               (json/write-value-as-bytes
                (case path
                  "/v1/userinfo" {:sub "synthetic-account" :email_verified true :email (:address sample-mail)}
                  "/gmail/v1/users/me/profile" {:emailAddress (:address sample-mail)}
                  ("/gmail/v1/users/me/messages/a" "/gmail/v1/users/me/messages/b") {}))))
   :verify! (fn [fetch allowed? source ids cursor]
              (is (allowed?))
              (is (= ["a"] ids))
              (is (nil? cursor))
              (is (= "INBOX" (:folder source)))
              (fetch "/gmail/v1/users/me/messages/a" {} 100)
              {:cursor "123" :messages [(second (:messages sample-mail))]})})

(def ^:private google-response
  {:access_token "synthetic-access" :expires_in 3600 :token_type "Bearer"
   :scope "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/gmail.readonly"})

(deftest google-access-is-bound-to-the-connected-account
  (let [owner (random-uuid) actor (str owner)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        now (atom 100000) calls (atom []) response (atom google-response)
        active (atom true)
        provider (assoc (google-fixture response calls) :now #(deref now))]
    (try
      (with-mail-organization config owner (random-uuid)
        (fn [{:keys [fence organization mail] :as host} folder]
          (let [{:keys [current finish! change! sweep!]} (connection/service host provider)
                selection {:selection (str folder) :action :connect
                           :revision (str (:revision (organization/mail-connection @organization owner folder)))}
                change #(locking fence (change! actor (fn [] @active) %))
                start #(let [{:keys [url cookie]} (change selection)]
                         [cookie (str "code=synthetic&state=" (second (re-find #"[?&]state=([^&]+)" url)))])
                complete #(apply finish! %)]
            (is (thrown? Exception (change (assoc selection :scope "send"))))
            (is (thrown? Exception (change (assoc selection :revision "old"))))
            (let [[cookie query :as attempt] (start)]
              (is (false? (finish! "wrong" query)))
              (is (false? (finish! cookie (str query "&code=other"))))
              (is (false? (finish! cookie (str query "&state=other"))))
              (is (false? (finish! cookie (str query "&error=access_denied"))))
              (is (false? (complete attempt)))
              (is (empty? @calls)))
            (let [old (start) attempt (start)]
              (is (false? (complete old)))
              (swap! now + 300000)
              (is (false? (complete attempt)))
              (is (empty? @calls)))
            (doseq [patch [{:scope nil} {:scope "openid email"}
                           {:scope (str (:scope google-response) " https://www.googleapis.com/auth/gmail.send")}
                           {:expires_in 0} {:token_type "other"} {:refresh_token "unrequested"}]]
              (reset! response (merge google-response patch))
              (is (false? (complete (start))))
              (is (nil? (current owner folder))))
            (is (every? map? @calls) "no identity requests without the exact scopes")
            (reset! response google-response)
            (is (false? (complete (start))) "a different subject at the same address")
            (is (nil? (current owner folder)))
            (with-redefs [google/gmail-account (fn [_ _] google-account)]
              (let [attempt (start)]
                (is (true? (complete attempt)))
                (is (false? (complete attempt)))
                (is (= (+ @now 900000) (:expires-at (current owner folder))))
                (is (nil? (current (random-uuid) folder)))
                (is (nil? (current owner (random-uuid))))
                (swap! now + 900000)
                (sweep!)
                (is (empty? @(:withdrawals mail)))
                (is (nil? (current owner folder))))
              (reset! response (assoc google-response :expires_in 3))
              (is (complete (start)))
              (is (= (+ @now 3000) (:expires-at (current owner folder))))
              (reset! active false)
              (is (nil? (current owner folder)))
              (reset! active true)
              (is (nil? (current owner folder)))
              (is (complete (start)))
              (is (:changed (change (assoc selection :action :remove))))
              (is (nil? (current owner folder))))
            (testing "disconnect during account checks wins even if the provider responds late"
              (let [entered (promise) release (promise)]
                (with-redefs [google/gmail-account (fn [_ _] (deliver entered true) (deref release 5000 nil) google-account)]
                  (let [attempt (start)
                        result (future (complete attempt))]
                    (is (= true (deref entered 5000 nil)))
                    (is (false? (complete attempt)))
                    (locking fence
                      (is (:changed (mail/change! host actor (assoc (dissoc selection :action) :connect false)))))
                    (deliver release true)
                    (is (false? (deref result 5000 nil)))
                    (is (nil? (current owner folder)))
                    (is (empty? @(:withdrawals mail))))))))))
      (finally (d/delete-database config)))))

(defn- proxy-request
  "Use the configured public Host and Origin through a loopback test proxy."
  [port path headers data]
  (with-open [socket (java.net.Socket. "127.0.0.1" (int port))]
    (.setSoTimeout socket 10000)
    (let [body (if data (pr-str data) "")
          request (str (if data "POST " "GET ") path " HTTP/1.1\r\nHost: desk.invalid\r\nConnection: close\r\n"
                       "Content-Type: application/edn\r\nContent-Length: " (count body) "\r\n"
                       headers "\r\n\r\n" body)]
      (.write (.getOutputStream socket) (.getBytes request "UTF-8"))
      (str/split (slurp (.getInputStream socket)) #"\r\n\r\n" 2))))

(deftest bad-account-setup-cannot-strand-room-workers
  (let [startup (future
                  (try
                    (server/serve! {:telegram-stores {:create identity}
                                    :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
                                    :account-offers [{:person "unpaired"}]} 0 identity)
                    (catch clojure.lang.ExceptionInfo _ :rejected)))]
    (try (is (= :rejected (deref startup 5000 :timeout)))
         (finally (future-cancel startup)))))

(deftest permanent-and-transient-refresh-errors
  (let [adapter (#'connection/account-offer
                 {:person (str (random-uuid)) :address (:address sample-mail)
                  :permission :mail-read :client-id "test" :client-secret "private"})
        status (atom 503)
        open! #((:open! adapter) "example" (constantly true))]
    (with-redefs [connector-http/request!
                  (fn [& _] {:status @status :body (json/write-value-as-bytes {:error "invalid_grant"})})]
      (is (thrown? Exception (open!)))
      (reset! status 400)
      (is (= {:retired? true} (open!))))))

(defn- calendar-gaps [running room & [person]]
  (let [now (java.time.Instant/ofEpochSecond (quot (System/currentTimeMillis) 1000))]
    (@(:calendar-gaps @running) room person {:from (str (.minusSeconds now 120))
                                 :until (str (.plusSeconds now 120)) :minutes 1})))

(deftest a-room-calendar-needs-its-own-decision
  (let [room (str (random-uuid))
        running (atom nil)
        answer (atom :id)
        opened (promise)
        release (promise)
        completed (promise)
        attempts (atom 0)
        owner #(str (:id (organization/account @% "ada@example.invalid")))
        account (fn [conn] {:person (owner conn) :provider :example :address "Scheduling"})
        login #(:token (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
        settings #(get-in (%1 "/observe" %2 {}) [:settings :calendars room 0])
        today (str (java.time.LocalDate/now java.time.ZoneOffset/UTC))
        request {:op :calendar :room room :date today}
        schedule #(get-in (%1 "/command" %2 request) [:schedule])
        transport (fn [selection now]
                    (let [first? (= 1 (swap! attempts inc))]
                      (when first?
                        (deliver opened selection)
                        (deref release 15000 nil))
                      {:observed now :from (- now 86400000) :until (+ now 86400000)
                       :events [{:id "one" :title (if first? "Stopped" "Design")
                                 :from now :until (+ now 60000)}]}))]
    (with-server
      (fn [post port]
        (let [ada (login post)
              command #(post "/command" ada (assoc % :command (str (random-uuid))))
              invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
              kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
              account! #(edn/read-string
                         (second (proxy-request port "/connections"
                                   (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada) %)))
              item #(first (get-in (post "/observe" ada {}) [:settings :personal :external-accounts]))
              connect! (fn []
                         (let [[headers body] (proxy-request port "/connections"
                                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada)
                                                {:action :connect :id (:id (item))})
                               cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))]
                           (is (str/includes? (first (proxy-request port (str "/connections/callback/example?" (:url (edn/read-string body)))
                                                      (str "Cookie: " cookie) nil)) "/connections/connected"))))
              change #(post "/room-calendar" %1 %2)
              start #(change ada {:room room :label "Design team" :revision (:revision (item))})]
          (is (= room (get-in (post "/command" ada {:op :create-room :command room :title "Operations"}) [:receipt :id])))
          (is (nil? (:revision (settings post ada))))
          (connect!)
          (is (nil? (schedule post ada)))
          (is (zero? @attempts))
          (let [data {:room room :label "Design team" :revision (:revision (item))}]
            (is (:error (change ada (assoc data :calendar "other"))))
            (is (:error (change kim data)))
            (reset! answer (constantly ""))
            (is (= :declined (:error (start))))
            (is (zero? @attempts))
            (reset! answer (fn [{:keys [review id]}]
                             (is (= ["team-calendar-v1" "planning" "Design team" "Operations" true]
                                    ((juxt :action :calendar :label :room :titles?) review)))
                             id))
            (let [schedule! @#'calendar/schedule!]
              (with-redefs [calendar/schedule! (fn [workers refresh!]
                                                 (schedule! workers #(do (refresh!) (deliver completed true))))]
                (is (:changed (start)))))
            (is (= {:calendar "planning" :titles? true} (deref opened 5000 nil)))
            (let [stop {:room room :label "Design team" :stop (:sharing (settings post ada))}]
              (is (:changed (change ada stop)))
              (is (nil? (schedule post ada)))
              (is (:changed (start)))
              (let [view (post "/observe" ada {})]
                (when-not (get-in view [:settings :calendars room 0 :observed])
                  (is (get-in (post "/observe" ada {:cursor (:cursor view)}) [:settings :calendars room 0 :observed]))))
              (deliver release true)
              (is (true? (deref completed 5000 false)))
              (is (:error (change ada stop))))
            (let [overview {:op :calendar-overview :rooms [room] :date today}]
              (is (:error (get-in (post "/observe" kim {:activity overview}) [:activity :data])))
              (is (= ["Design"] (mapv :title (get-in (post "/observe" ada {:activity overview})
                                                    [:activity :data :schedule :events])))))
            (is (= :denied (:error (post "/command" kim request))))
            (is (:receipt (command {:op :add-member :room room :person (get-in invite [:receipt :id])})))
            (is (nil? (settings post kim)))
            (is (= ["Design"] (mapv :title (:events (schedule post kim)))))
            (is (= :complete (:status (calendar-gaps running room))))
            (is (not (re-find #"Scheduling|planning" (pr-str (schedule post kim)))))
            (testing "the schedule expires while assembling the rest of the timeline"
              (let [elapsed (atom 0) fresh? @#'calendar/fresh? project calendar/project]
                (with-redefs [calendar/fresh? (fn [snapshot now] (fresh? snapshot (+ now @elapsed)))
                              calendar/project (fn [& args]
                                                 (let [view (apply project args)]
                                                   (reset! elapsed 600001)
                                                   view))]
                  (is (= {:status :unknown} (calendar-gaps running room)))
                  (reset! elapsed 0)
                  (is (= :changed (:error (post "/command" kim request)))))))
            (reset! answer :id)
            (is (:changed (change ada (assoc data :label "Support"))))
            (let [settings2 #(get-in (post "/observe" ada %) [:settings :calendars room 1])
                  first-view (post "/observe" ada {})
                  support (get-in first-view [:settings :calendars room 1])]
              (when-not (:observed support)
                (is (:observed (settings2 {:cursor (:cursor first-view)}))))
              (let [events (:events (schedule post kim))]
                (is (= #{"Design team" "Support"} (set (map :calendar-label events))))
                (is (= 2 (count (distinct (map :id events))))))
              (is (:error (change ada {:room room :label "Design team" :stop (:sharing support)})))
              (is (:changed (change ada {:room room :label "Support" :stop (:sharing support)})))
              (is (= ["Design team"] (mapv :calendar-label (:events (schedule post kim))))))
            (is (:error (change kim {:room room :label "Design team" :stop (:sharing (settings post ada))})))
            (is (:changed (account! (assoc (select-keys (item) [:id :revision]) :action :remove))))
            (is (nil? (schedule post kim)))
            (is (= {:status :unknown} (calendar-gaps running room)))
            (reset! answer :id)
            (connect!)
            (is (:error (change ada data)))
            (is (nil? (schedule post kim)))
            (is (:changed (start)))
            (is (:receipt (command {:op :transfer :room room :person (get-in invite [:receipt :id])})))
            (is (nil? (schedule post kim)))
            (is (nil? (settings post kim)))
            (is (:receipt (post "/command" kim {:op :transfer :room room :command (str (random-uuid))
                                                :person (get-in (post "/observe" ada {}) [:settings :personal :id])})))
            (is (nil? (schedule post ada)))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/workspace/calendar.cjs" (str port) today room "review")]
                (is (zero? exit) err)
                (is (nil? (schedule post ada)))))
            (is (:changed (start)))
            (let [home (:id (first (filter :personal? (:directory (post "/observe" ada {})))))
                  offer (get-in (post "/observe" ada {}) [:settings :calendars home 0])
                  private (assoc (select-keys offer [:revision :account]) :room home)]
              (is (false? (:password? offer)))
              (reset! answer (constantly ""))
              (is (= :declined (:error (change ada (assoc private :confirm "correct horse")))))
              (reset! answer (fn [{:keys [review id]}]
                               (is (= ["personal-calendar-v1" home "primary" "Scheduling"]
                                      ((juxt :action :room-id :calendar :address) review)))
                               id))
              (is (:changed (change ada private)))
              (let [current #(get-in (post "/observe" ada {}) [:settings :calendars home 0])
                    invite {:room home :account (:account offer) :allow-gaps (:sharing (current))}]
                (reset! answer (constantly ""))
                (is (= :declined (:error (change ada (assoc invite :confirm "correct horse")))))
                (reset! answer (fn [{:keys [review id]}]
                                 (is (= ["personal-gaps-v1" home "primary" "Scheduling"]
                                        ((juxt :action :room-id :calendar :address) review)))
                                 id))
                (is (:changed (change ada invite)))
                (is (string? (:gap-grant (current)))))))))
      {:test-host running :origin "https://desk.invalid" :authority "desk.invalid"
       :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
       :organization-id (random-uuid) :review-setup (paired answer)
       :calendar-setup (fn [conn] {room {"Design team" {:calendar "planning" :titles? true :connection (account conn)}
                                         "Support" {:calendar "support" :titles? true :connection (account conn)}}})
       :account-setup (fn [conn]
                        [(assoc (account conn) :permission :calendar-read :binding 1
                                :accepts-calendar? #{"planning" "support"} :personal-calendar "primary" :callback-state identity
                                :begin (fn [_ state] {:url state})
                                :complete! (fn [& _] {:subject "team" :credential "private"})
                                :open! (fn [_ _] {:subject "team" :transport transport}))])
       :again (fn [post _]
                (let [ada (login post)]
                  (is (:revision (settings post ada)))
                  (is (not-any? :sharing (mapcat val (get-in (post "/observe" ada {}) [:settings :calendars]))))
                  (is (nil? (:sharing (settings post ada))))
                  (is (nil? (schedule post ada)))))})))

(deftest common-gaps-need-each-members-permission
  (let [running (atom nil)]
    (with-server
      (fn [post _]
        (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" token (assoc % :command (str (random-uuid))))
              ada (get-in (post "/observe" token {}) [:settings :personal :id])
              invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
              kim (get-in invite [:receipt :id])
              room (get-in (command {:op :create-room :title "Operations"}) [:receipt :id])
              member! #(is (:receipt (command {:op % :room room :person kim})))
              db (:organization @running)
              home #(str (organization/home @db (parse-uuid %)))
              reviews (atom [])
              approve (fn [{:keys [review id]}] (swap! reviews conj review) id)
              account (fn [actor] {:account actor :revision 1 :calendar "primary"
                                   :connection {:person actor :address "private" :provider :example}})
              now 1799020800000
              service (calendar/service
                        (assoc @running :wake! (fn [_]) :reviewers {ada approve kim approve} :reviewing (atom #{})
                               :external-accounts
                               {:personal-calendars #(vector (account %))
                                :current (fn [target] {:subject (:person target) :revision 1})
                                :transport (fn [{:keys [person]} _ _]
                                             (fn [_ _]
                                               (let [start (+ now (if (= person ada) 0 3600000))]
                                                 {:observed now :from now :until (+ now 86400000)
                                                  :events [{:from start :until (+ start 1800000) :title "Private"}]})))})
                        {} nil (fn []) (constantly now))
              setting #(get-in ((:settings service) %) [(home %) 0])
              change (fn [actor data] ((:change! service) actor (constantly true)
                                       (merge {:account actor :room (home actor)} data)))
              allow #(change % {:target room :allow-gaps (:sharing (setting %))})
              check (fn [actor handles]
                      ((:gaps service) room actor {:from "2027-01-04T00:00Z" :until "2027-01-04T02:00Z"
                                                   :with handles :minutes 30}))
              shared #(check ada ["@kim"])]
          (is (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"})))
          (with-open [_ (:service service)]
            (let [jobs (atom [])]
              (with-redefs [calendar/schedule! (fn [_ refresh!] (swap! jobs conj refresh!) nil)]
                (doseq [actor [ada kim]]
                  (is (:changed (change actor {:revision 1})))))
              (doseq [refresh! @jobs] (refresh!)))
            (is (:error (allow kim)))
            (member! :add-member)
            (is (:error (change ada {:target (home ada) :allow-gaps (:sharing (setting ada))})))
            (is (:changed (allow ada)))
            (is (= ["group-gaps-v1" room "Operations"] ((juxt :action :room-id :room) (last @reviews))))
            (is (= {:status :unknown} (shared)))
            (is (:changed (change kim {:allow-gaps (:sharing (setting kim))})))
            (is (= {:status :unknown} (shared)))
            (is (:changed (allow kim)))
            (let [result (shared)]
              (is (= [["2027-01-04T00:30:00Z" "2027-01-04T01:00:00Z"]
                      ["2027-01-04T01:30:00Z" "2027-01-04T02:00:00Z"]] (:gaps result)))
              (is (= #{:status :observed :gaps} (set (keys result))))
              (is (= result (check kim ["@ada"])))
              (is (nil? ((:events service) room {:from now :until (inc now)}))))
            (doseq [others [["@kim" "@unknown"] ["@ada"] ["@kim" "@kim"] []]]
              (is (= {:status :unknown} (check ada others))))
            (with-redefs [calendar/project (constantly {:unavailable? true})]
              (is (= {:status :unknown} (shared))))
            (let [stop {:target room :stop-gaps (get-in (setting kim) [:gap-rooms room])}]
              (is (:changed (change kim stop)))
              (is (= {:status :unknown} (shared)))
              (is (string? (:gap-grant (setting kim))))
              (is (:changed (allow kim)))
              (is (:error (change kim stop))))
            (is (:changed (change kim {:stop-gaps (:gap-grant (setting kim))})))
            (is (nil? (:gap-grant (setting kim))))
            (is (= :complete (:status (shared))))
            (member! :remove-member)
            (member! :add-member)
            (is (= {:status :unknown} (shared)))
            (is (empty? (:gap-rooms (setting kim))))
            (is (:changed (allow kim)))
            (is (= :complete (:status (shared))))
            (is (:changed (change kim {:stop (:sharing (setting kim))})))
            (is (= {:status :unknown} (shared))))))
      {:test-host running})))

(deftest personal-calendar-belongs-to-my-assistants
  (let [running (atom nil)
        opened (promise)
        listing (atom [{:name "Design" :calendar "provider-secret-id"}])
        login #(:token (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
        home #(some (fn [r] (when (:personal? r) (:id r))) (:directory (%1 "/observe" %2 {})))
        view #(get-in (%1 "/observe" %2 {:activity %3}) [:activity :data :schedule])]
    (with-server
      (fn [post port]
        (let [ada (login post)
              invite (post "/command" ada {:op :add-person :command (str (random-uuid))
                                           :role "admin" :name "Eve" :email "other@example.invalid"})
              eve (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
              room (home post ada)
              shared (str (random-uuid))
              scope {:op :calendar :room room}
              choices #(get-in (post "/observe" ada {}) [:settings :calendars room])
              choice #(first (choices))
              accounts #(get-in (post "/observe" ada {}) [:settings :personal :external-accounts])
              account! #(proxy-request port "/connections"
                          (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada) %)
              connect! (fn [address]
                         (let [template (first (filter :add? (accounts)))
                               [headers body] (account! {:action :connect :id (:id template)
                                                        :address address :confirm "correct horse"})
                               cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))]
                           (is (str/includes? (first (proxy-request port
                                                      (str "/connections/callback/example?" (:url (edn/read-string body)))
                                                      (str "Cookie: " cookie) nil)) "/connections/connected"))))]
          (is (and (string? eve) (some? (home post eve)) (not= room (home post eve))))
          (connect! "ada@example.invalid")
          (is (:password? (choice)))
          (is (nil? (view post ada scope)))
          (is (nil? (get-in (post "/observe" eve {}) [:settings :calendars])))
          (let [data (assoc (select-keys (choice) [:account :revision]) :room room)
                start (assoc data :confirm "correct horse")]
            (is (= :login (:error (post "/room-calendar" ada data))))
            (is (:error (post "/room-calendar" ada (assoc start :room (home post eve)))))
            (is (:error (post "/room-calendar" eve (assoc start :confirm "second admin"))))
            (is (:error (post "/room-calendar" ada (assoc start :calendar "other"))))
            (let [find! (assoc data :discover? true)
                  found (post "/room-calendar" ada find!)
                  other (assoc start :choice (get-in found [:choices 0 :choice]))]
              (is (= ["Design"] (mapv :name (:choices found))))
              (is (not (str/includes? (pr-str (choices)) "Design")))
              (is (not (str/includes? (pr-str found) "provider-secret-id")))
              (is (:error (post "/room-calendar" eve find!)))
              (is (:error (post "/room-calendar" ada (assoc find! :revision "old"))))
              (is (:error (post "/room-calendar" ada (assoc other :choice "provider-secret-id"))))
              (is (= :login (:error (post "/room-calendar" ada (dissoc other :confirm)))))
              (let [saved @listing]
                (swap! listing assoc-in [0 :name] "Renamed")
                (let [fresh (first (:choices (post "/room-calendar" ada find!)))]
                  (is (= (:source-key fresh) (get-in found [:choices 0 :source-key])))
                  (is (not= (:choice fresh) (:choice other))))
                (is (:error (post "/room-calendar" ada other)))
                (reset! listing [])
                (is (:error (post "/room-calendar" ada other)))
                (reset! listing saved)))
            (is (not (realized? opened)))
            (if (Boolean/getBoolean "simmis.test.room-mail")
              (let [command #(post "/command" ada (merge {:room shared :command (str (random-uuid))} %))]
                (is (:receipt (post "/command" ada {:op :create-room :command shared :title "Operations"})))
                (is (:receipt (command {:op :add-member :person (get-in invite [:receipt :id])})))
                (is (:receipt (command {:op :add-agent :basis 0 :handle "mira" :name "Mira"
                                        :persona "secretary" :policy "contextual"})))
                (is (:receipt (command {:op :set-room-model :basis 0 :route "rehearsal"})))
                (let [{:keys [exit err]} (shell/sh "node" "test/workspace/calendar.cjs" (str port) "" room "private")]
                  (is (zero? exit) err))
                (is (nil? (view post ada scope))))
              (do (is (:changed (post "/room-calendar" ada start)))
                  (is (some? (deref opened 5000 nil)))
                  (is (:changed (post "/room-calendar" ada (assoc (dissoc data :revision) :stop (:sharing (choice))))))))
            (is (= {:private? true :calendar "primary" :titles? true} (deref opened 5000 nil)))
            (is (:changed (post "/room-calendar" ada start)))
            (let [listing (post "/observe" ada {})]
              (when-not (get-in listing [:settings :calendars room 0 :observed])
                (post "/observe" ada {:cursor (:cursor listing)})))
            (doseq [request [scope {:op :calendar-overview :rooms [room]}]]
              (is (= ["Personal appointment"] (mapv :title (:events (view post ada request)))))
              (is (nil? (view post eve request))))
            (is (nil? (:schedule (post "/command" ada scope))))
            (let [actor (get-in (post "/observe" ada {}) [:settings :personal :id])
                  check #(calendar-gaps running room actor)
                  target (dissoc data :revision)
                  grant (assoc target :allow-gaps (:sharing (choice)))
                  allow! #(post "/room-calendar" ada (assoc grant :confirm "correct horse"))]
              (is (= {:status :unknown} (check)))
              (is (= :login (:error (post "/room-calendar" ada grant))))
              (is (:error (post "/room-calendar" eve (assoc grant :confirm "second admin"))))
              (is (:changed (allow!)))
              (let [gaps (check)
                    stop (assoc target :stop-gaps (:gap-grant (choice)))]
                (is (= :complete (:status gaps)))
                (is (= #{:status :observed :gaps} (set (keys gaps))))
                (is (not (re-find #"Personal appointment|example.invalid" (pr-str gaps))))
                (is (= {:status :unknown} (calendar-gaps running room)))
                (is (:changed (post "/room-calendar" ada stop)))
                (is (= {:status :unknown} (check)))
                (is (= "Personal appointment" (get-in (view post ada scope) [:events 0 :title])))
                (is (:changed (allow!)))
                (is (:error (post "/room-calendar" ada stop)))
                (is (= :complete (:status (check))))))
            (connect! "work@example.invalid")
            (let [work (first (filter #(= "work@example.invalid" (:address %)) (choices)))
                  remove! (fn [offer]
                            (is (:changed (edn/read-string
                                           (second (account! {:action :remove :id (:account offer)
                                                              :revision (:revision offer)}))))))]
              (is (:changed (post "/room-calendar" ada
                              (assoc (select-keys work [:account :revision]) :room room :confirm "correct horse"))))
              (let [listing (post "/observe" ada {})]
                (when-not (every? :observed (get-in listing [:settings :calendars room]))
                  (post "/observe" ada {:cursor (:cursor listing)})))
              (let [events (:events (view post ada scope))]
                (is (= #{"ada@example.invalid" "work@example.invalid"} (set (map :calendar-label events))))
                (is (= 2 (count (distinct (map :id events))))))
              (let [choice (get-in (post "/room-calendar" ada (assoc data :discover? true)) [:choices 0 :choice])
                    extra (assoc start :choice choice)]
                (is (:error (post "/room-calendar" ada (assoc extra :account (:account work) :revision (:revision work)))))
                (is (:changed (post "/room-calendar" ada extra)))
                (let [v (post "/observe" ada {})
                      item (first (filter #(= (:account data) (:account %)) (get-in v [:settings :calendars room])))]
                  (when-not (get-in item [:additional 0 :observed])
                    (post "/observe" ada {:cursor (:cursor v)})))
                (let [item (first (filter #(= (:account data) (:account %)) (choices)))
                      secondary (first (:additional item))
                      actor (get-in (post "/observe" ada {}) [:settings :personal :id])
                      allow (assoc (select-keys extra [:room :account :choice :confirm])
                                   :allow-gaps (:sharing secondary))
                      now (java.time.Instant/ofEpochSecond (quot (System/currentTimeMillis) 1000))
                      request {:from (str now) :until (str (.plusSeconds now 3600)) :minutes 1}
                      check #(@(:calendar-gaps @running) room actor request)
                      second? #(= "Design review" (get-in % [:events 0 :title]))
                      project calendar/project]
                  (is (nil? (:gap-grant secondary)))
                  (is (:error (post "/room-calendar" ada (assoc allow :allow-gaps (:sharing item)))))
                  (is (:changed (post "/room-calendar" ada allow)))
                  (with-redefs [calendar/project
                                (fn [snapshot interval t]
                                  (if (second? snapshot) {:unavailable? true} (project snapshot interval t)))]
                    (is (= {:status :unknown} (check))))
                  ;; Monday's date blocks the early Tokyo window, even though
                  ;; those hours fall on Sunday in UTC.
                  (with-redefs [calendar/project
                                (fn [snapshot _ t]
                                  {:observed t
                                   :events (if (second? snapshot)
                                             [{:all-day? true :from 1799020800000 :until 1799107200000}]
                                             [])})]
                    (let [result (@(:calendar-gaps @running) room actor
                                   {:from "2027-01-04" :until "2027-01-06" :minutes 30
                                    :working_hours {:zone "Asia/Tokyo" :start "07:00" :end "09:00"}})]
                      (is (= [["2027-01-05T07:00+09:00" "2027-01-05T09:00+09:00"]] (:gaps result)))))
                  (with-redefs [calendar/project
                                (fn [snapshot {:keys [from]} t]
                                  {:observed t
                                   :events (mapv (fn [i] (let [start (+ from (* 60000 i))]
                                                           {:from start :until (+ start 60000)}))
                                                 (if (second? snapshot) [1 5 9] [3 7 11]))})]
                    (let [result (check)]
                      (is (:more? result))
                      (is (= 5 (count (:gaps result))))
                      (is (= [(str now) (str (.plusSeconds now 60))] (first (:gaps result))))))
                  (is (:changed (post "/room-calendar" ada (assoc (dissoc allow :allow-gaps :confirm)
                                                                  :stop (:sharing secondary)))))
                  (is (:error (post "/room-calendar" ada allow))))
                ;; The fixture renames Design to Studio on the first refresh.
                (let [fresh (get-in (post "/room-calendar" ada (assoc data :discover? true)) [:choices 0 :choice])]
                  (is (:changed (post "/room-calendar" ada (assoc extra :choice fresh))))
                  (is (:error (post "/room-calendar" ada (assoc extra :choice fresh)))))
                (is (nil? (view post eve scope)))
                (is (nil? (:schedule (post "/command" ada scope)))))
              (remove! data)
              (is (= {:status :unknown}
                     (calendar-gaps running room (get-in (post "/observe" ada {}) [:settings :personal :id]))))
              (is (= ["work@example.invalid"] (mapv :calendar-label (:events (view post ada scope)))))
              (remove! work))
            (is (nil? (choice)))
            (is (nil? (view post ada scope)))
            (is (:error (post "/room-calendar" ada start))))))
      {:test-host running :origin "https://desk.invalid" :authority "desk.invalid"
       :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
       :organization-id (random-uuid)
       :account-setup
       (fn [conn]
         (let [base {:person (str (:id (organization/account @conn "ada@example.invalid")))
                     :provider :example :permission :calendar-read :label "Example" :description "Calendar"}]
           [(assoc base :for-address
              (fn [address]
                (merge base
                  {:address address
                   :personal-calendar "primary" :calendar-list? true :binding 1 :callback-state identity
                   :begin (fn [_ state] {:url state})
                   :complete! (fn [& _] {:subject address :credential "private"})
                   :open! (fn [_ _]
                            {:subject address
                             :transport (fn
                                          ([] @listing)
                                          ([selection now]
                                           (deliver opened selection)
                                           (when (= "provider-secret-id" (:calendar selection))
                                             (swap! listing assoc-in [0 :name] "Studio"))
                                           {:observed now :from (- now 864000000) :until (+ now 864000000)
                                            :calendar-name (get-in @listing [0 :name])
                                            :events [{:id "one" :title (if (= "primary" (:calendar selection))
                                                                          "Personal appointment" "Design review")
                                                      :from now :until (+ now 60000)}]}))})})))]))})))

(deftest private-external-permissions
  (let [answer (atom (constantly "")) calls (atom []) saved (atom nil)
        response (atom (assoc google-response :refresh_token "private-refresh"))
        login #(:token (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
        settings #(get-in (%1 "/observe" %2 {}) [:settings :personal :external-accounts])
        change (fn [port token data]
                 (proxy-request port "/connections"
                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " token) data))
        action (fn [port token data] (edn/read-string (second (change port token data))))
        offers (fn [conn]
                 (mapv (fn [permission]
                         (#'connection/account-offer
                          {:person (str (:id (organization/account @conn "ada@example.invalid")))
                           :permission permission :address (:address sample-mail)
                           :client-id (name permission) :client-secret "test-secret"}))
                       [:mail-read :mail-send :calendar-read :drive-read]))]
    (with-redefs [connection/exchange! (fn [params] (swap! calls conj params) @response)
                  google/gmail-token-reader (:reader (google-fixture response calls))]
      (with-server
        (fn [post port]
          (let [owner (login post)
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :name "Eve" :email "other@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                items (settings post owner)
                data {:action :connect :id (:id (first items))}
                start (fn []
                        (let [[headers body] (change port owner data)
                              url (:url (edn/read-string body))]
                          (is (str/includes? url "access_type=offline"))
                          (is (str/includes? url "gmail.readonly"))
                          (is (not (str/includes? url "gmail.send")))
                          [(second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                           (second (re-find #"[?&]state=([^&]+)" url))]))
                finish (fn [[cookie state]]
                         (first (proxy-request port (str "/connections/callback/google?code=one&state=" state)
                                               (str "Cookie: " cookie) nil)))]
            (is (= 4 (count items)))
            (is (some? other))
            (is (nil? (settings post other)))
            (is (= :denied (:error (action port other data))))
            (is (= :declined (:error (action port owner data))))
            (reset! answer (fn [{:keys [id review]}]
                             (is (= "external-account-v1" (:action review)))
                             (is (= (:address sample-mail) (:address review)))
                             id))
            (is (= :denied (:error (action port owner (assoc data :scope "extra")))))
            (let [old (start) attempt (start)]
              (is (str/includes? (finish old) "/connections/failed"))
              (is (str/includes? (finish [(first attempt) (second old)]) "/connections/failed"))
              (is (empty? @calls))
              (is (str/includes? (finish attempt) "/connections/connected"))
              (is (str/includes? (finish attempt) "/connections/failed"))
              (is (= 3 (count @calls))))
            (let [items (settings post owner)]
              (is (= 1 (count (filter :revision items))))
              (is (not (re-find #"private-refresh|synthetic-access|test-secret|:subject" (pr-str items))))
              (reset! saved (select-keys (first items) [:id :revision])))
            (post "/logout" owner {})))
        {:account-setup offers :review-setup (paired answer)
         :origin "https://desk.invalid" :authority "desk.invalid"
         :organization-id (random-uuid) :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
         :again
         (fn [post port]
           (let [owner (login post)
                 check! #(action port owner (assoc @saved :action :check))]
             (is (= @saved (select-keys (first (settings post owner)) [:id :revision])))
             (reset! response google-response)
             (is (= (:revision @saved) (:checked (check!))))
             (is (= "private-refresh" (:refresh_token (last (filter map? @calls)))))
             (reset! response (update google-response :scope str " https://www.googleapis.com/auth/gmail.send"))
             (is (:error (check!)))
             (reset! response google-response)
             (is (:error (check!)))
             (is (not-any? :revision (settings post owner)))))}))))

(deftest connector-permissions-are-independent
  (let [owner (random-uuid) actor (str owner)
        root (.toFile (Files/createTempDirectory "connections" (make-array FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        live (atom true)]
    (try
      (with-mail-organization config owner (random-uuid)
        (fn [host _]
          (let [host (assoc host :organization-id (random-uuid) :origin "https://desk.invalid" :wake! identity)
                retired (atom false)
                used (atom [])
                adapter {:person actor :provider :example :address "Team 73" :binding 1 :callback-state identity
                         :begin (fn [_ state] {:url state})
                         :complete! (fn [_ state _ query _]
                                      (when (= state query) {:subject "73" :credential "example"}))
                         :open! (fn [secret _]
                                  (swap! used conj secret)
                                  (if @retired
                                    (do (reset! live false) {:retired? true})
                                    {:subject "73" :transport :local :credential "rotated"}))}
                offers [(assoc adapter :permission :read) (assoc adapter :permission :post)]
                {:keys [change! finish! settings revision transport]} (external/service host root key offers)
                start #(change! actor (fn [] @live) {:id (:id (nth (settings actor) %)) :action :connect})
                finish #(finish! "/connections/callback/example" (:cookie %) (:url %))
                target (assoc (first offers) :subject "73")]
            (let [attempt (start 0)]
              (reset! live false)
              (is (false? (finish attempt)))
              (reset! live true)
              (is (false? (finish attempt))))
            (is (finish (start 0)))
            (is (finish (start 1)))
            (let [[read post] (settings actor)
                  remove! #(change! actor (constantly true) (assoc (select-keys read [:id :revision]) :action :remove))]
              (is (= :local (transport target (:revision read) (constantly true))))
              (let [reopened (external/service host root key offers)]
                (is (= :local ((:transport reopened) target (:revision read) (constantly true))))
                (is (= ["example" "rotated"] @used)))
              (is (nil? (revision (assoc target :subject "other"))))
              (is (nil? (revision (assoc target :provider :other))))
              (is (thrown? Exception (transport target (:revision post) (constantly true))))
              (is (:changed (remove!)))
              (is (= post (second (settings actor))))
              (is (finish (start 0)))
              (is (thrown? Exception (remove!)))
              (is (not= (:revision read) (revision target)))
              (reset! retired true)
              (is (thrown? Exception (transport target (revision target) #(deref live))))
              (is (nil? (revision target)) "Cancellation cannot preserve a retired grant")
              (reset! live true)
              (is (finish (start 0)))
              (let [changed (external/service host root key (assoc-in offers [0 :binding] 2))]
                (is (nil? ((:revision changed) target)))
                (is (nil? ((:revision (external/service host root key offers)) target))))))))
      (finally
        (d/delete-database config)
        (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest workspace-permission-checks-only-request-metadata
  (let [calls (atom [])]
    (with-redefs [google/fixed-reader
                  (fn [origin pattern token!]
                    (fn [path params _]
                      (is (= "https://www.googleapis.com" origin))
                      (is (= "temporary" (token!)))
                      (is (re-matches pattern path))
                      (swap! calls conj [path params])
                      (json/write-value-as-bytes {:kind "calendar#events" :id "root-id"})))]
      (doseq [permission [:calendar-read :drive-read]] (google/workspace-check! "temporary" permission))
      (is (= [["/calendar/v3/calendars/primary/events" {:fields "kind" :maxResults 1}]
              ["/drive/v3/files/root" {:fields "id"}]] @calls)))))

(deftest connected-mail-sync
  (let [owner (random-uuid) actor (str owner)
        root (.toFile (Files/createTempDirectory "connected" (make-array FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        opened (atom []) before (atom (fn []))]
    (try
      (with-mail-organization config owner (random-uuid)
        (fn [host _]
          (let [h (assoc host :origin "https://desk.invalid" :wake! identity
                         :organization-id (random-uuid) :mail-root root :mail-key key)
                adapter {:person actor :address (:address sample-mail) :provider :google :permission :mail-read
                         :binding ["test"] :callback-state identity :begin (fn [_ state] {:url state})
                         :complete! (fn [_ expected _ query valid?]
                                      (when (and (valid?) (= expected query))
                                        {:subject google-account :credential "private-value"}))
                         :open! (fn [secret valid?]
                                  (is (= secret "private-value"))
                                  (is (valid?))
                                  {:subject google-account :transport :authorized})}
                {:keys [settings change! finish!] :as accounts} (external/service h root key [adapter])
                item #(first (settings actor))
                connect! #(let [{:keys [url cookie]} (change! actor (constantly true) {:action :connect :id (:id (item))})]
                            (is (finish! "/connections/callback/google" cookie url)))
                remove! #(change! actor (constantly true) (assoc (select-keys (item) [:id :revision]) :action :remove))
                offer (assoc (select-keys sample-mail [:address :provider :folder :google-account])
                             :file (str (io/file root "copy")) :sync {:connection true})]
            (with-open [m (mail/service h {actor [offer]} identity)]
              (let [h (assoc h :mail m :external-accounts accounts
                             :refresh-mail! (fn [offer _ allowed? _]
                                              (is (= :authorized (:reader offer)))
                                              (@before)
                                              (when (allowed?) (swap! opened conj true))))
                    host (assoc h :mail-sync (sync/service h (constantly 1)))
                    id (str (get-in m [:sources actor 0 :id]))
                    tick (get-in host [:mail-sync :tasks [actor id] :tick!])
                    status #(first (mail/settings host actor))
                    start #(sync/change! host actor (constantly true) (select-keys (status) [:selection :revision]))]
                (is (:changed (mail/change! host actor {:selection id :connect true})))
                (is (:error (start)))
                (connect!)
                (tick)
                (is (empty? @opened))
                (is (:changed (start)))
                (reset! before remove!)
                (tick)
                (is (empty? @opened))
                (connect!)
                (is (nil? (get-in (status) [:sync :id])))
                (tick)
                (is (empty? @opened))
                (reset! before (fn []))
                (is (:changed (start)))
                (tick)
                (is (= [true] @opened))
                (is (not-any? #(str/includes? (slurp %) "private-value") (filter #(.isFile %) (file-seq root)))))))))
      (finally
        (d/delete-database config)
        (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(defn- exercise-shared-reply! [post port owner kim path answer sent]
  (let [target (dissoc path :conversations)
        read! #(get-in (post "/observe" % {:windows {"tab" path}}) [:room-mail :panes "tab"])
        basis #(:version (:suggestion (read! kim)))
        propose #(post "/mail-reply" kim (assoc target :action :suggest :index 0 :text % :basis (basis)))
        call #(assoc target :action :send-shared :basis (basis) :to "sam@example.invalid")
        send! #(post "/mail-send" owner %)
        initial (assoc target :action :suggest :index 0 :basis nil :text "Let's meet")]
    (is (nil? (:sender (read! kim))))
    (is (= :gmail (get-in (read! owner) [:sender :via])))
    (is (= :invalid (:error (post "/mail-reply" kim (assoc initial :to "sam@example.invalid")))))
    (is (= :invalid (:error (post "/mail-reply" kim (assoc initial :index 1)))))
    (is (:changed (post "/mail-reply" kim initial)))
    (is (= :stale (:error (post "/mail-reply" owner initial))))
    (is (= :denied (:error (post "/mail-send" kim (call)))))
    (is (= :denied (:error (send! (assoc (call) :text "Replacement")))))
    (is (not (str/includes? (pr-str (post "/observe" owner {:rooms [(:room path)]})) "Let's meet")))
    (let [attempt (call)]
      (reset! answer (fn [{:keys [id review]}]
                       (is (= "Kim" (:suggested-by review)))
                       (is (= "mail-send-shared-v1" (:action review)))
                       (is (:changed (propose "Changed")))
                       (is (:changed (propose "Let's meet")))
                       id))
      (is (= :changed (:error (send! attempt))))
      (is (= :denied (:error (send! attempt))))
      (is (empty? @sent)))
    (reset! answer (constantly ""))
    (is (= :declined (:error (send! (call)))))
    (is (empty? @sent))
    (reset! answer :id)
    (let [attempt (call)]
      (if (Boolean/getBoolean "simmis.test.room-mail")
        (let [{:keys [exit err]} (shell/sh "node" "test/shared-reply.cjs" (str port))]
          (is (zero? exit) err))
        (do
          (is (:accepted (send! attempt)))
          (is (:changed (propose "Uncertain submission")))
          (is (= :unknown (:error (send! (call)))))))
      (is (= 2 (count @sent)))
      (is (= (if (Boolean/getBoolean "simmis.test.room-mail") "Thursday works" "Let's meet")
             (:text (first @sent))))
      (is (= "Uncertain submission" (:text (second @sent))))
      (let [{:keys [selection delivery]} (first (get-in (post "/observe" owner {}) [:settings :personal :mail]))]
        (is (= :unknown (:outcome delivery)))
        (is (:changed (post "/mail-send" owner {:action :resolve :selection selection :attempt (:attempt delivery)}))))
      (is (= :denied (:error (send! attempt))))
      (is (= 2 (count @sent)))
      (is (= ["a" "personal@example.invalid" "sam@example.invalid"]
             ((juxt :id :from :to) (first @sent))))
      (is (nil? (get-in (read! kim) [:suggestion :text])))
      (is (not (str/includes? (pr-str (read! kim)) "sam@example.invalid")))
      (is (= :stale (:error (post "/mail-reply" kim initial)))))))

(defn- exercise-gmail-sharing! [post port owner room data read! answer sent]
  (let [ask #(post "/google/share" owner %)
        prompts (atom [])
        approve (fn [{:keys [id review]}] (swap! prompts conj review) id)
        command #(post "/command" owner (assoc % :command (str (random-uuid))))
        invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
        kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
        member #(command {:op % :room room :person (get-in invite [:receipt :id])})
        latest {:room room :conversations true}
        page #(get-in (post "/observe" kim {:windows {"tab" %}}) [:room-mail :panes "tab"])
        rows #(:rows (page latest))
        preview (fn [choice]
                  (let [request (assoc-in (:request data) [:preview] (assoc choice :room room))
                        request (cond-> request (:scope choice) (dissoc :thread))]
                    {:request request :head (:head (read! request))}))]
    (reset! answer approve)
    (is (= :denied (:error (ask (preview {:scope :folder})))))
    (is (= :denied (:error (ask (preview {:message "a" :audience :members})))))
    (is (empty? @prompts))
    (reset! answer (fn [p] (if (= "gmail-prepare-v1" (get-in p [:review :action])) (:id p) "")))
    (is (= :declined (:error (ask data))))
    (reset! answer (fn [p]
                     (when (= "gmail-share-v1" (get-in p [:review :action]))
                       (is (:receipt (member :add-member))))
                     (:id p)))
    (is (= :changed (:error (ask data))))
    (is (nil? (rows)))
    (is (= :denied (:error (ask data))))
    (reset! answer approve)
    (if (Boolean/getBoolean "simmis.test.room-mail")
      (let [{:keys [exit err]} (shell/sh "node" "test/gmail-share.cjs" (str port))]
        (is (zero? exit) err))
      (is (:shared (ask (preview {:message "a"})))))
    (is (= ["gmail-prepare-v1" "gmail-share-v1"] (mapv :action @prompts)))
    (is (apply = (map :pair @prompts)))
    (is (= ["Private agenda"] (mapv :text (:messages (last @prompts)))))
    (is (= 2 (count (:readers (last @prompts)))))
    (is (= [1] (mapv :count (rows))))
    (let [path (assoc latest :selection (:selection (first (rows))))]
      (is (= ["Private agenda"] (mapv :text (:messages (page path)))))
      (exercise-shared-reply! post port owner kim path answer sent)
      (reset! answer approve)
      (is (:shared (ask (preview {:whole-thread? true}))))
      (is (= [2 1] (mapv :count (rows))))
      (is (:receipt (command {:op :link-memory :mode "detach" :destination room :memory (get-in path [:selection :memory])})))
      (is (nil? (page path)))
      (is (= :denied (:error (post "/mail-reply" kim
                                   (assoc (dissoc path :conversations) :action :suggest
                                          :index 0 :basis nil :text "Lost access")))))
      (is (= [2] (mapv :count (rows))))
      (testing "losing a reader during terminal confirmation invalidates the suggestion even if they rejoin"
        (let [target {:room room :selection (:selection (first (rows)))}
              detail #(page (assoc target :conversations true))]
          (is (:changed (post "/mail-reply" kim (assoc target :action :suggest :index 1
                                                       :basis nil :text "Answer the later message"))))
          (reset! answer (fn [{:keys [id review]}]
                           (is (= "Later" (get-in review [:target :text])))
                           (is (:receipt (member :remove-member)))
                           (is (:receipt (member :add-member)))
                           id))
          (is (= :changed (:error (post "/mail-send" owner
                                       (assoc target :action :send-shared :to "sam@example.invalid"
                                              :basis (get-in (detail) [:suggestion :version]))))))
          (is (= 2 (count @sent)))
          (is (nil? (detail)))
          (is (nil? (rows))))))))

(deftest google-check-through-a-private-preview
  (let [answer (atom (constantly "")) calls (atom [])
        root (.toFile (Files/createTempDirectory "gmail-pilot" (make-array FileAttribute 0)))
        file (io/file root "copy.json")
        sent (atom [])
        provider (assoc (google-fixture (atom google-response) calls)
                        ;; The recheck timer has its own tests. Browser startup
                        ;; must not add provider calls to this scenario.
                        :now (constantly (System/currentTimeMillis))
                        :verify! (fn [fetch allowed? _ ids _]
                                   (let [messages (zipmap (map :id (:messages sample-mail)) (:messages sample-mail))]
                                     (doseq [id ids]
                                       (is (allowed?))
                                       (fetch (str "/gmail/v1/users/me/messages/" id) {} 100))
                                     {:cursor "123" :messages (mapv messages ids)})))
        account (google/gmail-account ((:reader provider) "synthetic-access") (:address sample-mail))]
    (reset! calls [])
    (try
      (spit file (json/write-value-as-string (assoc sample-mail :google-account account)))
      (with-server
        (fn [post port]
          (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                settings #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))
                select! #(post "/mail-connection" owner (assoc (select-keys (settings) [:selection :revision]) :connect %))
                begin #(proxy-request port "/google/connect"
                                      (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " owner)
                                      (assoc (select-keys (settings) [:selection :revision]) :action :connect))]
            (is (:changed (select! true)))
            (is (= {} (:google (settings))))
            (is (= :denied (:error (post "/google/connect" owner (assoc (settings) :action :connect)))))
            (let [[headers body] (begin)
                  cookie (second (re-find #"(__Host-simmis-google=[a-f0-9-]+);" headers))
                  url (:url (edn/read-string body))
                  state (second (re-find #"[?&]state=([^&]+)" url))
                  callback #(first (proxy-request port (str "/google/callback?code=one&state=" state)
                                                  (str "Cookie: " %) nil))]
              (is (str/includes? headers "Secure; HttpOnly; Path=/; SameSite=Lax; Max-Age=300"))
              (is (str/starts-with? url "https://accounts.google.com/o/oauth2/v2/auth?"))
              (is (str/includes? url "code_challenge_method=S256"))
              (is (str/includes? (callback "none") "/google/failed"))
              (is (empty? @calls))
              (is (str/includes? (callback cookie) "/google/connected"))
              (is (str/includes? (callback cookie) "/google/failed"))
              (is (= 3 (count @calls)))
              (let [{:keys [code_verifier redirect_uri]} (first @calls)
                    challenge (.encodeToString (.withoutPadding (java.util.Base64/getUrlEncoder))
                                               (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                        (.getBytes ^String code_verifier "UTF-8")))]
                (is (= "https://desk.invalid/google/callback" redirect_uri))
                (is (str/includes? url (str "code_challenge=" challenge)))
                (is (not (str/includes? url code_verifier)))))
            (let [{:keys [selection generation google]} (settings)
                  room (str (random-uuid))
                  request {:memory selection :generation generation :conversations? true}
                  read! #(get-in (post "/observe" owner {:browsers {"p" %}}) [:browsers "p" :data])
                  revision (loop [n 60]
                             (if-let [r (:revision (read! request))] r
                               (when (pos? n) (Thread/sleep 20) (recur (dec n)))))
                  _ (is (= room (get-in (post "/command" owner {:op :create-room :title "Team" :command room}) [:receipt :id])))
                  preview (assoc request :revision revision :thread "pair" :preview {:message "a" :room room})
                  data {:request preview :head (:head (read! preview))}
                  verify #(post "/google/verify" owner (assoc data :head (:head (read! preview))))]
              (is (pos-int? (:until google)))
              (is (= :denied (:error (post "/google/refresh" owner (select-keys (settings) [:selection :revision])))))
              (is (not (str/includes? (pr-str (post "/observe" owner {})) "synthetic-access")))
              (is (= :declined (:error (verify))))
              (is (= 3 (count @calls)))
              (reset! answer (fn [prompt]
                               (is (= "gmail-check-once-v1" (get-in prompt [:review :action])))
                               (:id prompt)))
              (is (= {:verified true :status 200} (verify)))
              (is (= "/gmail/v1/users/me/messages/a" (last @calls)))
              (is (= 4 (count @calls)))
              (is (:share google))
              (exercise-gmail-sharing! post port owner room data read! answer sent)
              (testing "ending access during trusted review leaves the private copy connected"
                (reset! answer (fn [prompt]
                                 (let [[_ result] (proxy-request port "/google/connect"
                                                                 (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " owner)
                                                                 (assoc (select-keys (settings) [:selection :revision])
                                                                        :action :remove))]
                                   (is (:changed (edn/read-string result))))
                                 (:id prompt)))
                (is (= :changed (:error (verify))))
                (is (= {} (:google (settings))))
                (is (:connected? (settings))))
              (is (:changed (select! false)))
              (is (:changed (select! true)))
              (is (= {} (:google (settings))))
              (is (= :denied (:error (verify))))
              (is (= 9 (count @calls))))))
        {:review-setup (paired answer) :google provider :origin "https://desk.invalid" :authority "desk.invalid"
         :mail-root root :organization-id (random-uuid)
         :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
         :prepare-send! (fn [_ target envelope allowed?]
                          (when (allowed?)
                            (fn []
                              (swap! sent conj (assoc envelope :id (:id target)))
                              (not= "Uncertain submission" (:text envelope)))))
         :mail-sources (fn [conn]
                         {(str (:id (organization/account @conn "ada@example.invalid")))
                          [(assoc (select-keys sample-mail [:address :folder :provider])
                                  :google-account account :share true :file (str file)
                                  :sync {:credential-file "/read"} :delivery {:via :gmail :credential-file "/send"})]})})
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest refresh-a-private-gmail-copy
  (let [answer (atom (constantly "")) calls (atom [])
        file (java.io.File/createTempFile "private-mail" ".json")
        staged (java.io.File/createTempFile "stage-mail" ".json")
        before-move (atom (fn []))
        provider (assoc (google-fixture (atom google-response) calls)
                        :refresh! (fn [fetch source output commit!]
                                    (is (= (str file) output))
                                    (is (= "INBOX" (:folder source)))
                                    (is (= 120 (:window source)))
                                    (fetch "/gmail/v1/users/me/messages/a" {} 100)
                                    (spit staged (json/write-value-as-string (assoc source :messages [] :observed 2000)))
                                    (@before-move)
                                    (commit! staged #(spit file (slurp staged)))
                                    {:count 0 :partial false}))
        account (google/gmail-account ((:reader provider) "synthetic-access") (:address sample-mail))
        original (json/write-value-as-string (assoc sample-mail :google-account account))]
    (try
      (spit file original)
      (with-server
        (fn [post port]
          (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :role "admin" :name "Eve" :email "other@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                settings #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))
                target #(select-keys (settings) [:selection :revision])
                connect #(post "/mail-connection" owner (assoc (target) :connect %))
                refresh #(post "/google/refresh" owner (target))]
            (is (:changed (connect true)))
            (is (= :denied (:error (refresh))))
            (let [[headers body] (proxy-request port "/google/connect"
                                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " owner)
                                                (assoc (target) :action :connect))
                  cookie (second (re-find #"(__Host-simmis-google=[a-f0-9-]+);" headers))
                  state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
              (is (str/includes? (first (proxy-request port (str "/google/callback?code=one&state=" state)
                                                       (str "Cookie: " cookie) nil)) "/google/connected")))
            (is (true? (get-in (settings) [:google :refresh])))
            (is (not (str/includes? (str (settings)) (str file))))
            (reset! calls [])
            (is (= :denied (:error (post "/google/refresh" other (target)))))
            (doseq [patch [{:revision "old"} {:window 200} {:account true} {:file "/unused"}]]
              (is (= :denied (:error (post "/google/refresh" owner (merge (target) patch))))))
            (is (= :declined (:error (refresh))))
            (is (empty? @calls))
            (is (= original (slurp file)))
            (reset! answer (fn [{:keys [id review]}]
                             (is (= {:action "gmail-refresh-v1" :storage "private-plaintext-file" :limit 120
                                     :source (assoc (select-keys sample-mail [:address :provider :folder]) :window 120)} review))
                             id))
            (let [{:keys [selection generation]} (settings)
                  request {:memory selection :generation generation :conversations? true}
                  read! #(get-in (post "/observe" owner {:browsers {"p" request}}) [:browsers "p" :data])]
              (is (= 1000 (loop [n 100]
                             (or (:observed (read!)) (when (pos? n) (Thread/sleep 20) (recur (dec n)))))))
              (is (= {:count 0 :partial false :status 200} (refresh)))
              (is (= ["/gmail/v1/users/me/messages/a"] @calls))
              (is (= 2000 (:observed (read!))))
              (is (= [] (:rows (read!)))))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/gmail-refresh.cjs" (str port))]
                (is (zero? exit) err)))
            (testing "disconnect after staging prevents replacement"
              (spit file original)
              (reset! before-move #(is (:changed (connect false))))
              (is (= :unavailable (:error (refresh))))
              (is (= original (slurp file)))
              (is (not (:connected? (settings)))))))
        {:review-setup (paired answer) :google provider :origin "https://desk.invalid" :authority "desk.invalid"
         :mail-sources (fn [conn]
                         {(str (:id (organization/account @conn "ada@example.invalid")))
                          [(assoc (select-keys sample-mail [:address :folder :provider])
                                  :google-account account :file (str file) :refresh true :window 120)]})})
      (finally (io/delete-file file) (io/delete-file staged)))))

(defn- mail-grant []
  {:revision (random-uuid) :google-account google-account :permissions #{:gmail-read :mailbox-history}
   :max-age-ms 60000 :expires-at 300000 :purge-by 310000})

(defn- verification-request [host owner folder room]
  (let [actor (str owner)
        request {:memory (str folder) :generation 1 :conversations? true :thread "pair"
                 :revision (get-in @(:cache (:mail host)) [[actor (str folder)] :snapshot :revision])
                 :preview {:room (str room) :message "a"}}
        preview (mail/observe host actor request nil)]
    (is (not (contains? preview :selection)))
    {:request request :head (:head preview)}))

(deftest gmail-room-checks-follow-only-an-approved-selection
  (let [owner (random-uuid) actor (str owner) room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [base folder]
          (let [clock (atom 100000)
                grant (mail-grant)
                approvals (atom {})
                calls (atom [])
                checked (promise)
                row (second (:messages sample-mail))
                connector {:now #(deref clock) :current (fn [_ _] grant)
                           :verify! (fn [_ allowed? _ ids cursor]
                                      (is (allowed?))
                                      (swap! calls conj [ids cursor])
                                      (when cursor (deliver checked true))
                                      {:messages [(cond-> row cursor (assoc :text "Changed"))] :cursor "123"})}
                host (assoc base :gmail-connector connector
                            :controlled-mail {:registry? true :approvals approvals :now (:now connector)})
                enabled (assoc-in host [:mail :sources actor 0 :share] true)
                data (verification-request host owner folder room)
                share #(controlled/share! % actor (constantly true) data)]
            (is (= {:error :denied} (share host)))
            (is (empty? @calls))
            (is (= {:shared true} (share enabled)))
            (is (= 1 (count @approvals)))
            (swap! clock + 30000)
            (is (true? (deref checked 5000 false)))
            (loop [n 100]
              (when (and (pos? n) (seq @approvals)) (Thread/sleep 10) (recur (dec n))))
            (is (= [[["a"] nil] [["a"] "123"]] @calls))
            (is (empty? @approvals))
            (testing "a slow attachment write cannot report expired text as shared"
              (let [change! organization/change!]
                (with-redefs [organization/change!
                              (fn [conn person cmd]
                                (let [result (change! conn person cmd)]
                                  (when (= :attach-conversation (:op cmd)) (swap! clock + 60000))
                                  result))]
                  (is (= {:error :changed} (share enabled)))))
              (is (empty? @approvals)))
            (is (empty? @(get-in host [:mail :withdrawals]))))))
      (finally (d/delete-database config)))))

(deftest independent-gmail-selections-during-refresh
  (let [owner (random-uuid) actor (str owner) room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [{:keys [fence organization] :as base} folder]
          (let [clock (atom 100000)
                approvals (atom {})
                entered (promise) interrupted (promise) release (promise)
                failure (atom :unavailable)
                messages (zipmap (map :id (:messages sample-mail)) (:messages sample-mail))
                provider (assoc (google-fixture (atom google-response) (atom []))
                                :now #(deref clock)
                                :reader (fn [_]
                                          (fn [id _ _]
                                            (case id
                                              "a" (google/check false @failure)
                                              "b" (do (deliver entered true)
                                                      (try (deref release 10000 false)
                                                           (catch InterruptedException _
                                                             (deliver interrupted (empty? @approvals))
                                                             (google/check false :unavailable)))))))
                                :verify! (fn [fetch _ _ ids cursor]
                                           (when cursor (fetch (first ids) {} 100))
                                           {:messages (mapv messages ids) :cursor "123"}))
                {:keys [change! finish! current] :as connector} (connection/service base provider)
                host (-> base (assoc-in [:mail :sources actor 0 :share] true)
                         (assoc :gmail-connector connector
                                :controlled-mail {:registry? true :approvals approvals :now (:now connector)}))
                {:keys [cookie url]} (locking fence
                                       (change! actor (constantly true)
                                                {:action :connect :selection (str folder)
                                                 :revision (str (:revision (organization/mail-connection @organization owner folder)))}))
                share (fn [id]
                        (let [request (assoc-in (:request (verification-request host owner folder room)) [:preview :message] id)
                              data {:request request :head (:head (mail/observe host actor request nil))}]
                          (controlled/share! host actor (constantly true) data)))]
            (with-redefs [google/gmail-account (fn [_ _] google-account)]
              (is (finish! cookie (str "code=test&state=" (second (re-find #"[?&]state=([^&]+)" url))))))
            (is (:shared (share "a")))
            (is (:shared (share "b")))
            (let [b (some (fn [[id item]] (when (= ["b"] (get-in item [:manifest :ids])) id)) @approvals)]
              (try
                (swap! clock + 30000)
                (is (true? (deref entered 5000 false)))
                (loop [n 100]
                  (when (and (pos? n) (> (count @approvals) 1)) (Thread/sleep 20) (recur (dec n))))
                (is (= #{b} (set (keys @approvals))))
                (locking fence
                  (organization/change! organization owner {:op :detach :room room :memory b :command (random-uuid)}))
                (is (true? (deref interrupted 5000 false)))
                (is (empty? @approvals))
                (is (some? (current owner folder)))
                (finally (deliver release true))))
            (reset! failure :grant-denied)
            (is (:shared (share "a")))
            (swap! clock + 30000)
            (loop [n 150]
              (when (and (pos? n) (current owner folder)) (Thread/sleep 20) (recur (dec n))))
            (is (nil? (current owner folder)))
            (is (empty? @approvals)))))
      (finally (d/delete-database config)))))

(deftest gmail-reads-need-a-separate-decision
  (let [owner (random-uuid)
        room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [{:keys [organization] :as base} folder]
          (let [grant (mail-grant)
                current (atom grant)
                asked (atom [])
                answer (atom (constantly nil))
                calls (atom [])
                row (second (:messages sample-mail))
                verified (atom row)
                probe (atom nil)
                connector {:now (constantly 100000)
                           :current (fn [person id] (when (= [person id] [owner folder]) @current))
                           :verify! (fn [revision allowed? _ ids cursor]
                                      (is (not (Thread/holdsLock (:fence base))))
                                      (is (allowed?))
                                      (swap! calls conj [revision ids cursor])
                                      (when @probe (@probe allowed?))
                                      {:messages [@verified] :cursor "123"})}
                host (assoc base :gmail-connector connector
                            :reviewers {(str owner) (fn [p] (swap! asked conj (:review p)) (@answer p))})
                data (verification-request host owner folder room)
                authorize #(controlled/authorize-gmail! host owner data)
                confirm #(controlled/confirm! (assoc host :controlled-mail %1) owner folder %2 "pair" {:message "a"})
                denied {:error :denied}]
            (is (= denied (controlled/authorize-gmail! base owner data)))
            (is (= denied (controlled/authorize-gmail! host owner (assoc data :ids ["b"]))))
            (is (= denied (controlled/authorize-gmail! host owner (assoc data :head "old"))))
            (doseq [invalid [nil (assoc grant :google-account (str (random-uuid)))
                             (assoc grant :permissions #{:gmail-read}) (update grant :permissions conj :send)
                             (dissoc grant :revision) (assoc grant :expires-at 100000)
                             (assoc grant :purge-by 200000) (assoc grant :max-age-ms 0)]]
              (reset! current invalid)
              (is (= denied (authorize))))
            (is (empty? @asked))
            (reset! current grant)
            (is (= {:error :unavailable} (authorize)))
            (reset! answer (constantly ""))
            (is (= {:error :declined} (authorize)))
            (let [display (first @asked)]
              (is (= "gmail-verify-v1" (:action display)))
              (is (= [:account-identity :selected-raw-messages :mailbox-wide-change-metadata] (:reads display)))
              (is (false? (:shares display)))
              (is (= ["Private agenda"] (mapv :text (:messages display))))
              (is (not (str/includes? (pr-str display) google-account)))
              (is (= (select-keys grant [:max-age-ms :expires-at :purge-by]) (:limits display))))
            (reset! answer (fn [p] (swap! current assoc :revision (random-uuid)) (:id p)))
            (is (= {:error :changed} (authorize)))
            (reset! current grant)
            (reset! answer :id)
            (let [source (authorize)
                  other (random-uuid)]
              (is (empty? @calls))
              (is (= denied (confirm source room)))
              (is ((:refresh! source)))
              (is (= [[(:revision grant) ["a"] nil]] @calls))
              (is (empty? @(:approvals source)))
              (organization/change! organization owner {:op :create-room :command (random-uuid) :title "Other"
                                                        :id other :memory (random-uuid)})
              (is (= denied (confirm source other)))
              (is (= denied (controlled/confirm! (assoc host :controlled-mail source)
                                                owner folder room "pair" {:whole-thread? true})))
              (is (string? (:memory (confirm source room))))
              (is (= "mail-share" (:action (last @asked))))
              (reset! probe (fn [allowed?]
                              (reset! current nil)
                              (is (not (allowed?)))))
              (is (false? ((:refresh! source))))
              (is (empty? @(:approvals source)))
              (reset! current grant)
              (is (nil? ((:current source) owner folder)))
              (is (not ((:refresh! source)))))
            (reset! probe nil)
            (reset! verified (assoc row :text "Replaced before first read"))
            (is (false? ((:refresh! (authorize)))))
            (reset! verified row)
            (let [source (authorize)]
              (is ((:refresh! source)))
              (swap! current update :expires-at dec)
              (is (nil? ((:current source) owner folder)))
              (is (not ((:refresh! source)))))
            (let [source (authorize)
                  person (random-uuid)
                  request (fn [op fields]
                            (organization/change! organization owner
                              (assoc fields :op op :command (random-uuid))))]
              (is ((:refresh! source)))
              (is (:memory (confirm source room)))
              (request :add-person {:id person :name "Kim" :role :user :email "kim@example.invalid"
                                    :home (random-uuid) :memory (random-uuid) :password-hash "set"})
              (request :add-member {:room room :person person})
              (request :remove-member {:room room :person person})
              (is (not ((:refresh! source))))
              (is (empty? @(:approvals source)))))))
      (finally (d/delete-database config)))))

(deftest controlled-mail-stops-with-the-mailbox
  (let [owner (random-uuid)
        room (random-uuid)
        root (.toFile (Files/createTempDirectory "mail-restart" (make-array FileAttribute 0)))
        config {:store {:backend :file :path (str (io/file root "organization")) :id (random-uuid)}
                :schema-flexibility :write}
        verify (atom (constantly {:messages [(second (:messages sample-mail))] :cursor "123"}))
        connector {:now (constantly 100000) :current (constantly (mail-grant))
                   :verify! (fn [& args] (apply @verify args))}
        open (fn [host folder]
               (controlled/authorize-gmail! (assoc host :gmail-connector connector)
                                            owner (verification-request host owner folder room)))
        read! (fn [host path head]
                (get (controlled/observations host (str owner) {:browsers {"tab" path} :heads {"tab" head}}) "tab"))
        approve #(controlled/confirm! %1 owner %2 room "pair" {:message "a"})
        run (partial with-mail-organization config owner room)]
    (try
      (let [[path head]
            (run (fn [{:keys [mail] :as host} folder]
                   (let [source (open host folder)
                         host (assoc host :controlled-mail source)
                         _ (is ((:refresh! source)))
                         path (approve host folder)
                         result (read! host path nil)
                         entered (promise)
                         resume (promise)
                         original @verify
                         _ (reset! verify (fn [& args] (deliver entered true) @resume (apply original args)))
                         pending (future ((:refresh! source)))]
                     (try
                       (is (= ["Private agenda"] (mapv :text (:messages result))))
                       (is (= true (deref entered 5000 false)))
                       (is (not (contains? ((:current source) owner folder) :task)))
                       (.close ^java.io.Closeable mail)
                       (is (false? (deref pending 5000 :timeout)))
                       (is (empty? @(:approvals source)))
                       (is (empty? @(:withdrawals mail)))
                       (is (nil? ((:current source) owner folder)))
                       (is (= {:error :denied} (read! host path (:head result))))
                       (is (= {:error :denied} (open host folder)))
                       (finally (reset! verify original) (deliver resume true)))
                     (is (not ((:refresh! source))))
                     [path (:head result)])))]
        (run (fn [{:keys [organization fence] :as host} folder]
               (let [source (open host folder)
                     host (assoc host :controlled-mail source)]
                 (is (d/entity @organization [:simmis.audit/id (parse-uuid (:memory path))]))
                 (is ((:refresh! source)))
                 (is (= {:error :denied} (read! host path head)))
                 (let [fresh (approve host folder)
                       second-source (open host folder)]
                   (is (not= path fresh))
                   (is (:messages (read! host fresh nil)))
                   (is (= {:error :denied} (read! host path nil)))
                   (let [entered (promise)
                         stopped (promise)
                         _ (reset! verify (fn [& _]
                                            (deliver entered true)
                                            (try (deref (promise) 10000 nil)
                                                 (finally (deliver stopped true)))))
                         pending (future ((:refresh! second-source)))]
                     (is (true? (deref entered 5000 false)))
                     (locking fence
                       (is (:changed (mail/change! host (str owner)
                                       (assoc (first (mail/settings host (str owner))) :connect false)))))
                     (is (false? (deref pending 5000 :timeout)))
                     (is (true? (deref stopped 5000 false))))
                   (is (empty? @(:approvals source)))
                   (is (empty? @(:withdrawals (:mail host))))
                   (is (= {:error :denied} (read! host fresh nil))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest controlled-mail-through-one-room
  (let [running (atom nil)
        time (atom 100000)
        copy (atom nil)
        approvals (atom {})
        folder (random-uuid)]
    (with-server
      (fn [post port]
        (let [{:keys [organization] :as host} @running
              owner (:id (organization/account @organization "ada@example.invalid"))
              ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" ada (assoc % :command (str (random-uuid))))
              admin-invite (command {:op :add-person :role "admin" :name "Eve" :email "other@example.invalid"})
              admin (:token (post "/join" nil {:invitation (:invitation admin-invite) :password "second admin"}))
              invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
              kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
              room (get-in (command {:op :create-room :title "Sales"}) [:receipt :id])
              other (get-in (command {:op :create-room :title "Other"}) [:receipt :id])
              member #(command {:op %1 :room %2 :person (get-in invite [:receipt :id])})
              connect! #(organization/change! organization owner
                          {:op :select-mail :command (random-uuid) :source folder :connect %1 :revision %2})
              connection (connect! true nil)
              initial {:generation 1 :connection connection :subject (random-uuid) :authorization (random-uuid)
                       :scope :folder :verified-at @time :max-age-ms 30000 :expires-at 300000 :purge-by 310000
                       :messages (:messages sample-mail)}
              answer (atom (constantly ""))
              writer (assoc host :reviewing (atom #{}) :reviewers {(str owner) #(@answer %)})
              approve #(controlled/confirm! writer owner folder (parse-uuid room) "pair" {:message "a"})
              observe #(post "/observe" %1 {:browsers {"tab" %2} :heads {"tab" %3}})
              data #(get-in % [:browsers "tab" :data])
              window (fn [token request] (post "/observe" token {:windows {"tab" request}}))
              latest {:room room :conversations true}
              open-mail #(assoc latest :selection (select-keys % [:memory :generation]))
              shared #(get-in % [:room-mail :panes "tab"])
              discuss #(assoc (dissoc % :conversations?) :op :discuss-conversation :command (str (random-uuid)))
              read! #(data (observe kim % nil))
              denied {:error :denied}]
          (is (string? admin))
          (is (:receipt (member :add-member room)))
          (is (:receipt (member :add-member other)))
          (reset! copy initial)
          (is (= {:error :declined} (approve)))
          (let [seen (atom nil)]
            (reset! answer (fn [{:keys [id review]}]
                             (reset! seen review)
                             (swap! copy assoc-in [:messages 1 :text] "Edited")
                             id))
            (is (= {:error :changed} (approve)))
            (is (= "mail-share" (:action @seen)))
            (is (= ["Ada" "Kim"] (mapv :name (:readers @seen))))
            (is (= ["Private agenda"] (mapv :text (:messages @seen))))
            (is (empty? @approvals)))
          (reset! answer :id)
          (testing "the deadline clears even an idle selection without a further request"
            (let [purged (promise)]
              (add-watch approvals :expiry
                         (fn [_ _ old new] (when (and (seq old) (empty? new)) (deliver purged true))))
              (reset! copy (assoc initial :expires-at (inc @time)))
              (let [expired (approve)]
                (is (string? (:memory expired)))
                (is (true? (deref purged 5000 false)))
                (is (= denied (read! expired))))
              (remove-watch approvals :expiry)))
          (reset! copy initial)
          (let [path (approve)
                id (:memory path)
                result (read! path)
                head (:head result)
                cached #(data (observe kim path head))
                link {:op :link-memory :destination room :memory id}
                file-path (dissoc path :conversations?)
                snapshot (post "/observe" kim {})]
            (is (= ["Private agenda"] (mapv :text (:messages result))))
            (is (= #{:text :subject :from :to :date :partial?} (set (keys (first (:messages result))))))
            (is (string? head))
            (is (= {:unchanged? true} (cached)))
            (is (not (str/includes? (pr-str snapshot) id)))
            (is (not (str/includes? (pr-str snapshot) "Private agenda")))
            (testing "only Conversations can discover current approved text, separately from native posts"
              (let [listing (window kim latest)
                    detail (window kim (open-mail path))
                    row (first (:rows (shared listing)))]
                (is (= {:selection (select-keys path [:memory :generation])
                        :from "Bob" :subject "Review" :date 1000 :count 1} row))
                (is (= 30000 (get-in listing [:room-mail :remaining-ms])))
                (is (not (str/includes? (pr-str listing) "Private agenda")))
                (is (not (str/includes? (pr-str (:pages detail)) "Private agenda")))
                (is (= (:messages result) (:messages (shared detail))))
                (is (false? (:owner? (shared detail))))
                (is (true? (:owner? (shared (window ada (open-mail path))))))
                (is (not (str/includes? (pr-str detail) "SGk=")))
                (is (not (str/includes? (pr-str detail) "Unrelated")))
                (is (nil? (shared (window admin latest))))
                (doseq [request [{:room room} (assoc latest :room other) (assoc latest :before id)
                                 (assoc (open-mail path) :room other)
                                 (update-in (open-mail path) [:selection :generation] inc)
                                 (assoc-in (open-mail path) [:selection :thread] "pair")]]
                  (is (nil? (shared (window kim request)))))))
            (is (not (str/includes? (pr-str @approvals) "Private agenda")))
            (is (= #{:room :command :op}
                   (set (keys (edn/read-string (:simmis.audit/request
                                                (d/entity @organization [:simmis.audit/id (parse-uuid id)])))))))
            (is (= denied (data (observe admin path head))))
            (is (= denied (get-in (post "/observe" kim {:rail {"tab" (assoc path :folder "/")}})
                                  [:browsers "tab" :data])))
            (is (:error (command {:op :attach-conversation :room room})))
            (doseq [bad [(assoc path :room other) (assoc path :memory (str folder)) (update path :generation inc)
                         (assoc path :thread "pair") (assoc path :query "Private") (assoc path :preview {})]]
              (is (= denied (read! bad))))
            (is (:error (post "/command" kim (assoc file-path :op :files :folder "/"))))
            (is (= :denied (:error (post "/mcp-client" kim (assoc file-path :action "grant" :label "Agent" :minutes 1)))))
            (is (:error (command (assoc link :mode "default"))))
            (is (:error (command (assoc link :mode "attach" :permission "write"))))
            (testing "unreviewed mail cannot affect the visible projection or head"
              (swap! copy assoc-in [:messages 0 :text] "Hidden change")
              (is (= result (read! path)))
              (is (= {:unchanged? true} (cached))))
            (testing "the source must vouch for identity, freshness, policy and the exact reviewed message"
              (doseq [bad [nil (dissoc initial :purge-by) (dissoc initial :subject)
                           (assoc initial :verified-at 70000) (assoc initial :verified-at 100001)
                           (assoc initial :authorization (random-uuid)) (assoc initial :subject (random-uuid))
                           (assoc initial :connection (random-uuid)) (assoc initial :scope :account)
                           (assoc-in initial [:messages 1 :text] "Edited") (assoc-in initial [:messages 1 :thread] "Moved")
                           (update initial :messages subvec 2)]]
                (reset! copy bad)
                (is (= denied (cached)))))
            (reset! copy initial)
            (testing "expiry while encoding a room list or open selection discards the entire reply"
              (let [encode @#'server/encode]
                (doseq [request [latest (open-mail path)]]
                  (reset! time 100000)
                  (let [reply (with-redefs [server/encode
                                            (fn [exchange value]
                                              (let [out (encode exchange value)]
                                                (when (shared value) (reset! time 130000))
                                                out))]
                                (window kim request))]
                    (is (= :changed (:error reply)))
                    (is (nil? (:room-mail reply)))))))
            (reset! time 100000)
            (testing "expiry during encoding discards the response, including a cache hit"
              (let [encode @#'server/encode
                    expire (fn [exchange value]
                             (let [out (encode exchange value)]
                               (when (data value) (reset! time 300000))
                               out))]
                (doseq [prior [nil head]]
                  (reset! time 100000)
                  (let [reply (with-redefs [server/encode expire] (observe kim path prior))]
                    (is (= :changed (:error reply)))
                    (is (not (:browsers reply)))))))
            (reset! time 100000)
            (is (:receipt (command (assoc link :mode "detach"))))
            (is (nil? (shared (window kim latest))))
            (is (nil? (shared (window kim (open-mail path)))))
            (is (= :denied (:error (post "/command" kim (discuss path)))))
            (is (= denied (cached)))
            (let [new-path (approve)]
              (is (not= path new-path))
              (is (= denied (read! path)))
              (is (:messages (read! new-path)))
              (let [encode @#'server/encode
                    reply (with-redefs [server/encode
                                        (fn [exchange value]
                                          (let [out (encode exchange value)]
                                            (when (:messages (data value))
                                              (member :remove-member room)
                                              (member :add-member room))
                                            out))]
                            (observe kim new-path nil))]
                (is (= :changed (:error reply)))
                (is (not (:browsers reply))))
              (is (= denied (read! new-path)))
              (is (nil? (shared (window kim latest)))))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [shown (approve)
                    {:keys [exit err]} (shell/sh "node" "test/room-mail.cjs" (str port))]
                (is (zero? exit) err)
                (is (= denied (read! shown)))))
            (let [renewed (approve)
                  cmd (discuss renewed)
                  start! #(post "/command" %1 %2)]
              (is (:messages (read! renewed)))
              (is (= :denied (:error (start! admin cmd))))
              (is (= :denied (:error (start! kim (assoc cmd :room other)))))
              (is (= :denied (:error (start! kim (update cmd :generation inc)))))
              (is (= :invalid (:error (start! kim (assoc cmd :text "@guide read this")))))
              (let [binding (conversation/discussion-key room (:memory renewed) (:generation renewed))]
                (is (nil? (shared (window kim {:room room :thread (str (conversation/discussion-root binding))})))))
              (let [result (start! kim cmd)
                    root (get-in result [:receipt :thread])
                    thread {:room room :thread root}
                    local #(get-in (window kim thread) [:pages "tab" :data])]
                (is (string? root))
                (is (= result (start! kim cmd)))
                (is (= root (get-in (start! ada (discuss renewed)) [:receipt :thread])))
                (is (= (select-keys renewed [:memory :generation]) (:selection (shared (window kim thread)))))
                (is (= "Discussion of shared mail" (get-in (local) [:root :text])))
                (is (not (str/includes? (pr-str (local)) "Private agenda")))
                (is (:receipt (start! kim {:op :post :room room :command (str (random-uuid))
                                           :reply root :text "Check first"})))
                (connect! true (connect! false connection))
                (is (= denied (read! renewed)))
                (is (= :denied (:error (start! kim cmd))))
                (is (nil? (shared (window kim thread))))
                (is (= ["Check first"] (mapv :text (:chat (local))))))))))
      {:test-host running
       :controlled-mail {:now #(deref time) :approvals approvals
                         :current (fn [_ id] (when (= folder id) @copy))}})))

(deftest refresh-discards-an-invalid-or-idle-copy
  (let [file (java.io.File/createTempFile "mail-refresh" ".json")
        actor (str (random-uuid))
        config {actor [(assoc (select-keys sample-mail [:address :provider :folder :google-account]) :file (str file))]}
        host {:fence (Object.) :organization (atom nil)}
        revision (random-uuid)
        wakes (atom [])]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (testing "an ambiguous offer cannot be configured twice"
        (is (thrown? Exception (mail/service host (update config actor into (config actor)) identity))))
      (testing "a writable copy belongs to exactly one offer"
        (is (thrown? Exception (mail/service host (assoc config (str (random-uuid))
                                                         [(assoc (first (config actor)) :refresh true)]) identity))))
      (with-open [service (mail/service host config #(swap! wakes conj %))]
        (let [host (assoc host :mail service)
              source (str (get-in service [:sources actor 0 :id]))
              k [actor source]
              request {:memory source :generation 1 :conversations? true}
              refresh #(#'mail/refresh! host k)
              read-copy #(mail/observe host actor request nil)]
          (with-redefs [organization/mail-connection (fn [_ _ _] {:connected? true :revision revision :generation 1})]
            (swap! (:cache service) assoc k {:connection (str revision) :last-read (System/currentTimeMillis)})
            (refresh)
            (is (= 2 (count (:rows (read-copy)))))
            (refresh)
            (is (= [actor] @wakes))
            (let [{:keys [head revision]} (read-copy)
                  detail (assoc request :thread "pair" :revision revision)]
              (spit file (json/write-value-as-string (assoc sample-mail :observed 2000)))
              (refresh)
              (let [fresh (mail/observe host actor detail head)]
                (is (= 2000 (:observed fresh)))
                (is (= revision (:revision fresh)))
                (is (not= head (:head fresh)))
                (is (= 2 (count (:messages fresh)))))
              (spit file (json/write-value-as-string (update sample-mail :messages pop)))
              (refresh)
              (is (= {:error :changed} (mail/observe host actor detail head))))
            (spit file (json/write-value-as-string (assoc sample-mail :google-account (str (random-uuid)))))
            (refresh)
            (is (= {:error :unavailable} (read-copy)))
            (spit file "{}")
            (refresh)
            (is (= {:error :unavailable} (read-copy)))
            (is (= (repeat 4 actor) @wakes))
            (testing "a disk read racing a newer publication cannot restore the old copy"
              (spit file (json/write-value-as-string sample-mail))
              (let [latest (mail/load-folder (first (config actor)))]
                (with-redefs [mail/load-folder (fn [_] (mail/published! service k latest) nil)]
                  (refresh))
                (is (= 1000 (:observed (read-copy))))))
            (swap! (:cache service) assoc-in [k :last-read] 0)
            (refresh)
            (is (empty? @(:cache service))))))
      (finally (io/delete-file file)))))

(deftest a-mail-account-copy-is-a-distinct-source
  (let [actor (str (random-uuid))
        account (-> sample-mail (dissoc :folder) (assoc :account true :partial true))
        file (java.io.File/createTempFile "mail-account" ".json")
        offer #(assoc (select-keys % [:address :provider :account :folder :google-account]) :file (str file))
        host {:fence (Object.) :organization (atom nil)}
        revision (random-uuid)]
    (try
      (spit file (json/write-value-as-string account))
      (is (thrown? Exception (mail/load-folder (offer sample-mail))))
      (with-open [service (mail/service host {actor [(offer sample-mail) (offer account)]} identity)]
        (with-redefs [organization/mail-connection (fn [_ _ _] {:connected? true :revision revision :generation 1})]
          (let [host (assoc host :mail service)
                [folder copy] (mail/memories (mail/settings host actor))
                k [actor (:id copy)]
                read! #(mail/observe host actor (merge {:memory (:id copy) :generation 1 :conversations? true} %) nil)]
            (is (not= (:id folder) (:id copy)))
            (is (not (str/includes? (pr-str (mail/settings host actor)) google-account)))
            (with-open [other (mail/service host {actor [(assoc (offer account) :google-account (str (random-uuid)))]} identity)]
              (is (not= (:id copy) (str (get-in other [:sources actor 0 :id])))))
            (is (:account? copy))
            (swap! (:cache service) assoc k {:connection (str revision) :last-read (System/currentTimeMillis)})
            (#'mail/refresh! host k)
            (let [scope {:revision (:revision (read! {})) :preview {:scope :account}}
                  preview (read! scope)]
              (is (= 3 (count (:messages preview))))
              (is (:partial? preview))
              (is (= :denied (:error (read! (assoc scope :preview {:scope :folder})))))))))
      (finally (io/delete-file file)))))

(defn- check-private-preview [post owner other member-id detail answer]
  (testing "private review names the current audience without giving it access"
    (let [response [:browsers "tab" :data]
          observe #(post "/observe" %1 {:browsers {"tab" %2}})
          read-mail #(get-in (observe owner %) response)
          room (str (random-uuid))
          create {:op :create-room :title "Sales" :command room}
          member {:room room :person member-id}
          change! #(post "/command" owner (assoc member :op % :command (str (random-uuid))))
          single (assoc detail :preview {:message "a"})
          for-room (assoc-in single [:preview :room] room)
          whole (assoc detail :preview {:whole-thread? true :room room})
          with-head #(get-in (post "/observe" owner {:browsers {"tab" for-room}
                                                    :heads {"tab" %}}) response)
          visible (select-keys (first (:messages (read-mail detail)))
                               [:subject :from :to :date :text :partial?])]
      (is (= [visible] (:messages (read-mail single))))
      (is (nil? (:readers (read-mail single))))
      (is (= :denied (:error (read-mail for-room))))
      (is (= room (get-in (post "/command" owner create) [:receipt :id])))
      (let [alone (read-mail for-room)]
        (is (= ["Ada"] (mapv :name (:readers alone))))
        (is (= {:unchanged? true} (with-head (:head alone))))
        (is (:receipt (change! :add-member)))
        (let [together (with-head (:head alone))]
          (is (= ["Ada" "Kim"] (mapv :name (:readers together))))
          (is (every? #(= #{:name :handle :owner?} (set (keys %))) (:readers together)))
          (is (= [visible] (:messages together)))
          (is (= :fixed (:audience together)))
          (let [folder (-> detail (dissoc :thread) (assoc :preview {:scope :folder :room room}))
                fixed (read-mail folder)
                members (assoc-in folder [:preview :audience] :members)
                standing (get-in (post "/observe" owner {:browsers {"tab" members}
                                                         :heads {"tab" (:head fixed)}}) response)]
            (is (= :members (:audience standing)))
            (is (not= (:head fixed) (:head standing)))
            (is (= (:messages fixed) (:messages standing)))
            (is (= ["Private agenda" "Later" "Unrelated"] (mapv :text (:messages standing))))
            (is (not-any? #(some % [:id :thread :attachments]) (:messages standing)))
            (is (= :denied (get-in (observe other members) (conj response :error))))
            (testing "the terminal receives the host projection and cannot publish it"
              (let [review {:request members :head (:head standing)}
                    submit #(post "/mail-review" owner %)
                    prompt (atom nil)]
                (is (true? (:can-review? standing)))
                (reset! answer (fn [p] (reset! prompt p) (:id p)))
                (is (= :denied (:error (submit (assoc review :approved true)))))
                (is (= :denied (:error (submit (assoc review :request folder)))))
                (is (= :denied (:error (post "/mail-review" other review))))
                (is (nil? @prompt))
                (is (= {:status 200 :reviewed true} (submit review)))
                (is (= (select-keys standing [:audience :readers :messages])
                       (select-keys (:review @prompt) [:audience :readers :messages])))
                (is (= "mail-rehearsal" (get-in @prompt [:review :action])))
                (is (= :folder (get-in @prompt [:review :scope])))
                (is (not (re-find #"notes.txt|SGk=|unprojected" (pr-str @prompt))))
                (is (= :denied (get-in (observe other members) (conj response :error))))
                (reset! answer (fn [p] (change! :remove-member) (change! :add-member) (:id p)))
                (is (= :changed (:error (submit review))))
                (is (= (:head standing) (:head (read-mail members))))))
            (doseq [bad [(assoc folder :query "agenda") (assoc folder :thread "pair")
                         (assoc-in folder [:preview :scope] :account)
                         (assoc-in folder [:preview :audience] :all)
                         (assoc-in folder [:preview :future?] true)
                         (assoc whole :thread false)]]
              (is (= :denied (:error (read-mail bad)))))
            (is (= :changed (:error (read-mail (assoc folder :revision "old"))))))
          (is (= ["Private agenda" "Later"] (mapv :text (:messages (read-mail whole)))))
          (is (= :denied (get-in (observe other whole) (conj response :error))))
          (is (not (str/includes? (pr-str (post "/observe" other {})) "Private agenda")))
          (is (= :changed (:error (read-mail (assoc whole :revision "old")))))
          (doseq [bad [nil {} {:message "c"} {:message "a" :whole-thread? true}
                       {:whole-thread? false} {:message "a" :room 42}
                       {:message "a" :readers []} {:message "a" :publish true}]]
            (is (= :denied (:error (read-mail (assoc detail :preview bad))))))
          (is (= :denied (:error (read-mail (dissoc whole :thread)))))
          (testing "an audience change during encoding discards even a cached preview"
            (let [encode @#'server/encode
                  reply (with-redefs [server/encode
                                      (fn [exchange value]
                                        (let [out (encode exchange value)]
                                          (when (get-in value (conj response :unchanged?))
                                            (change! :remove-member))
                                          out))]
                          (post "/observe" owner {:browsers {"tab" for-room}
                                                  :heads {"tab" (:head together)}}))]
              (is (= :changed (:error reply)))
              (is (nil? (:browsers reply)))
              (is (= ["Ada"] (mapv :name (:readers (with-head (:head together)))))))))))))

(defn- await-group [view pred & [tries]]
  (loop [left (or tries 80)]
    (let [v (view)]
      ;; A concurrent update can return :changed without a group projection.
      ;; Absence must never pass a withdrawal check or count as an empty group.
      (cond
        (and v (pred v)) v
        (zero? left) (throw (ex-info "Timed out waiting for group state" {}))
        :else (do (Thread/sleep 40) (recur (dec left)))))))

(deftest a-reviewed-slack-channel
  (let [file (java.io.File/createTempFile "slack" ".txt")
        room (str (random-uuid))
        config {:room room :channel "C123" :workspace "T123" :token-file (.getAbsolutePath file)}
        now (atom 1700000000000)
        block (atom nil)
        external (atom nil)
        team (atom "T123")
        channel (atom {:name "founders" :id "C123" :is_channel true :is_member true
                       :context_team_id "T123" :shared_team_ids ["T123"] :is_frozen false
                       :pending_shared [] :pending_connected_team_ids []
                       :is_private false :is_archived false :is_shared false})
        row {:type "message" :user "U123" :ts "1699999999.000123" :text "Ready on Friday"}
        history (atom [row (assoc row :thread_ts "1699999998.000015" :text "Thread only")
                       (assoc row :files [{:id "F123"}] :text "File")
                       (assoc row :subtype "thread_broadcast") (assoc row :bot_id "B123")
                       (assoc row :ts "1699800000.000000" :text "Old")])
        calls (atom []) review (atom nil) approve? (atom false)
        answer (atom (fn [prompt] (reset! review (:review prompt)) (if @approve? (:id prompt) "")))
        api (fn [token method]
              (when (= "xoxb-fixture-token-only" token)
                (swap! calls conj method)
                (cond
                  (= method "auth.test") {:ok true :team_id @team :bot_id "B123"}
                  (= method "conversations.info?channel=C123") {:ok true :channel @channel}
                  (str/starts-with? method "conversations.history?channel=C123&limit=15&oldest=")
                  (do (when-let [[started release] @block]
                        (deliver started true)
                        (deref release 10000 nil))
                      {:ok true :messages @history}))))
        reads #(count (filter (fn [method] (str/starts-with? method "conversations.history")) @calls))]
    (try
      (Files/setPosixFilePermissions (.toPath file) (PosixFilePermissions/fromString "rw-------"))
      (spit file "xoxb-fixture-token-only")
      (is (thrown? clojure.lang.ExceptionInfo (slack/configuration nil config)))
      (with-server
        (fn [post port]
          (let [ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                command #(post "/command" ada (assoc % :command (str (random-uuid))))
                invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                see #(post "/observe" % {:rooms [room]})
                view #(get-in (see ada) [:external :rooms room])
                call! #(post "/conversation-source" %1 %2)
                request #(assoc % :path (select-keys (view) [:room :version :memory :generation]))
                pair #(call! ada (request {:action :pair}))
                attach #(call! ada (request {:action :attach}))]
            (is (= room (get-in (post "/command" ada {:op :create-room :command room :title "Founders"}) [:receipt :id])))
            (is (:receipt (command {:op :add-member :room room :person (get-in invite [:receipt :id])})))
            (is (= :ready (:phase (view))))
            (is (nil? (:external (see other))))
            (is (= :denied (:error (call! other (request {:action :pair})))))
            (is (empty? @calls))
            (reset! team "T999")
            (is (= :unavailable (:error (pair))))
            (reset! team "T123")
            (let [original @channel]
              (doseq [change [{:is_private true} {:is_shared true} {:is_archived true} {:is_ext_shared true}
                              {:context_team_id "T999"} {:shared_team_ids ["T123" "T999"]}
                              {:pending_connected_team_ids ["T999"]} {:is_frozen true}]]
                (reset! channel (merge original change))
                (is (= :unavailable (:error (pair)))))
              (reset! channel original))
            (is (:changed (pair)))
            (is (= :declined (:error (attach))))
            (is (= ["slack-read-v1" "T123" "C123" "B123"] ((juxt :action :workspace :channel :bot-id) @review)))
            (is (= 2 (count (:readers @review))))
            (is (zero? (reads)))
            (is (:changed (call! ada (request {:action :cancel}))))
            (reset! approve? true)
            (if (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "slack")]
                (is (zero? exit) err))
              (do (is (:changed (pair))) (is (:memory (attach)))))
            (let [current (await-group view #(seq (:messages %)))
                  rows (:messages current)]
              (is (= ["Ready on Friday"] (mapv :text rows)))
              (is (= rows (get-in (see other) [:external :rooms room :messages])))
              (is (not (str/includes? (pr-str current) "fixture-token")))
              (is (not (str/includes? (pr-str (dissoc (see other) :external)) "Ready on Friday")))
              (doseq [action [:resume :link :erase :take-over]]
                (is (:error (call! ada (request {:action action :text "No"})))))
              (is (= 1 (reads)))
              (reset! history [(assoc row :edited {:ts "1700000002.000111"} :text "Ready on Monday")])
              (swap! now + 66000)
              (let [edit (first (:messages (await-group view #(get-in % [:messages 0 :edited?]))))]
                (is (= "Ready on Monday" (:text edit)))
                (is (= (:id (first rows)) (:id edit))))
              (reset! history [])
              (swap! now + 66000)
              (is (:memory (await-group view #(empty? (:messages %)))))
              (swap! channel assoc :is_member false)
              (swap! now + 66000)
              (is (= :failed (:reason (await-group view #(= :ready (:phase %))))))
              (is (nil? (:external (see other))))
              (is (= 3 (reads)))
              (swap! channel assoc :is_member true)
              ;; Membership may change after preflight while history is in flight.
              (let [started (promise) release (promise)]
                (reset! history [row])
                (reset! block [started release])
                (is (:changed (pair)))
                (is (:memory (attach)))
                (is (true? (deref started 5000 false)))
                (swap! channel assoc :is_member false)
                (deliver release true)
                (is (= :failed (:reason (await-group view #(= :ready (:phase %))))))
                (is (nil? (:external (see other))))
                (swap! channel assoc :is_member true)
                (swap! now + 66000))
              ;; A stalled first history request cannot publish a stale window.
              (let [started (promise) release (promise)]
                (reset! block [started release])
                (is (:changed (pair)))
                (is (:memory (attach)))
                (try
                  (is (true? (deref started 5000 false)))
                  (swap! now + 91000)
                  (is (= :ended (:reason (await-group view #(= :ready (:phase %))))))
                  (finally (deliver release true))))
              ;; Revocation cannot wait for an in-flight provider call to finish.
              (let [started (promise) release (promise)]
                (reset! block [started release])
                (is (:changed (pair)))
                (is (:memory (attach)))
                (try
                  (is (true? (deref started 5000 false)))
                  (post "/logout" ada {})
                  (is (nil? (:external (see other))))
                  (is (= :ended (:reason (await-group #(deref (:state @external)) #(= :ready (:phase %))))))
                  (finally (deliver release true)))))))
        {:external-setup (fn [conn] (reset! external (assoc (slack/configuration ((paired answer) conn) config)
                                                            :request api :now #(deref now))))
         :review-setup (paired answer)})
      (finally (io/delete-file file true)))))

(deftest independent-telegram-pages
  (let [root (.toFile (Files/createTempDirectory "telegram-pages" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        org (random-uuid)
        open (:create (telegram-store/stores root key org))
        a (random-uuid) b (random-uuid)]
    (try
      (doseq [[room text] [[a "First"] [b "Second"]]]
        ((:write-page! (open room)) 1 [{:text text}]))
      (is (= [{:text "First"}] ((:read-page (open a)) 1)))
      (is (= [{:text "Second"}] ((:read-page (open b)) 1)))
      ((:write! (open a)) nil)
      (is (empty? ((:read-page (open a)) 1)))
      (is (= [{:text "Second"}] ((:read-page (open b)) 1)))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest independent-room-connections
  (let [root (.toFile (Files/createTempDirectory "connections" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        rooms (repeatedly 3 #(str (random-uuid)))
        [a b c] rooms
        damaged (str (random-uuid))
        bots {a 101 b 202}
        queues (zipmap (vals bots) (repeatedly #(java.util.concurrent.LinkedBlockingQueue.)))
        api (fn [token method _]
              (let [id (parse-long (first (str/split token #":")))]
                (case method
                  "getMe" {:id id :username (str "Team" id "Bot") :is_bot true :can_read_all_group_messages true}
                  "getWebhookInfo" {:url ""}
                  "getChatMember" {:status "member"}
                  "getChatAdministrators" [{:status "administrator" :user {:id 88}}]
                  "sendMessage" {:message_id 900 :chat {:id (- id)}}
                  "getUpdates" (or (.poll (queues id) 100 java.util.concurrent.TimeUnit/MILLISECONDS) []))))
        enqueue! (fn [id n text]
                   (.add (queues id) [{:update_id n :message {:message_id n :date (quot (System/currentTimeMillis) 1000)
                                                            :from {:id 88 :is_bot false :first_name "Sam"}
                                                            :chat {:id (- id) :title (str "Group " id) :type "supergroup"}
                                                            :text text}}]))
        login #(-> (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}) :token)
        seen (fn [post owner] (get-in (post "/observe" owner {:rooms (vec rooms)}) [:external :rooms]))
        path #(select-keys % [:room :version])
        texts #(mapv :text (:messages %))
        ready? #(and (= ["First"] (texts (get % a))) (= ["Second"] (texts (get % b)))
                     (= "Slack" (get-in % [c :provider])))]
    (try
      (spit (io/file root (str "telegram-" damaged ".sealed")) "unreadable")
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post _]
            (let [owner (login post)
                  read! #(seen post owner)
                  call! #(post "/conversation-source" owner %)
                  connect! #(call! {:action :connect :room %1 :token (str %2 ":fixture_only_123456")})]
              (doseq [room (conj (vec rooms) damaged)]
                (is (:receipt (post "/command" owner {:op :create-room :command room :title (str "Team " room)}))))
              (is (= :locked (get-in (post "/observe" owner {}) [:settings :connections damaged :phase])))
              (is (= :invalid (:error (connect! damaged 303))))
              (is (:changed (connect! a (bots a))))
              (is (= :changed (:error (connect! b (bots a)))))
              (is (:changed (connect! b (bots b))))
              (is (not (:changed (connect! c 303))))
              (doseq [[room id] bots]
                (let [waiting (await-group #(get (read!) room) :pair-command)]
                  (enqueue! id 1 (:pair-command waiting))
                  (let [matched (await-group #(get (read!) room) #(= :matched (:phase %)))]
                    (is (:memory (call! {:action :attach :path (path matched)}))))
                  (enqueue! id 3 (if (= room a) "First" "Second"))))
              (let [all (await-group read! ready?)]
                (is (not= (get-in all [a :memory]) (get-in all [b :memory])))
                (is (= :denied (:error (call! {:action :disconnect :path (assoc (path (get all a)) :room b)}))))
                (is (= #{b} (set (keys (get-in (post "/observe" owner {:rooms [b]}) [:external :rooms]))))))))
          {:stores-setup #(telegram-store/stores root key (organization/id @%))
           :channels-setup #(vector (slack/configuration ((paired (atom :id)) %)
                                                         {:room c :workspace "T123" :channel "C123" :token-file "/unused"}))
           :again (fn [post _]
                    (let [owner (login post)
                          read! #(seen post owner)
                          all (await-group read! ready?)]
                      (is (:changed (post "/conversation-source" owner {:action :erase :path (path (get all a))})))
                      (is (nil? (get (read!) a)))
                      (is (= ["Second"] (texts (get (read!) b))))
                      (is (= :ready (get-in (read!) [c :phase])))
                      (is (not (.exists (io/file root (str "telegram-" a ".sealed")))))
                      (is (.exists (io/file root (str "telegram-" b ".sealed"))))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest a-kept-telegram-history
  (let [root (.toFile (Files/createTempDirectory "history-test" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        room (str (random-uuid))
        token "3377:fixture_only_123456"
        queue (java.util.concurrent.LinkedBlockingQueue.)
        external (atom nil) group (atom -99) organization (atom nil)
        state #(deref (:state @external))
        ids (atom 0)
        message (fn [sender text & [id]]
                  (let [n (swap! ids inc)]
                    {:update_id n :message {:message_id (or id n) :date 1700000000
                                            :from {:id (if (= "Sam" sender) 88 47) :is_bot false :first_name sender}
                                            :chat {:id @group :title "Founders group" :type "supergroup"} :text text}}))
        paired (atom false)
        api (fn [_ method _]
              (case method
                "getMe" {:id 3377 :username "FoundersBot" :is_bot true :can_read_all_group_messages true}
                "getWebhookInfo" {:url ""}
                "getChatMember" {:status "member"}
                "getChatAdministrators" [{:status "administrator" :user {:id 88}}]
                "sendMessage" {:message_id 90000 :chat {:id @group}}
                "getUpdates" (if (and (= :waiting (:phase (state))) (compare-and-set! paired false true))
                               [(message "Sam" (str "/start@FoundersBot " (:challenge (state))))]
                               (or (.poll queue 100 java.util.concurrent.TimeUnit/MILLISECONDS) []))))
        login (fn [post name password] (:token (post "/login" nil {:email (str name "@example.invalid") :password password})))
        look (fn [post person & [history]]
               (get-in (post "/observe" person {:rooms [room] :conversations {room history}}) [:external :rooms room]))
        texts #(mapv :text (:messages %))
        path #(select-keys % [:room :version])
        status (fn [post person] (get-in (post "/observe" person {}) [:settings :connections room]))
        act (fn [post person data] (post "/conversation-source" person (assoc data :path (path (status post person)))))
        page (fn [post person n] (texts (:history (look post person {:page n}))))
        found (fn [post person text] (texts (:history (look post person {:query text}))))
        again
        (fn [post _]
          (let [ada (login post "ada" "correct horse") kim (login post "kim" "second member")
                command #(post "/command" % (assoc %2 :command (str (random-uuid))))]
            (testing "after a restart without a bot the history can still be read, and the group goes on with the same bot only"
              (is (= {:phase :paused :token? false} (select-keys (status post ada) [:phase :token?])))
              (is (= ["Plan A, revised"] (found post kim "plan a")))
              (is (= :invalid (:error (act post ada {:action :resume}))))
              (is (= :invalid (:error (act post ada {:action :resume :token "4488:fixture_only_123456"}))))
              (is (= :denied (:error (act post kim {:action :resume :token token}))))
              (is (:changed (act post ada {:action :resume :token token})))
              (is (= :bound (:phase (await-group #(status post ada) #(= :bound (:phase %)))))))
            (testing "who withdraws disappears from every page, and is no longer shown"
              (is (seq (found post ada "from lee")))
              ;; Also when an old message is changed into the request.
              (.put queue [{:update_id (swap! ids inc) :edited_message (:message (message "Lee" "/forget@FoundersBot" (:from (first (:pages (state))) 2)))}
                           (message "Lee" "Afterwards, from Lee") (message "Sam" "Still here")])
              (is (= "Still here" (last (texts (await-group #(look post ada) #(= "Still here" (last (texts %))))))))
              (is (empty? (found post ada "from lee")))
              (is (= ["Plan A, revised"] (found post ada "plan a"))))
            (testing "the owner can do the same for somebody who asks"
              (let [row (first (:messages (:history (look post ada {:query "plan a"}))))
                    request {:action :erase-person :message (:id row) :page (:page row)}]
                (is (= 1 (:page row)))
                (is (= :denied (:error (act post kim request))))
                (is (:changed (act post ada request)))
                (is (empty? (found post ada "sam")))
                (is (= [] (texts (look post ada)) (page post ada 1)))))
            (testing "a new owner of the room, who has to be an admin, takes the history over"
              (let [person (some #(when (= "Kim" (:name %)) (:id %)) (get-in (post "/observe" ada {}) [:settings :people]))]
                (is (:receipt (command ada {:op :transfer :room room :person person})))
                (is (= :paused (:phase (await-group state #(= :paused (:phase %))))))
                (is (nil? (look post kim)))
                (is (= :denied (:error (act post kim {:action :take-over}))))
                (testing "and who handed the room on can no longer erase it"
                  (is (= :denied (:error (post "/conversation-source" ada {:action :erase :path {:room room :version (:version (state))}}))))
                  (is (nil? (:owner? (status post ada)))))
                (is (:receipt (command ada {:op :set-role :person person :role "admin"})))
                (is (true? (:stale? (status post kim))))
                (is (:changed (act post kim {:action :take-over})))
                (is (= 1 (:pages (look post kim)) (:pages (look post ada))))
                (is (= :denied (:error (act post ada {:action :erase}))))
                (is (false? (:token? (status post kim))))
                (testing "detaching it erases it, and nobody takes it over after that"
                  (is (:receipt (command kim {:op :link-memory :mode "detach" :destination room :memory (:memory (look post kim))})))
                  (is (not= true (:changed (act post kim {:action :take-over}))))
                  (await-group state #(= :empty (:phase %)))
                  (is (nil? (look post kim)))
                  (is (empty? (.listFiles root))))))))]
    (try
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post port]
            (let [ada (login post "ada" "correct horse")
                  read! #(look post ada)
                  command #(post "/command" ada (assoc % :command (str (random-uuid))))
                  request {:action :connect :token token :room room}
                  after (fn [& messages]
                          (let [mark (str "Mark " (random-uuid))]
                            (.put queue (vec (concat messages [(message "Sam" mark)])))
                            (await-group read! #(= mark (last (texts %))))))]
              (is (:receipt (post "/command" ada {:op :create-room :command room :title "Founders"})))
              (if (Boolean/getBoolean "simmis.test.room-mail")
                (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "connect")]
                  (is (zero? exit) err))
                (do (is (:changed (post "/conversation-source" ada request)))
                    (let [matched (await-group read! #(= :matched (:phase %)))]
                      (is (:memory (post "/conversation-source" ada {:action :attach :path (path matched)}))))))
              (let [first-id (inc @ids)]
                (after (message "Sam" "Plan A" first-id) (message "Lee" "Agreed, from Lee"))
                (dotimes [i 12] (apply after (for [n (range 20)] (message "Sam" (str "Note " i "-" n)))))
                (testing "older messages move into pages, where they are read and found"
                  (is (= 1 (:pages (read!))))
                  (is (= 155 (count (texts (read!)))))
                  (is (= ["Plan A" "Agreed, from Lee"] (vec (take 2 (page post ada 1)))))
                  (is (= 100 (count (page post ada 1))))
                  (is (nil? (:history (look post ada {:page 2}))))
                  (is (= ["Note 11-7" "Note 0-7"] (filterv #{"Note 11-7" "Note 0-7"} (found post ada "-7")))))
                (testing "an old message can still be edited by who wrote it"
                  (after {:update_id (swap! ids inc) :edited_message (:message (message "Lee" "Not mine" first-id))}
                         {:update_id (swap! ids inc) :edited_message (:message (message "Sam" "Plan A, revised" first-id))})
                  (is (= "Plan A, revised" (first (page post ada 1))))))
              (testing "nothing can be read from the files"
                (let [files (filter #(.isFile %) (file-seq root))]
                  (is (= 2 (count files)))
                  (is (not-any? #(re-find #"Plan A|Note|fixture" (slurp %)) files))))
              (testing "whoever joins the room reads it, and the connection goes on"
                (let [invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
                      kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))]
                  (is (nil? (look post kim)))
                  (is (empty? (found post kim "plan")))
                  (is (:receipt (command {:op :add-member :room room :person (get-in invite [:receipt :id])})))
                  (is (= ["Plan A, revised"] (found post kim "plan a")))
                  (after)))
              (when (Boolean/getBoolean "simmis.test.room-mail")
                (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "history")]
                  (is (zero? exit) err)))
              (testing "a group that becomes a supergroup goes on, and its new numbers do not touch what was there"
                (.put queue [(assoc-in (message "Sam" nil) [:message :migrate_to_chat_id] -1099)])
                (await-group state #(= -1099 (:chat %)))
                (reset! group -1099)
                (after (message "Sam" "A new start" 5))
                (is (= "Plan A, revised" (first (page post ada 1)))))
              (testing "what arrives while the bot is being disconnected is not kept, though the history can be read"
                (let [receive (fn [s]
                                (telegram/receive! {:external (assoc @external :bot 3377 :handle "@FoundersBot" :state (atom s) :write! identity)
                                                    :fence (Object.) :organization @organization :lookup (constantly nil) :notify! (fn [])}
                                                   (message "Sam" "Too late")))]
                  (is (true? (receive (state))))
                  (is (nil? (receive (dissoc (state) :online?))))))
              (testing "a bot that is removed stops, and the history stays"
                ;; Telegram sends it again, since nobody asked for a later update.
                (let [removal {:update_id (swap! ids inc) :my_chat_member {:chat {:id -1099} :new_chat_member {:status "left"}}}]
                  (.put queue [removal]) (.put queue [removal]))
                (is (= :removed (:reason (await-group #(status post ada) #(= :paused (:phase %))))))
                (is (false? (:online? (read!))))
                (is (= :denied (:error (act post ada {:action :attach}))))
                (is (:changed (act post ada {:action :resume})))
                (await-group read! :online?)
                (after))
              (testing "a disk that cannot be written stops the bot, and the history keeps its place"
                (let [write! (:write! @external) broken (atom true) s (state)
                      copy (assoc @external :state (atom s) :write! (fn [x] (if @broken (throw (ex-info "Full" {})) (write! x))))]
                  (is (thrown? clojure.lang.ExceptionInfo (source/pause! {:external copy :notify! (fn [])})))
                  (is (= [:paused (:rows s) (:pages s)] ((juxt :phase :rows :pages) @(:state copy))))))
              (testing "disconnecting takes the token away and keeps the history"
                (is (:changed (act post ada {:action :disconnect})))
                (is (nil? (:token (state))))
                (is (= ["Plan A, revised"] (found post ada "plan a"))))))
          {:again again
           :stores-setup (fn [conn]
                           (reset! organization conn)
                           (let [capture #(reset! external %)]
                             (-> (telegram-store/stores root key (organization/id @conn))
                                 (update :create #(comp capture %))
                                 (update :saved #(mapv capture %)))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest an-assistant-is-called-by-its-name
  (let [known [{:handle "@var" :name "Vár"} {:handle "@research" :name "Mira Holm"}]
        said (comp second (partial #'telegram-bridge/by-name known))]
    (is (= ["@var, hi" "Hey @var hi" "@research, what is due?" "@research: go" "@var"]
           (map said ["Vár, hi" "Hey var hi" "Mira Holm, what is due?" "research: go" "VAR"])))
    (is (= ["@holm, hi" "@mira, hi"]
           (map (comp second (partial #'telegram-bridge/by-name [{:handle "@mira" :name "Mira"} {:handle "@holm" :name "Mira Holm"}]))
                ["Mira Holm, hi" "Mira, hi"])))
    (is (= "@research, what is due?" (second (#'telegram-bridge/by-name [{:handle "@research" :name "O'Neil"}] "o'neil, what is due?"))))
    (is (= "@var, hi" (said "Va\u0301r, hi")))
    (is (every? nil? (map said ["Various things" "Mira, hello" "Who is Vár?" "" nil "var-iable" "var@example.com is mine" "Var's idea" "var.txt"])))))

(deftest a-room-and-its-telegram-group-are-one
  (let [root (.toFile (Files/createTempDirectory "mirror-test" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        room (str (random-uuid))
        token "3377:fixture_only_123456"
        queue (java.util.concurrent.LinkedBlockingQueue.)
        external (atom nil) organization (atom nil) sent (atom []) changed (atom []) trouble (atom nil) ids (atom 0)
        carried (atom []) heard (atom {}) hosted (atom nil) forgotten (atom nil) away? (atom true) during (atom nil) deliver-file! #(reset! during %) sound (byte-array (range 90))
        ;; What Telegram has under the ID of a file
        contents {"voice" [sound ".oga"] "photo" [(byte-array (range -9 60)) ".jpg"] "doc" [(.getBytes "# Plan\n\nBuy screws.") ".md"]
                  "song" [(byte-array (range 40 100)) ".mp3"] "other" [(byte-array (range 1 50)) ".pdf"]}
        state #(deref (:state @external))
        people {"Ada" 47 "Kim" 88 "Lee" 99}
        message (fn [sender text & [more]]
                  (let [n (swap! ids inc)]
                    {:update_id n :message (merge {:message_id n :date (quot (System/currentTimeMillis) 1000)
                                                   :from {:id (people sender) :is_bot false :first_name sender}
                                                   :chat {:id -99 :title "Founders group" :type "supergroup"} :text text} more)}))
        api (fn [_ method params]
              (case method
                "getMe" {:id 3377 :username "FoundersBot" :is_bot true :can_read_all_group_messages true}
                "getWebhookInfo" {:url ""}
                "getChatMember" {:status "member"}
                "getChatAdministrators" [{:status "administrator" :user {:id 47}}]
                "sendChatAction" true
                ("editMessageText" "deleteMessage") (do (when (= :correcting @trouble) (reset! trouble nil) (throw (ex-info "Trouble" {:error_code 429 :retry_after 1})))
                                                          (swap! changed conj [method (:message_id params) (:text params)]) true)
                "sendMessage" (if-let [failure (first (reset-vals! trouble nil))]
                                (do (when (= :lost failure) (swap! sent conj params))
                                    (throw (ex-info "Trouble" (if (map? failure) failure {}))))
                                {:message_id (+ 1000 (count (swap! sent conj params))) :chat {:id (:chat_id params)}})
                "getUpdates" (or (.poll queue 100 java.util.concurrent.TimeUnit/MILLISECONDS) [])))
        say! (fn [& messages] (.put queue (vec messages)))
        texts #(mapv :text @sent)]
    (try
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post port]
            (let [login (fn [name password] (:token (post "/login" nil {:email (str name "@example.invalid") :password password})))
                  ada (login "ada" "correct horse")
                  command #(post "/command" % (assoc %2 :command (str (random-uuid))))
                  look #(get-in (post "/observe" % {:rooms [room]}) [:external :rooms room])
                  workspace #(get-in (post "/observe" % {:rooms [room]}) [:loaded room])
                  chat (comp :chat workspace)
                  shown #(mapv :text (:messages (look ada)))
                  act (fn [person data] (post "/conversation-source" person (assoc data :path (select-keys (look person) [:room :version]))))
                  write! (fn [person text & [more]] (get-in (command person (merge {:op :post :room room :text text} more)) [:receipt :message]))
                  wait #(await-group % true? 1000)
                  went (fn [text] (wait #(boolean (some #{text} (texts)))) (last (filter #(= text (:text %)) @sent)))
                  told (fn [name] (count (filter #(str/includes? % (str "“" name "” is now " name " in Simmis")) (texts))))
                  link! (fn [person name]
                          (say! (message name "It is me"))
                          (wait #(= "It is me" (last (shown))))
                          (let [id (:id (last (:messages (look person)))) n (told name)]
                            (is (some #{id} (:unknown (look person))))
                            (is (:changed (act person {:action :link :message id})))
                            (is (= [] (:unknown (look person))))
                            (wait #(true? (:linked? (look person))))
                            (is (= (inc n) (told name)))
                            id))]
              (is (:receipt (post "/command" ada {:op :create-room :command room :title "Founders"})))
              (let [invite (command ada {:op :add-person :name "Kim" :email "kim@example.invalid"})
                    kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                    member #(is (:receipt (command ada {:op % :room room :person (get-in invite [:receipt :id])})))
                    agent (str (random-uuid))
                    request {:action :connect :token token :room room}]
                (member :add-member)
                (is (:receipt (post "/command" ada {:op :add-agent :command agent :room room :basis 0 :handle "var" :name "Vár"
                                                      :persona "secretary" :policy "contextual"})))
                ;; Like most assistants, this one uses the model of its room.
                (is (:receipt (command ada {:op :set-room-model :room room :basis (get-in (workspace ada) [:models :version]) :route "rehearsal"})))
                (is (string? (write! ada "Before it was connected")))
                (testing "only the owner connects a room, and is told what is wrong"
                  (is (= :invalid (:error (post "/conversation-source" kim request))))
                  (is (:changed (post "/conversation-source" ada request)))
                  (let [{:keys [pair-command pair-link]} (await-group #(look ada) :pair-command)
                        challenge (second (str/split pair-command #" "))]
                    (is (nil? (look kim)))
                    (is (= (str "https://t.me/FoundersBot?startgroup=" challenge) pair-link))
                    (say! (message "Ada" "/start@FoundersBot guessed") (message "Lee" pair-command))
                    (is (= :not-admin (:problem (await-group #(look ada) :problem))))
                    (say! (message "Ada" pair-command {:sender_chat {:id -99}}))
                    (wait #(= :anonymous (:problem (look ada))))
                    (say! (message "Ada" pair-command)))
                  (is (= :matched (:phase (await-group #(look ada) #(= :matched (:phase %))))))
                  (is (= :denied (:error (act kim {:action :attach}))))
                  (is (:memory (act ada {:action :attach}))))
                (testing "the group is told once, and nothing from before goes there"
                  (wait #(= 1 (count @sent)))
                  (is (str/includes? (first (texts)) "/forget@FoundersBot"))
                  (is (not (str/includes? (pr-str (post "/observe" ada {:rooms [room]})) token))))
                (testing "what anybody says in the room goes to the group, once and as it is now"
                  (let [first-post (write! ada "Hello everyone") second-post (write! kim "Hi [plan](simmis:message/a/b)")]
                    (is (= -99 (:chat_id (went "Ada: Hello everyone"))))
                    (went "Kim: Hi plan")
                    (write! kim "Only in the thread" {:reply first-post})
                    (is (:receipt (command ada {:op :change-message :room room :message first-post :text "Hello all"})))
                    (wait #(= [["editMessageText" 1002 "Ada: Hello all"]] @changed))
                    (reset! trouble :correcting)
                    (is (:receipt (command kim {:op :change-message :room room :message second-post :delete true})))
                    (wait #(= ["deleteMessage" 1003 nil] (last @changed)))))
                (testing "everybody in the group is seen in the room at once, and no assistant is given it"
                  (say! (message "Lee" "Hi from outside") (message "Lee" nil {:photo [{}] :caption "The door"}) (message "Lee" "/start")
                        (message "Lee" nil {:voice {:duration 2 :file_size 15 :file_id "sound"}})
                        (assoc-in (message "Lee" "From a bot") [:message :from :is_bot] true)
                        (assoc-in (message "Lee" "Elsewhere") [:message :chat :id] -22))
                  (wait #(= ["Hi from outside" "[Picture in Telegram] The door" "[Voice message in Telegram]"] (shown)))
                  (is (= 3 (count (:messages (look kim)))))
                  (is (not (str/includes? (pr-str (workspace ada)) "from outside"))))
                (testing "who has not linked an account is told each time how to ask"
                  (say! (message "Lee" "@FoundersBot Who are you?"))
                  (wait #(= 4 (count @sent)))
                  (say! (message "Lee" nil {:photo [{}] :caption "Var, what is this?"}))
                  (wait #(= 5 (count @sent)))
                  (wait #(= 5 (count (shown))))
                  (is (str/includes? (last (texts)) "This is me")))
                (testing "a message is corrected where it was, also when its author has linked an account since"
                  (let [before (message "Ada" "Written before linking")]
                    (say! before)
                    (wait #(= "Written before linking" (last (shown))))
                    (link! ada "Ada")
                    (say! {:update_id (swap! ids inc) :edited_message (assoc (:message before) :text "Corrected")})
                    (wait #(boolean (some #{"Corrected"} (shown))))
                    (is (:changed (act ada {:action :unlink})))
                    (is (empty? (:links (state))))))
                (when (Boolean/getBoolean "simmis.test.room-mail")
                  (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "me")]
                    (is (zero? exit) err)
                    ;; The fake records the send before the bridge publishes the link.
                    (wait #(true? (:linked? (look ada))))
                    (is (= 2 (told "Ada")))
                    (is (:changed (act ada {:action :unlink})))))
                (testing "nobody takes over an account that is linked, and its author can end the link"
                  (let [id (link! ada "Ada")]
                    (is (= :changed (:error (act kim {:action :link :message id}))))
                    (is (= :changed (:error (act kim {:action :link :message "guess"}))))
                    (is (not-any? #{id} (:unknown (look kim))))
                    (say! (message "Ada" "/unlink@FoundersBot"))
                    (wait #(empty? (:links (state))))
                    (is (some #{id} (:unknown (look kim))))
                    (let [n (told "Ada")]
                      (is (:changed (act ada {:action :link :message id})))
                      (wait #(= #{47} (set (keys (:links (state))))))
                      (is (= (inc n) (told "Ada")))
                      (testing "and has one account only"
                        (is (= :changed (:error (act ada {:action :link :message (:id (first (:messages (look ada))))})))))
                      (testing "a link counts only once the group was told"
                        (reset! trouble :refused)
                        (is (:changed (act kim {:action :link :message (:id (first (:messages (look kim))))})))
                        (wait #(and (nil? @trouble) (empty? (:notices (state))) (empty? (:claims (state)))))
                        (is (false? (:linked? (look kim))))
                        (is (seq (:unknown (look kim))))))))
                (testing "a linked person says it in the room, and it does not go back"
                  (let [n (count @sent) said (message "Ada" "Just talking") id (get-in said [:message :message_id])]
                    (say! said said)
                    (let [row (await-group #(some (fn [row] (when (= "Just talking" (:text row)) row)) (chat ada)) :id 400)]
                      (is (= "Ada" (:author row)))
                      (is (some #{(:id row)} (:from-group (look kim)))))
                    (say! {:update_id (swap! ids inc) :edited_message (assoc (:message said) :text "Just talking, really")})
                    (wait #(boolean (some (fn [row] (= "Just talking, really" (:text row))) (chat ada))))
                    (is (= 1 (count (filter #(str/starts-with? (:text %) "Just talking") (chat ada)))))
                    (is (= n (count @sent)) (str id))
                    (is (= 8 (count (shown))))))
                (testing "the files of a linked person are kept in the Memory of the room, in their order"
                  (let [file (fn [k id & [more]] (message "Ada" nil (merge {k (if (= :photo k) [{:file_id "small" :file_size 1} {:file_id id :file_size 60}] {:file_id id :file_size 60})} more)))
                        posted (fn [text] (some #(when (str/includes? (:text %) text) %) (chat ada)))
                        kept (fn [ending] (some #(when (str/ends-with? (:path %) ending) %) (:kept (state))))]
                    (reset! heard {(seq sound) "Vár, please book the room" (seq (first (contents "song"))) "Welcome to the talk"})
                    (say! (file :photo "photo" {:caption "The new door"})
                          (file :document "doc" {:document {:file_id "doc" :file_size 21 :file_name "../Our: plan.md"}})
                          (file :document "other" {:document {:file_id "other" :file_size 30000000 :file_name "Big.pdf"}})
                          (file :voice "voice") (file :audio "song" {:audio {:file_id "song" :file_size 60 :file_name "Talk.mp3"}})
                          (message "Ada" "After the files"))
                    (wait #(boolean (posted "After the files")))
                    (let [[door plan big voice talk] (map posted ["The new door" "Our%20%20plan.md" "Big.pdf" "please book" "Talk.mp3"])]
                      (is (re-matches #"(?s)The new door\nsimmis:memory/.*/Telegram%2F[0-9-]{10}%2F[0-9.]{5}%20Picture%20Ada.jpg" (:text door)))
                      (is (str/includes? (:text big) "up to 20 MB only"))
                      (is (re-matches #"(?s)@var, please book the room\nsimmis:.*Voice%20message%20Ada.oga" (:text voice)) "a voice message that calls an assistant asks it")
                      (wait #(boolean (some (fn [text] (str/includes? text "Local rehearsal")) (texts))))
                      (is (apply < (map #(.indexOf ^java.util.List (mapv :id (chat ada)) (:id %)) [door plan big talk]))))
                    (is (= [true true true nil] (map (comp :new? kept) ["Picture Ada.jpg" "Voice message Ada.oga" "Talk.mp3" "plan.md"])))
                    (testing "and what is said in a longer one is written on a page, named under it"
                      (wait #(str/includes? (:text (posted "Talk.mp3")) "Talk%20transcript.md")))
                    (testing "a corrected caption leaves the file where it is"
                      (say! {:update_id (swap! ids inc)
                             :edited_message (assoc (:message (file :photo "photo" {:caption "The red door"}))
                                                    :message_id (some #(when (= (:id (posted "The new door")) (:post %)) (:remote %)) (:posts (state))))})
                      (wait #(boolean (posted "The red door\nsimmis:memory/"))))))
                (testing "a file that is attached in the room goes to the group after its message"
                  (let [link (re-find #"simmis:memory\S+" (some #(when (str/includes? (:text %) "Our%20%20plan.md") (:text %)) (chat ada)))
                        written (write! kim (str "Look at this\n" link))]
                    (went "Kim: Look at this\n📎 Our  plan.md")
                    (wait #(= 1 (count @carried)))
                    (let [[params name content] (first @carried)]
                      (is (= ["Our  plan.md" "# Plan\n\nBuy screws."] [name content]))
                      (is (= (+ 1001 (.indexOf ^java.util.List (texts) "Kim: Look at this\n📎 Our  plan.md")) (get-in params [:reply_parameters :message_id]))))
                    (is (:receipt (command kim {:op :change-message :room room :message written :delete true})))
                    (wait #(= #{"deleteMessage"} (set (map first (take-last 2 @changed)))))
                    (is (some #{5001} (map second @changed)))
                    (testing "and one that the message does not name any more is taken back"
                      (let [n (count @carried) other (write! kim (str "And this\n" link "\nsimmis:memory/a/1/" (random-uuid) "/%"))]
                        (wait #(= (inc n) (count @carried)))
                        (wait #(empty? (:parcels (state))))
                        (is (:receipt (command kim {:op :change-message :room room :message other :text "And not this"})))
                        (wait #(boolean (some #{(+ 5001 n)} (map second @changed))))
                        (wait #(boolean (some #{"Kim: And not this"} (map peek @changed))))))))
                (testing "a file that an edit adds is sent, too"
                  (let [n (count @carried) link (re-find #"simmis:memory\S+" (some #(when (str/includes? (:text %) "Our%20%20plan.md") (:text %)) (chat ada)))
                        plain (write! kim "Nothing yet")]
                    (went "Kim: Nothing yet")
                    (is (:receipt (command kim {:op :change-message :room room :message plain :text (str "Here it is\n" link)})))
                    (wait #(= (inc n) (count @carried)))))
                (testing "a question from the group is answered in both places"
                  (let [question (message "Ada" "@foundersbot, what is due?" {:message_thread_id 7 :is_topic_message true})]
                    (say! question)
                    (wait #(str/includes? (last (texts)) "Local rehearsal"))
                    (let [{:keys [text reply_parameters message_thread_id]} (last @sent)]
                      (is (str/starts-with? text "Vár: "))
                      (is (= 7 message_thread_id))
                      (is (= (get-in question [:message :message_id]) (:message_id reply_parameters))))
                    (is (some #(= "@var, what is due?" (:text %)) (chat ada)))
                    (let [n (count @sent)]
                      (testing "and a reply to the answer asks again"
                        (say! (message "Ada" "And next week?" {:reply_to_message {:message_id (+ 1000 n) :from {:id 3377}}}))
                        (wait #(= (inc n) (count @sent)))
                        (is (str/includes? (last (texts)) "Local rehearsal"))))))
                (testing "its name is enough, and the room decides who takes what names nobody"
                  (let [asks (fn [said posted]
                               (let [n (count (filter #(str/includes? % "Local rehearsal") (texts)))]
                                 (say! (message "Ada" said))
                                 (wait #(boolean (some #{posted} (map :text (chat ada)))))
                                 (wait #(= (inc n) (count (filter (fn [text] (str/includes? text "Local rehearsal")) (texts)))))))
                        setting #(is (:receipt (command ada {:op :set-agent :room room :agent agent :basis (:agent-version (workspace ada))
                                                             :policy "contextual" :answers %})))
                        quiet (fn [said]
                                (let [n (count @sent)]
                                  (say! (message "Ada" said))
                                  (wait #(boolean (some #{said} (map :text (chat ada)))))
                                  (wait #(empty? (:inbox (state))))
                                  (is (empty? (:asked (state))))
                                  (is (= n (count @sent)))))]
                    (asks "Var do you see this" "@var do you see this")
                    (quiet "Does anybody know?")
                    (setting "questions")
                    (asks "Who has the key?" "Who has the key?")
                    (quiet "I have it")
                    (reset! heard {(seq sound) "Who brings the ladder?"})
                    (let [n (count (filter #(str/includes? % "Local rehearsal") (texts)))]
                      (say! (message "Ada" nil {:voice {:duration 2 :file_size 90 :file_id "voice"}}))
                      (wait #(= (inc n) (count (filter (fn [text] (str/includes? text "Local rehearsal")) (texts))))))
                    (setting "decides")
                    (asks "Then we are done" "Then we are done")
                    (quiet "@Kim are you there?")
                    (setting "mentions")
                    (testing "and somebody who names it is told when none can answer"
                      (let [route #(is (:receipt (command ada {:op :set-room-model :room room :basis (get-in (workspace ada) [:models :version]) :route %})))]
                        (route "off")
                        (say! (message "Ada" "@FoundersBot hello?"))
                        (wait #(str/starts-with? (last (texts)) "Nobody can answer this"))
                        (setting "decides")
                        (let [n (count (filter #(str/starts-with? % "Nobody can answer this") (texts)))]
                          (say! (message "Ada" "Vár, are you there?"))
                          (wait #(= (inc n) (count (filter (fn [text] (str/starts-with? text "Nobody can answer this")) (texts))))))
                        (setting "mentions")
                        (route "rehearsal")))))
                (testing "and so is one from the room"
                  (is (:receipt (command ada {:op :ask-model :room room :agent agent :text "@var And here?"})))
                  (went "Ada: @var And here?")
                  (let [remote (+ 1001 (.indexOf ^java.util.List (texts) "Ada: @var And here?"))]
                    (wait #(= remote (get-in (last @sent) [:reply_parameters :message_id])))))
                (testing "the owner decides who else may ask, as in the room"
                  (link! kim "Kim")
                  (say! (message "Kim" "@var And me, @Kim?"))
                  (wait #(str/includes? (last (texts)) "cannot ask"))
                  (is (= 1 (count (filter #(= "@var And me, @Kim?" (:text %)) (chat ada)))))
                  (is (= 1 (count (:refused (look ada)))) "and the owner is told who could not")
                  (when (Boolean/getBoolean "simmis.test.room-mail")
                    (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "allow")]
                      (is (zero? exit) err)
                      (say! (message "Kim" "@var And now?"))
                      (wait #(boolean (some (fn [{:keys [text]}] (= "@var And now?" text)) (chat ada))))
                      (wait #(str/includes? (last (texts)) "Local rehearsal")))))
                (testing "what may have arrived is not sent again, and what Telegram put off is"
                  (reset! trouble :lost)
                  (let [post-id (write! ada "Did it arrive?")]
                    (wait #(= [post-id] (:uncertain (look ada))))
                    (reset! trouble {:error_code 429 :retry_after 3})
                    (let [later (write! ada "Too early") never (write! ada "Never mind")]
                      (wait #(nil? @trouble))
                      (is (:receipt (command ada {:op :change-message :room room :message later :text "A little later"})))
                      (is (:receipt (command ada {:op :change-message :room room :message never :delete true})))
                      (went "Ada: A little later")
                      (is (not-any? #{"Ada: Too early" "Ada: Never mind"} (texts))))
                    (is (= [1 1] (map (frequencies (texts)) ["Ada: Did it arrive?" "Ada: A little later"])))
                    (is (= :denied (:error (act kim {:action :checked :seen [post-id]}))))
                    (is (:changed (act ada {:action :checked :seen ["not seen"]})))
                    (is (= [post-id] (:uncertain (look ada))))
                    (is (:changed (act ada {:action :checked :seen [post-id]})))
                    (is (empty? (:uncertain (look ada))))))
                (testing "a crash while sending counts as uncertain"
                  (let [s (atom (-> (state) (dissoc :online?) (assoc :sending {:id "x" :post "x"} :inbox [] :asked [])))]
                    (telegram-bridge/drive! {:external (assoc @external :state s :write! identity :busy (atom #{}) :tries (atom {})) :fence (Object.)
                                             :organization @organization :notify! (fn []) :connections (atom {})})
                    (is (nil? (:sending @s)))
                    (is (= ["x"] (map :post (:uncertain @s))))))
                (when (Boolean/getBoolean "simmis.test.room-mail")
                  (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "mirror")]
                    (is (zero? exit) err)
                    (went "Ada: From the browser")))
                (testing "who sends /forget is gone from the room and left out, and can come back"
                  (reset! forgotten (:kept (state)))
                  (let [{:keys [memory path]} (some #(when (str/ends-with? (:path %) "plan.md") %) @forgotten)
                        conn ((:file-conn @hosted) memory)
                        generation (parse-long (second (re-find #"simmis:memory/[^/]+/([0-9]+)/" (str/join (map :text (chat ada))))))
                        file! #(is (:receipt (command ada (merge {:room room :memory memory :generation generation :basis (files/head conn)} %))))]
                    (file! {:op :arrange-files :kind "delete" :files [{:path path}]})
                    (file! {:op :save-file :path path :text "Something else"}))
                  (is (:changed (act ada {:action :unlink})) "also what they said before they unlinked themselves")
                  (say! (message "Ada" "/forget@FoundersBot") (message "Lee" "/forget@FoundersBot")
                        (message "Lee" "Not shown") (message "Ada" "Not shown") (message "Lee" "/join@FoundersBot") (message "Lee" "Back again"))
                  (wait #(= ["It is me" "Back again"] (shown)))
                  (wait #(not-any? (fn [row] (str/starts-with? (:text row) "Just talking")) (chat ada)))
                  (wait #(empty? (:forget (state))))
                  (is (= [] (:kept (state))))
                  (let [conn ((:file-conn @hosted) (:memory (first @forgotten)))]
                    (is (= 5 (count @forgotten)))
                    (let [left (filter #(str/starts-with? % "Telegram/") (map :path (:files (files/tree conn))))]
                      (is (= 1 (count left)) "a later file of the same name is not theirs")
                      (is (str/ends-with? (first left) "Our  plan 2.md")))
                    (doseq [{oid :digest} @forgotten :when oid]
                      (is (= :erased (:state (large/about conn {:oid oid}))))))
                  (is (not-any? #(= "Not shown" (:text %)) (chat ada)))
                  (is (some #(= "A little later" (:text %)) (chat ada)) "what was written in the room stays"))
                (testing "a file is not saved for somebody who unlinks their account while it is on its way"
                  (deliver-file! #(is (:changed (act kim {:action :unlink}))))
                  (let [came (promise) keep! operations/keep-file!]
                    (with-redefs [operations/keep-file! (fn [& args] (let [result (apply keep! args)] (deliver came result) result))]
                      (say! (message "Kim" nil {:document {:file_id "other" :file_size 49 :file_name "Late.pdf"}}))
                      (is (= {:error :denied} (deref came 10000 nil)))))
                  (wait #(empty? (:forget (state))))
                  (is (empty? (:inbox (state))))
                  (is (not-any? #(str/ends-with? (:path %) "Late.pdf") (:files (files/tree ((:file-conn @hosted) (:memory (first @forgotten))))))))
                (testing "who leaves the room says nothing more in it, but is still heard as a member of the group"
                  (member :remove-member)
                  (wait #(empty? (:links (state))))
                  (say! (message "Kim" "@FoundersBot One more?"))
                  (wait #(= "@FoundersBot One more?" (last (shown)))))
                (testing "nothing that is said while it is disconnected goes out later"
                  (is (:changed (act ada {:action :disconnect})))
                  (write! ada "Between us")
                  (is (:receipt (command ada {:op :change-message :room room :delete true
                                              :message (:id (some #(when (= "A little later" (:text %)) %) (chat ada)))})))
                  (wait #(false? (boolean (get-in (post "/observe" ada {}) [:settings :connections room :stopping?]))))
                  (let [n (count @sent)]
                    (is (:changed (act ada {:action :resume :token token})))
                    (wait #(< n (count @sent)))
                    (write! ada "Again for all")
                    (went "Ada: Again for all")
                    (is (not-any? #{"Ada: Between us"} (texts)))
                    (testing "but what was deleted meanwhile is deleted there, too"
                      (wait #(= "deleteMessage" (first (last @changed))))
                      (is (= (+ 1001 (.indexOf ^java.util.List (texts) "Ada: A little later")) (second (last @changed))))))))))
          {:credit 1000000 :allowance 100000
           :test-host hosted
           :telegram-files {:fetch (fn [_ id] (when-let [act! (first (reset-vals! during nil))] (act!))
                                     (let [[bytes extension] (contents id)] {:bytes bytes :extension extension}))
                            :send! (fn [_ params name size in]
                                     (let [bytes (.readAllBytes ^java.io.InputStream in)]
                                       (is (= size (alength bytes)))
                                       {:message_id (+ 5000 (count (swap! carried conj [params name (String. bytes "UTF-8")]))) :chat {:id (:chat_id params)}}))}
           :transcribe-file (fn [bytes]
                              (when (and (= (seq sound) (seq bytes)) (first (reset-vals! away? false)))
                                (throw (ex-info "The speech program was started again" {:reason :unavailable})))
                              {:chunks (when-let [text (@heard (seq bytes))] [{:start-seconds 0.0 :text text}])})
           :stores-setup (fn [conn]
                           (reset! organization conn)
                           (update (telegram-store/stores root key (organization/id @conn)) :create
                                   (fn [create] #(reset! external (create %)))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest pairing-that-nobody-finishes-says-so
  (let [host {:external {:now (constantly 100) :state (atom nil)}}
        why @#'telegram-connection/why]
    (is (= :expired (why (:external host) {:until 100})))
    (is (= :ended (why (:external host) {:until 101})))
    (is (= :ended (why (:external host) {:until 1 :path {}})))))

(deftest private-replies-are-only-simulated
  (let [file (java.io.File/createTempFile "private-reply" ".json")
        running (atom nil)]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (with-server
        (fn [post port]
          (let [login #(-> (post "/login" nil {:email %1 :password %2}) :token)
                owner (login "ada@example.invalid" "correct horse")
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :role "admin" :name "Eve" :email "other@example.invalid"})
                admin (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                offer #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))
                connect! #(post "/mail-connection" owner (assoc (select-keys (offer) [:selection :revision]) :connect %))
                _ (is (:changed (connect! true)))
                {:keys [selection generation]} (offer)
                scope {:memory selection :generation generation :conversations? true}
                read! #(get-in (post "/observe" owner {:browsers {"tab" %}}) [:browsers "tab" :data])
                listing (loop [n 80]
                          (let [result (read! scope)]
                            (if (or (:rows result) (zero? n)) result
                                (do (Thread/sleep 25) (recur (dec n))))))
                detail (assoc scope :thread "pair" :revision (:revision listing))
                slot #(get-in (read! detail) [:replies "a"])
                request (fn [action] {:request detail :message "a" :action action :basis (:version (slot))})
                act! #(post "/mail-reply" owner %)
                body {:to "bob@example.invalid" :text "Only in the private review"}
                review! #(act! (merge (request :review) body))
                host @running
                actor (first (keys (get-in host [:mail :sources])))
                refresh! (fn [copy]
                           (spit file (json/write-value-as-string copy))
                           (#'mail/refresh! host [actor selection]))]
            (is (= 2 (count (:rows listing))))
            (is (string? admin))
            (is (= :denied (:error (post "/mail-reply" admin (request :edit)))))
            (is (= :invalid (:error (act! (assoc-in (request :edit) [:request :room] "sales")))))
            (is (= :denied (:error (act! (assoc (request :edit) :message "c")))))
            (is (= :stale (:error (act! (request :simulate)))))
            (is (:changed (act! (request :edit))))
            (doseq [change [{:to "a@example.org,b@example.org"} {:to "a@example.org\nBcc: b@example.org"}
                            {:from "another@example.org"} {:text " "} {:text (apply str (repeat 32769 "a"))}
                            {:attachments []} {:bcc "b@example.org"}]]
              (is (= :invalid (:error (act! (merge (request :review) body change))))))
            (is (:changed (review!)))
            (is (= body (select-keys (slot) [:to :text])))
            (is (= "personal@example.invalid" (:reply-from (read! detail))))
            (is (= listing (read! scope)))
            (let [other (read! (assoc detail :thread "different"))
                  preview (read! (assoc detail :preview {:message "a"}))]
              (is (= (:head listing) (:head other)))
              (is (empty? (:replies other)))
              (is (= ["Private agenda"] (mapv :text (:messages preview))))
              (is (not (str/includes? (pr-str preview) (:text body)))))
            (let [old (request :simulate)
                  edit (request :edit)
                  encode @#'server/encode]
              (testing "editing during encoding prevents delivery of an outdated review"
                (let [reply (with-redefs [server/encode
                                          (fn [exchange value]
                                            (let [out (encode exchange value)]
                                              (when (get-in value [:browsers "tab" :data :replies "a"])
                                                (is (:changed (act! edit))))
                                              out))]
                              (post "/observe" owner {:browsers {"tab" detail}}))]
                  (is (= :changed (:error reply)))
                  (is (nil? (:browsers reply)))))
              (is (= :stale (:error (act! old))))
              (is (:changed (review!)))
              (is (= :stale (:error (act! old)))))
            (let [confirm (request :simulate)
                  receipt {:simulated (:basis confirm)}]
              (is (= :invalid (:error (act! (assoc confirm :to "other@example.org")))))
              (refresh! (assoc sample-mail :observed 2000))
              (let [results (mapv (fn [_] (future (act! confirm))) (range 2))]
                (is (= [receipt receipt] (mapv #(dissoc @% :status) results))))
              (is (= :simulated (:state (slot))))
              (is (= 2000 (:observed (slot))))
              (is (pos-int? (:at (slot))))
              (is (= (:basis confirm) (:occurrence (slot))))
              (is (:changed (act! (request :discard))))
              (is (nil? (:text (slot))))
              (is (= :stale (:error (act! confirm)))))
            (is (:changed (act! (request :edit))))
            (is (:changed (review!)))
            (let [confirm (request :simulate)]
              (refresh! (update sample-mail :messages conj (assoc (first (:messages sample-mail)) :id "new")))
              (is (= :changed (:error (act! confirm))))
              (refresh! sample-mail)
              (is (nil? (slot)))
              (is (= :stale (:error (act! confirm)))))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/mail-reply.cjs" (str port))]
                (is (zero? exit) err)))
            (is (:changed (act! (request :edit))))
            (is (:changed (review!)))
            (let [confirm (request :simulate)]
              (is (:changed (connect! false)))
              (is (= :denied (:error (act! confirm))))
              (is (:changed (connect! true)))
              (is (= :denied (:error (act! confirm)))))))
        (assoc (private-mail file file) :test-host running))
      (finally (io/delete-file file)))))

(deftest private-mail-selection
  (let [answer (atom nil)
        file (java.io.File/createTempFile "private-mail" ".json")
        work (java.io.File/createTempFile "work-mail" ".json")]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (spit work (json/write-value-as-string
                  (-> sample-mail (dissoc :google-account) (assoc :address "work@example.invalid" :provider "briefkasten")
                      (assoc-in [:messages 1 :text] "Work agenda"))))
      (is (thrown? Exception (mail/load-folder (assoc sample-mail :file (str file) :folder "Other"))))
      (with-server
        (fn [post _]
          (let [login #(-> (post "/login" nil {:email %1 :password %2}) :token)
                owner (login "ada@example.invalid" "correct horse")
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :name "Kim" :email "kim@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                observe #(post "/observe" %1 {:browsers {"tab" %2}})
                response [:browsers "tab" :data]
                owned #(filterv :private? (:owned (post "/observe" % {})))
                settings #(get-in (post "/observe" % {}) [:settings :personal :mail])
                [offer office] (settings owner)
                select! #(post "/mail-connection" %1 (assoc (select-keys %2 [:selection :revision]) :connect %3))]
            (is (some? other))
            (is (= false (:connected? offer)))
            (is (empty? (owned owner)))
            (is (nil? (settings other)))
            (is (= :stale (:error (select! other offer true))))
            (is (true? (:changed (select! owner offer true))))
            (is (true? (:changed (select! owner office true))))
            (let [[active second-account] (settings owner)
                  scope {:memory (:selection active) :generation (:generation active) :conversations? true}
                  work-scope {:memory (:selection second-account) :generation (:generation second-account) :conversations? true}
                  load-list (fn [scope]
                              (loop [n 40]
                                (let [reply (observe owner scope)]
                                  (if (and (pos? n) (or (= :changed (:error reply))
                                                        (= :loading (get-in reply (conj response :error)))))
                                    (do (Thread/sleep 25) (recur (dec n)))
                                    (get-in reply response)))))
                  listing (load-list scope)
                  work-list (load-list work-scope)
                  work-detail (assoc work-scope :thread "pair" :revision (:revision work-list))
                  detail (assoc scope :thread "pair" :revision (:revision listing))
                  read-mail #(get-in (observe owner %) response)]
              (is (:connected? active))
              (is (= #{(:memory scope) (:memory work-scope)} (set (map :id (owned owner)))))
              (is (every? #(and (:read-only? %) (some #{:conversations} (:capabilities %))
                                (not (or (:git %) (:book %) (:manage? %) (:rename? %)))) (owned owner)))
              (is (empty? (owned other)))
              (is (empty? (filter :private? (:owned (post "/command" owner {:op :rooms})))))
              (is (= :denied (:error (post "/command" owner (assoc (dissoc scope :conversations?) :op :files)))))
              (is (= :denied (:error (read-mail (assoc scope :room "borrowed")))))
              (let [both (:browsers (post "/observe" owner {:browsers {"a" detail "b" work-detail}}))]
                (is (= ["Private agenda" "Work agenda"]
                       (mapv #(get-in both [% :data :messages 0 :text]) ["a" "b"]))))
              (is (= "Work agenda" (get-in (read-mail work-detail) [:messages 0 :text])))
              (is (= :changed (:error (read-mail (assoc detail :memory (:selection second-account))))))
              (is (= :changed (:error (read-mail (assoc work-detail :revision (:revision listing))))))
              (is (= "Private agenda" (get-in (read-mail detail) [:messages 0 :text])))
              (is (= [2 1] (mapv :count (:rows listing))))
              (is (not (str/includes? (pr-str listing) "SGk=")))
              (is (= ["pair"] (mapv :thread (:rows (read-mail (assoc scope :query "AGENDA"))))))
              (is (= :changed (:error (read-mail (assoc detail :revision "stale")))))
              (is (= :denied (:error (read-mail (update detail :generation inc)))))
              (is (= {:unchanged? true}
                     (get-in (post "/observe" owner {:browsers {"tab" detail} :heads {"tab" (:head listing)}}) response)))
              (is (= :denied (get-in (observe other detail) (conj response :error))))
              (let [messages (:messages (read-mail detail))]
                (is (= ["a" "b"] (mapv :id messages)))
                (is (= "SGk=" (get-in messages [0 :attachments 0 :data])))
                (is (not (str/includes? (pr-str messages) "unprojected"))))
              (check-private-preview post owner other (get-in invite [:receipt :id]) detail answer)
              (testing "a disconnect during response encoding discards the private reply"
                (let [encode @#'server/encode
                      response (with-redefs [server/encode
                                             (fn [exchange value]
                                               (let [out (encode exchange value)]
                                                 (when (get-in value (conj response :messages))
                                                   (select! owner active false))
                                                 out))]
                                 (observe owner detail))]
                  (is (= :changed (:error response)))
                  (is (nil? (:browsers response)))))
              (is (= :denied (:error (read-mail detail))))
              (is (= :stale (:error (select! owner offer true))))
              (is (= [false true] (mapv :connected? (settings owner))))
              (is (= [(:memory work-scope)] (mapv :id (owned owner))))
              (is (:changed (select! owner (first (settings owner)) true)))
              (is (= :denied (:error (read-mail detail))))
              (is (= "Work agenda" (get-in (read-mail work-detail) [:messages 0 :text]))))))
        (assoc (private-mail file work) :review-setup (paired answer)))
      (finally (io/delete-file file) (io/delete-file work)))))

(deftest a-message-looks-as-it-will-while-typing
  (when (Boolean/getBoolean "simmis.test.room-mail")
    (with-server
      (fn [post port]
        (let [ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))]
          (is (:receipt (post "/command" ada {:op :create-room :command (str (random-uuid)) :title "Team"})))
          (let [{:keys [exit err]} (shell/sh "node" "test/message-box.cjs" (str port))]
            (is (zero? exit) err)))))))

(deftest a-linked-page-has-a-card
  (let [asked (atom []) picture "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"
        page "https://example.com/screws_(metal)" film "https://youtu.be/jNQXAC9IVRw"]
    (with-server
      (fn [post port]
        (let [login (fn [email password] (:token (post "/login" nil {:email email :password password})))
              ada (login "ada@example.invalid" "correct horse")
              eve (:token (post "/join" nil {:invitation (:invitation (post "/command" ada {:op :add-person :command (str (random-uuid)) :name "Lee" :email "lee@example.invalid"}))
                                             :password "second member"}))
              room (get-in (post "/command" ada {:op :create-room :command (str (random-uuid)) :title "Team"}) [:receipt :id])
              message (get-in (post "/command" ada {:op :post :room room :command (str (random-uuid))
                                                    :text (str "See " page ", and (" film "). Not `https://example.com/code` or https://example.com/nothing")}) [:receipt :message])
              card (fn [who link & [other]] (post "/link-card" who {:room room :message (or other message) :link link}))]
          (is (= "A page about screws" (:title (card ada page))))
          (testing "is only fetched for what somebody wrote in a message that one can read"
            (reset! asked [])
            (is (= [:invalid :invalid :invalid]
                   (map :error [(card eve page) (card ada "https://example.com/other") (card ada page (str (random-uuid)))])))
            (is (= [] @asked)))
          (when (Boolean/getBoolean "simmis.test.room-mail")
            (let [{:keys [exit err]} (shell/sh "node" "test/link-card.cjs" (str port))]
              (is (zero? exit) err)))))
      {:link-card (fn [link]
                    (swap! asked conj link)
                    (condp = link
                      page {:title "A page about screws" :text "All of them" :site "Example" :image picture}
                      film {:title "A film" :site "YouTube" :video "jNQXAC9IVRw" :image picture}
                      {}))})))

(defn -main []
  (let [result (t/run-tests 'is.simm.desktop.server-test 'is.simm.desktop.room-calendar-test 'is.simm.desktop.drive-import-test 'is.simm.desktop.live-test 'is.simm.desktop.camera-test
                             'is.simm.desktop.link-card-test)]
    (System/exit (if (t/successful? result) 0 1))))

(deftest calendar-copy-needs-its-own-decision
  (let [running (atom nil)
        sent (atom [])
        transport (atom (constantly :created))
        opened (atom nil)
        event {:title "Budget" :from "2027-01-04T09:00-08:00" :until "2027-01-04T09:30-08:00"}
        login #(:token (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
        original (atom nil)]
    (with-server
      (fn [post port]
        (let [ada (login post)
              actor (get-in (post "/observe" ada {}) [:settings :personal :id])
              room (str (random-uuid))
              command #(post "/command" ada (merge {:room room :command (str (random-uuid))} %))
              accounts #(get-in (post "/observe" ada {}) [:settings :personal :external-accounts])
              send! #(post "/room-calendar" ada %)
              observe #(post "/observe" ada {:rooms [room]})
              connect! (fn []
                         (let [id (:id (first (filter :add? (accounts))))
                               [headers body] (proxy-request port "/connections"
                                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada)
                                                {:action :connect :id id :address "work@example.invalid" :confirm "correct horse"})
                               cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))]
                           (is (str/includes? (first (proxy-request port
                                                      (str "/connections/callback/example?" (:url (edn/read-string body)))
                                                      (str "Cookie: " cookie) nil)) "/connections/connected"))
                           (first (filter :revision (accounts)))))]
          (is (:receipt (post "/command" ada {:op :create-room :command room :title "Operations"})))
          (let [{:keys [id revision]} (connect!)
                state (:state ((:lookup @running) room))
                ;; Stand in for the published assistant response. Use real
                ;; room decisions, connector callbacks and private storage.
                add! (fn []
                       (let [request (str (random-uuid)) run (str (random-uuid))
                             _ (command {:op :post :text "Review the time."})
                             message (:id (last (get-in (observe) [:loaded room :chat])))]
                         (swap! state #(-> %
                                         (assoc-in [:trigger-run message] run)
                                         (assoc-in [:turns run] {:run run :response message :actor actor
                                                                 :published? true :status :completed})
                                         (requests/admit run [{:id request :event event}])))
                         (is (:receipt (command {:op :answer-request :request request :answer "do"
                                                 :event (assoc event :people "Sam and Kim")})))
                         {:action :copy-event :room room :request request :account id :revision revision
                          :guests ["sam@example.invalid"] :event event :confirm "correct horse"}))
                data (add!)
                outcome #(get-in (observe) [:settings :personal :calendar-copies (:request %) :outcome])]
            (reset! original data)
            (is (nil? (outcome data)))
            (is (= :login (:error (send! (dissoc data :confirm)))))
            (doseq [bad [(assoc data :revision (str (random-uuid)))
                         (assoc data :account (str (random-uuid)))
                         (assoc data :room (str (random-uuid)))
                         (assoc data :guests ["Sam"])
                         (assoc data :guests ["sam@example.invalid" "SAM@example.invalid"])
                         (assoc data :guests (vec (for [n (range 11)] (str n "@example.invalid"))))
                         (assoc data :calendar "another")
                         (assoc-in data [:event :title] "Changed")]]
              (is (:error (send! bad))))
            (is (empty? @sent))
            (if (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/workspace/calendar.cjs" (str port) "" room "copy")]
                (is (zero? exit) err))
              (is (= :created (:outcome (send! data)))))
            (is (= :created (outcome data)))
            (is (= (assoc event :guests (:guests data)) (dissoc (first @sent) :id)))
            (is (not (str/includes? (pr-str (observe)) "sam@example.invalid")))
            (is (not (str/includes? (pr-str (command {:op :workspace})) "work@example.invalid")))
            (is (:error (send! (assoc data :guests []))))
            (is (= 1 (count @sent)))
            (let [lost (add!)]
              (reset! transport (fn [_] (throw (java.io.IOException. "ack lost"))))
              (is (= :unknown (:outcome (send! lost))))
              (is (:error (send! lost)))
              (is (= :unknown (outcome lost)))
              (is (= 2 (count @sent))))
            (let [cancel (add!)]
              (reset! opened #(command {:op :answer-request :request (:request cancel) :answer "undo"}))
              (is (:error (send! cancel)))
              (is (= 2 (count @sent)))
              (reset! opened nil))
            (let [empty-copy (assoc (add!) :guests [])]
              (reset! transport (constantly :rejected))
              (is (= :rejected (:outcome (send! empty-copy))))
              (reset! transport (constantly :created))
              (is (= :created (:outcome (send! empty-copy))))
              (is (= [] (:guests (last @sent))))
              (is (= 4 (count @sent)))))))
      {:test-host running :origin "https://desk.invalid" :authority "desk.invalid"
       :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
       :organization-id (random-uuid)
       :again (fn [post _]
                (let [ada (login post)]
                  (is (:error (post "/room-calendar" ada @original)))
                  (is (= 4 (count @sent)))))
       :account-setup
       (fn [conn]
         (let [base {:person (str (:id (organization/account @conn "ada@example.invalid")))
                     :provider :example :permission :calendar-write :label "Example" :description "Create events"}]
           [(assoc base :for-address
                   (fn [address]
                     (merge base
                       {:address address :binding 1 :callback-state identity
                        :begin (fn [_ state] {:url state})
                        :complete! (fn [& _] {:subject address :credential "private"})
                        :open! (fn [_ _]
                                 (when-let [f @opened] (f))
                                 {:subject address
                                  :transport (fn [entry] (swap! sent conj entry) (@transport entry))})})))]))})))

(deftest calendar-review-binds-the-guests-and-the-account
  (let [owner (random-uuid) room (random-uuid) actor (str owner)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        root (.toFile (Files/createTempDirectory "calendar-review" (make-array FileAttribute 0)))
        entry {:title "Planning" :from "2027-02-04T12:00Z" :until "2027-02-04T12:45Z"}
        data {:room (str room) :request (str (random-uuid)) :action :copy-event :event entry
              :account (str (random-uuid)) :revision (str (random-uuid))
              :guests ["kim@example.invalid"] :confirm "unused"}
        state (atom {:requests {(:request data) {:event entry :by actor :status :done}}})
        target (atom {:subject "verified" :address "work@example.invalid" :provider :example})
        sent (atom [])]
    (try
      (with-mail-organization config owner room
        (fn [host _]
          (let [host (assoc host :private-root root :organization-id (random-uuid) :wake! identity
                            :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
                            :lookup (constantly {:state state})
                            :external-accounts {:calendar-writer (fn [& _] @target)
                                                :transport (fn [& _] (fn [e] (swap! sent conj e) :created))})
                copy! (fn [review] (calendar-delivery/change! (assoc-in host [:reviewers actor] review)
                                                             actor (constantly true) data))]
            (is (= :declined (:error (copy! (constantly "no")))))
            (is (= :changed (:error (copy! (fn [{:keys [review id]}]
                                             (is (= (merge entry {:action "calendar-copy-v1" :room (str room)
                                                                  :guests (:guests data) :provider :example
                                                                  :address "work@example.invalid"}) review))
                                             (swap! target assoc :subject "replacement")
                                             id)))))
            (is (empty? @sent))
            (let [held (promise) finish (promise)
                  slow (future (copy! (fn [{:keys [id]}] (deliver held true) (deref finish 5000 nil) id)))]
              (try
                (is (deref held 5000 nil))
                (is (:error (copy! :id)))
                (finally (deliver finish true)))
              (is (= :created (:outcome (deref slow 5000 nil))))
              (is (:error (copy! :id)))
              (is (= 1 (count @sent)))))))
      (finally (d/delete-database config)
               (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))
