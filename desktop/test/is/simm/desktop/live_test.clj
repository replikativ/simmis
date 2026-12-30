(ns is.simm.desktop.live-test
  "Viewers of a shared world over real connections."
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [is.simm.desktop.live :as live]
            [is.simm.desktop.worlds :as worlds]
            [jsonista.core :as json]
            [kabel.middleware.cbor :refer [cbor]]
            [kabel.peer :as peer]
            [kabel.pubsub :as pubsub]
            [kabel.pubsub.protocol :as proto]
            [superv.async :refer [<?? S]]))

(def ^:private rules
  "(defn init [_] {:log []})
   (defn step [state inputs {:keys [tick]}]
     (reduce (fn [s {:keys [i by]}] (update s :log conj [by i])) (assoc state :tick tick) inputs))
   (defn view [state] state)")

(def ^:dynamic *live* nil)
(def ^:dynamic *folder* nil)

(defn- with-live
  "A server, which goes on with what an earlier one left."
  [f]
  (let [port (with-open [socket (java.net.ServerSocket. 0)] (.getLocalPort socket))
        live (live/open! "127.0.0.1" port nil (worlds/service (str *folder*)))]
    (try (binding [*live* live] (f)) (finally (live/close! live) (worlds/close! live)))))

(use-fixtures :each
  (fn [f]
    (let [folder (.toFile (java.nio.file.Files/createTempDirectory "simmis-live-" (make-array java.nio.file.attribute.FileAttribute 0)))]
      (try (binding [*folder* folder] (with-live f))
           (finally (run! #(io/delete-file % true) (reverse (file-seq folder))))))))

(defn- within [ms f]
  (loop [n (quot ms 20)] (or (f) (when (pos? n) (Thread/sleep 20) (recur (dec n))))))

(defn- connect! [ticket & [slow]]
  (let [frames (atom [])
        client (peer/client-peer S (random-uuid) (pubsub/make-pubsub-peer-middleware {}) cbor)
        ready (promise)
        strategy (reify proto/PSyncStrategy
                   (-init-client-state [_] (doto (async/chan 1) (async/put! {})))
                   (-apply-handshake-item [_ _] (doto (async/chan 1) (async/put! {:ok true})))
                   (-apply-publish [_ text]
                     (async/go (when slow (async/<! (async/timeout slow)))
                               (swap! frames conj (json/read-value text json/keyword-keys-object-mapper))
                               {:ok true})))]
    (<?? S (peer/connect S client (str "ws://127.0.0.1:" (:address *live*) "/")))
    (<?? S (pubsub/subscribe! client #{ticket} {:strategies {ticket strategy}
                                               :on-handshake-complete (fn [_] (deliver ready true))}))
    {:frames frames :ready ready :close! #(peer/disconnect! client)
     :act! (fn [op & [value n target]]
             (<?? S (pubsub/publish! client ticket (json/write-value-as-string {:op op :value value :n n :target target}))))}))

(defn- watch! [name & {:keys [source slow] :or {source {:text rules}}}]
  (let [viewer (str name "-" (random-uuid))
        {:keys [ticket]} (live/ticket! *live* :town {:viewer viewer :actor name
                                                     :source #(when-let [s (if (map? source) source @source)]
                                                                (assoc s :person name))})
        {:keys [ready] :as c} (connect! ticket slow)]
    (is (deref ready 5000 false))
    (assoc c :viewer viewer :ticket ticket)))

(defn- inputs [frame by] (keep (fn [[who i]] (when (= by who) i)) (get-in frame [:state :log])))

(deftest acts-arrive-in-order-and-none-gets-lost
  (let [a (watch! "Ada") b (watch! "Ben" :slow 250)]
    (dotimes [i 500]
      ((:act! a) :input {:i i} (inc i))
      ((:act! b) :input {:i i} (inc i)))
    (doseq [{:keys [frames viewer]} [a b]]
      (is (within 20000 #(= 1000 (count (get-in (peek @frames) [:state :log])))))
      (is (= (range 500) (inputs (peek @frames) "Ada")))
      (is (= (range 500) (inputs (peek @frames) "Ben")))
      (is (apply < (map :tick @frames)))
      (testing "a frame contains exactly the inputs it says it does"
        (is (every? (fn [{:keys [seen] :as f}]
                      (= (get seen (keyword viewer) 0) (count (inputs f (subs viewer 0 3)))))
                    @frames))))
    (testing "a slow viewer skips frames but stays close to the present"
      (is (< (count @(:frames b)) (count @(:frames a))))
      (is (within 3000 #(< (- (:tick (peek @(:frames a))) (:tick (peek @(:frames b)))) 12))))
    ((:close! a)) ((:close! b))))

(deftest an-edit-stays-with-its-copy-and-model
  (let [text (str rules "\n(def simmis-interface {:inputs [{:id :i :type :integer :label \"Count\" :min 0 :max 9}]})")
        {:keys [frames act! close!]} (watch! "Ada" :source {:text text})]
    (try
      (let [id (within 5000 #(:modelId (peek @frames)))]
        (is (string? id))
        (act! :fork)
        (act! :input {:i 1} 1 [0 id])
        (act! :input {:i 2} 2 [1 "old"])
        (act! :input {:i 3} 3 [1 id])
        (is (within 5000 #(= [3] (inputs (peek @frames) "Ada")))))
      (finally (close!)))))

(deftest a-copy-starts-between-two-acts
  (let [a (watch! "Ada") b (watch! "Ben")]
    ;; The handshake can finish before tick 1. Keep that tick before both acts.
    (is (within 5000 #(pos? (or (:tick (peek @(:frames a))) 0))))
    ((:act! a) :input {:i 1} 1)
    ((:act! a) :fork)
    ((:act! a) :input {:i 2} 2)
    (is (within 5000 #(= [1 2] (inputs (peek @(:frames a)) "Ada"))))
    (is (= 1 (:branch (peek @(:frames a)))))
    (is (within 5000 #(= [1] (inputs (peek @(:frames b)) "Ada"))))
    (testing "looking back is private"
      ((:act! a) :look 1)
      (is (within 5000 #(= [1 false] ((juxt :tick :live) (peek @(:frames a))))))
      (is (= [] (inputs (peek @(:frames a)) "Ada")))
      (is (empty? (:seen (peek @(:frames a)))))
      ;; A scene can still send (e.g. held keys). Neither that nor a stale
      ;; Pause button may mutate the present behind the viewer's back.
      ((:act! a) :input {:i 3} 3)
      ((:act! a) :run false)
      (is (:live (peek @(:frames b)))))
    (testing "and one can copy from there"
      ((:act! a) :fork)
      (is (within 5000 #(= 2 (:branch (peek @(:frames a))))))
      (is (empty? (:seen (peek @(:frames a)))) "a copy of the past cannot confirm later inputs")
      (is (= {:branch 1 :tick 1} (:from (last (:branches (peek @(:frames a))))))))
    (testing "a copy that nobody looks at stands still"
      (let [ticks (fn [] (into {} (keep (fn [{:keys [id tick]}] (when tick [id tick]))) (:branches (peek @(:frames b)))))]
        (is (within 5000 #(= #{0 2} (set (keys (ticks))))))
        ((:act! a) :show 1)
        (is (within 5000 #(= [1 true [1 2]] ((juxt :branch :running (fn [f] (inputs f "Ada"))) (peek @(:frames a))))) "and is there again")
        (is (within 5000 #(= #{0 1} (set (keys (ticks))))))))
    (testing "their number is limited"
      (dotimes [_ 60] ((:act! a) :fork))
      (is (within 20000 #(:full (peek @(:frames b)))))
      (is (= 51 (count (:branches (peek @(:frames b)))))))
    ((:close! a)) ((:close! b))))

(deftest stopping-the-transport-releases-its-viewers
  (let [a (watch! "Ada") b (watch! "Ben")]
    (try
      ((:act! a) :fork)
      (is (within 5000 #(= 1 (:branch (peek @(:frames a))))))
      (is (within 5000 #(= 2 (count (:viewers (peek @(:frames b)))))))
      (live/close! *live*)
      (is (within 5000 #(empty? @(:topics *live*))))
      (is (within 5000 #(empty? @(:worlds *live*))) "the simulation saves and stops with no viewers")
      (is (nil? (live/ticket! *live* :town {:viewer "new" :actor "Ben" :source (constantly {:text rules})})))
      (finally ((:close! a)) ((:close! b))))))

(deftest a-simulation-goes-on-with-another-server
  (let [last-of #(within 5000 (fn [] (let [f (peek @(:frames %))] (when (:state f) f))))
        before (atom nil)]
    (let [a (watch! "Ada") {:keys [act! frames viewer]} a]
      (dotimes [i 20] (act! :input {:i i} (inc i)))
      (act! :fork)
      (act! :input {:i :copy} 21)
      (is (within 5000 #(= 21 (get-in (peek @frames) [:seen (keyword viewer)]))))
      (reset! before (peek @frames)))
    (live/close! *live*)
    (worlds/close! *live*)
    (with-live
      (fn []
        (let [{:keys [act! frames close!] :as a} (watch! "Ada") frame (last-of a)]
          (is (= (range 20) (inputs frame "Ada")))
          (is (= [["Original" nil] ["Copy 1" "Ada"]] (map (juxt :name :by) (:branches frame))))
          (is (< (:tick frame) 100) "nobody watched")
          (act! :show 1)
          (is (within 5000 #(= 1 (:branch (peek @frames)))))
          (is (within 5000 #(= (concat (range 20) ["copy"]) (inputs (peek @frames) "Ada"))))
          (is (<= (:tick @before) (:tick (peek @frames))))
          (close!))))))

(deftest rooms-and-rules-have-simulations-of-their-own
  (let [source (atom {:text rules})
        {:keys [act! frames close!]} (watch! "Ada" :source source)
        log #(inputs (peek @frames) "Ada")]
    (act! :input {:i 1} 1)
    (is (within 5000 #(= [1] (log))))
    (reset! source {:text (str rules "\n")})
    (is (within 5000 #(= [] (log))) "other rules begin another one")
    (reset! source {:text rules})
    (is (within 5000 #(= [1] (log))) "and the earlier ones find theirs again")
    (close!)))

(deftest a-paused-branch-never-blocks-its-viewer
  (let [{:keys [act! frames close! viewer]} (watch! "Ada")]
    (act! :run false)
    (is (within 5000 #(false? (:running (peek @frames)))))
    (dotimes [i 200] (act! :input {:i i} (inc i)))
    (is (within 5000 #(= 200 (get-in (peek @frames) [:ignored (keyword viewer)]))))
    (is (empty? (:seen (peek @frames))) "queued and ignored inputs are both unconfirmed")
    (act! :run true)
    (is (within 5000 #(= 64 (get-in (peek @frames) [:seen (keyword viewer)]))))
    (is (= (range 64) (inputs (peek @frames) "Ada")))
    (act! :input {:i 201} 201)
    (is (within 5000 #(= 201 (get-in (peek @frames) [:seen (keyword viewer)]))))
    (is (= 200 (get-in (peek @frames) [:ignored (keyword viewer)])))
    (close!)))

(deftest only-those-with-access-take-part
  (let [source (atom {:text rules})
        a (watch! "Ada" :source source) b (watch! "Ben")]
    (testing "the id of somebody else cannot be used"
      (is (within 5000 #(= 2 (count (:viewers (peek @(:frames b)))))))
      (is (nil? (live/ticket! *live* :town {:viewer (:viewer a) :actor "Ben" :source (constantly {:text rules :person "Ben"})})))
      (let [{:keys [ready]} (connect! (random-uuid))]
        (is (= :none (deref ready 500 :none)))))
    (testing "nor anything seen after access ends"
      (reset! source nil)
      (is (within 6000 #(:failure (peek @(:frames a)))))
      (is (within 5000 #(= ["Ben"] (map :name (:viewers (peek @(:frames b)))))))
      (let [n (count @(:frames a))] (Thread/sleep 1500) (is (= n (count @(:frames a))))))
    (testing "and a world without viewers stands still"
      ((:close! b))
      (is (within 5000 #(empty? @(:worlds *live*))))
      (is (within 5000 #(empty? @(:topics *live*)))))))

(deftest a-viewer-is-told-why-it-ends
  (let [source (atom {:text rules}) leave! worlds/leave!
        {:keys [frames close!]} (watch! "Ada" :source source)]
    (is (within 5000 #(peek @frames)))
    ;; The simulation goes on for a while after access has ended.
    (with-redefs [worlds/leave! (fn [& args] (Thread/sleep 600) (apply leave! args))]
      (reset! source nil)
      (is (within 6000 #(some :failure @frames)))
      (Thread/sleep 1000)
      (is (:failure (peek @frames)) "no frame comes after the reason"))
    (close!)))

(deftest rules-change-while-somebody-watches
  (let [source (atom {:text rules})
        {:keys [frames close! act!]} (watch! "Ada" :source source)]
    (is (within 5000 #(peek @frames)))
    (reset! source {:text "(defn init"})
    (is (within 5000 #(and (:failure (peek @frames)) (nil? (:tick (peek @frames))))))
    (reset! source {:text "(defn init [_] 1) (defn step [s _ _] (if (> s 3) (step s nil nil) (inc s))) (defn view [s] {:n s})"})
    (is (within 5000 #(= [4 false] ((juxt (comp :n :state) :running) (peek @frames)))) "endless recursion stops only the world")
    (is (= "The rules stopped: StackOverflowError" (:failure (peek @frames))))
    (reset! source {:text "(defn init [_] 1) (defn step [s _ _] (loop [] (recur))) (defn view [s] {:n s})"})
    (is (within 8000 #(and (= 1 (:n (:state (peek @frames)))) (false? (:running (peek @frames))))))
    (reset! source {:text rules})
    (is (within 6000 #(:log (:state (peek @frames)))))
    (act! :input {:i 1} 1)
    (is (within 5000 #(= [1] (inputs (peek @frames) "Ada"))))
    (testing "what went wrong is told again, but a pause stays"
      (act! :run false)
      (is (within 5000 #(false? (:running (peek @frames)))))
      (reset! source {:text "(defn init [_] 1) (defn step [s _ _] (if (> s 3) (step s nil nil) (inc s))) (defn view [s] {:n s})"})
      (is (within 6000 #(some-> (:failure (peek @frames)) (.startsWith "The rules stopped"))))
      (reset! source {:text rules})
      (is (within 6000 #(= [[1] false nil] ((juxt (fn [f] (inputs f "Ada")) :running :failure) (peek @frames))))))
    (close!)))

(deftest only-a-connected-viewer-advances-the-simulation
  (let [reads (atom 0)
        request {:viewer "screen-1" :actor "Ada"
                 :source #(do (swap! reads inc) {:person "Ada" :text rules})}
        {:keys [ticket]} (live/ticket! *live* :town request)]
    (is (not (within 500 #(pos? @reads))) "a ticket alone never opens a world")
    (is (empty? @(:worlds *live*)))
    (is (nil? (live/ticket! *live* :town (assoc request :actor "Ben"))))
    (let [{:keys [frames close!]} (connect! ticket)]
      (try (is (within 5000 #(:tick (peek @frames))))
           (finally (close!))))))

(deftest a-reconnect-retires-the-previous-connection
  (let [started (promise) release (promise)
        request {:viewer "screen-1" :actor "Ada"
                 :source #(do (deliver started true) (deref release 10000 nil)
                              {:person "Ada" :text (str rules "\n")})}
        first-screen (connect! (:ticket (live/ticket! *live* :town request)))]
    (try
      (is (deref started 5000 false))
      ((:act! first-screen) :input {:i 1} 1)
      (let [second-screen (connect! (:ticket (live/ticket! *live* :town
                                              (assoc request :source (constantly {:person "Ada" :text rules})))))
            log #(inputs (peek @(:frames second-screen)) "Ada")]
        (try
          ((:act! second-screen) :input {:i 2} 2)
          (is (within 5000 #(= [2] (log))))
          (deliver release true)
          (is (not (within 1500 #(not= [2] (log)))) "a late join cannot replace the rules or deliver old inputs")
          ((:act! second-screen) :input {:i 3} 3)
          (is (within 5000 #(= [2 3] (log))))
          (finally ((:close! second-screen)))))
      (finally (deliver release true) ((:close! first-screen))))))

(deftest a-failed-step-confirms-none-of-its-inputs
  (let [bad "(defn init [_] 0) (defn step [s inputs _] (if (seq inputs) (/ 1 0) s)) (defn view [s] {:n s})"
        {:keys [act! viewer frames close!]} (watch! "Ada" :source {:text bad})]
    (try
      (act! :input {:i 1} 1)
      (is (within 5000 #(:failure (peek @frames))))
      (is (= 1 (get-in (peek @frames) [:ignored (keyword viewer)])))
      (is (empty? (:seen (peek @frames))))
      (finally (close!)))))

(deftest an-unfinished-reconnect-cannot-keep-an-old-viewer-playing
  (let [{:keys [viewer frames close!]} (watch! "Ada")]
    (try
      (is (within 5000 #(:tick (peek @frames))))
      (let [request {:viewer viewer :actor "Ada" :source (constantly {:person "Ada" :text rules})}
            {:keys [ticket]} (live/ticket! *live* :town request)]
        (is (within 3000 #(empty? @(:worlds *live*))) "the previous connection retired")
        (let [next-screen (connect! ticket)]
          (try (is (within 5000 #(:tick (peek @(:frames next-screen)))))
               (finally ((:close! next-screen))))))
      (finally (close!)))))
