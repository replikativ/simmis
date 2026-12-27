(ns is.simm.desktop.live-test
  "Viewers of a shared world over real connections."
  (:require [clojure.core.async :as async]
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
(use-fixtures :each
  (fn [f]
    (let [port (with-open [socket (java.net.ServerSocket. 0)] (.getLocalPort socket))
          live (live/open! port nil)]
      (try (binding [*live* live] (f)) (finally (live/close! live))))))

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
     :act! (fn [op & [value n]]
             (<?? S (pubsub/publish! client ticket (json/write-value-as-string {:op op :value value :n n}))))}))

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

(deftest a-branch-starts-between-two-acts
  (let [a (watch! "Ada") b (watch! "Ben")]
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
      (is (:live (peek @(:frames b)))))
    (testing "and one can branch from there"
      ((:act! a) :fork)
      (is (within 5000 #(= 2 (:branch (peek @(:frames a))))))
      (is (= {:branch 1 :tick 1} (:from (last (:branches (peek @(:frames a))))))))
    (testing "branches are limited"
      (dotimes [_ 20] ((:act! a) :fork))
      (is (within 5000 #(:full (peek @(:frames b)))))
      (is (= 8 (count (:branches (peek @(:frames b)))))))
    ((:close! a)) ((:close! b))))

(deftest a-paused-branch-never-blocks-its-viewer
  (let [{:keys [act! frames close! viewer]} (watch! "Ada")]
    (act! :run false)
    (is (within 5000 #(false? (:running (peek @frames)))))
    (dotimes [i 200] (act! :input {:i i} (inc i)))
    (act! :run true)
    (is (within 5000 #(and (:running (peek @frames)) (= 200 (get-in (peek @frames) [:seen (keyword viewer)])))))
    (is (= (range 64) (inputs (peek @frames) "Ada")))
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
      (is (within 5000 #(empty? (get-in @(:worlds *live*) [:town :viewers]))))
      (Thread/sleep 300)
      (let [tick #(get-in @(:worlds *live*) [:town :branches 0 :state :tick]) t (tick)]
        (Thread/sleep 500)
        (is (= t (tick)))
        (is (empty? @(:topics *live*)))))))

(deftest rules-change-while-somebody-watches
  (let [source (atom {:text rules})
        {:keys [frames close! act!]} (watch! "Ada" :source source)]
    (is (within 5000 #(peek @frames)))
    (reset! source {:text "(defn init"})
    (is (within 5000 #(and (:failure (peek @frames)) (nil? (:tick (peek @frames))))))
    (reset! source {:text "(defn init [_] 1) (defn step [s _ _] (if (> s 3) (step s nil nil) (inc s))) (defn view [s] {:n s})"})
    (is (within 5000 #(= [4 false] ((juxt (comp :n :state) :running) (peek @frames)))) "endless recursion stops only the world")
    (reset! source {:text "(defn init [_] 1) (defn step [s _ _] (loop [] (recur))) (defn view [s] {:n s})"})
    (is (within 8000 #(and (= 1 (:n (:state (peek @frames)))) (false? (:running (peek @frames))))))
    (reset! source {:text rules})
    (is (within 6000 #(:log (:state (peek @frames)))))
    (act! :input {:i 1} 1)
    (is (within 5000 #(= [1] (inputs (peek @frames) "Ada"))))
    (close!)))
