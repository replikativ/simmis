(ns is.simm.desktop.sync.channel-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.projection :as projection]
            [is.simm.desktop.sync.channel :as channel]
            [is.simm.desktop.sync.observation :as observation]))

(deftest updates-between-subscription-and-snapshot-are-visible
  (let [stream (channel/stream)
        read! #(let [cursor (channel/cursor! stream %1 0 (constantly true))] (assoc (%2) :cursor cursor))
        snapshot (read! nil (fn [] (channel/invalidate! stream) {:position 1}))
        caught-up (read! (:cursor snapshot) (constantly {:position 2}))]
    (is (= 1 (:position snapshot)))
    (is (= 2 (:position caught-up)))
    (is (not= (:cursor snapshot) (:cursor caught-up)))
    (is (:paused? (read! (:cursor caught-up) (constantly {:position 2 :paused? true}))))))

(deftest one-change-wakes-all-previous-observers
  (let [stream (channel/stream)
        cursor (:cursor @stream)
        observers (repeatedly 3 #(future (channel/cursor! stream cursor 1000 (constantly true))))]
    (doall observers)
    (channel/invalidate! stream)
    (is (= (repeat 3 (:cursor @stream)) (mapv #(deref % 2000 nil) observers)))))

(deftest subscription-pages
  (let [page (fn [rows] {:directory [{:id "r" :title "Room"}] :membership-revision 7
                         :loaded {"r" {:chat rows}} :browsers {}})
        prepare #(channel/compact "a" {} (page %))]
    (doseq [n [0 1 12 49 50]
            :let [rows (mapv #(hash-map :id % :text (str %)) (range n))
                  first (prepare rows)
                  basis (:view-heads first)
                  prior (observation/remember first)]
            current [rows (vec (take-last 50 (conj rows {:id n})))
                     (vec (rest rows)) (mapv #(assoc % :may #{:edit}) rows)]]
      (let [packet (channel/compact "a" basis (page current))]
        (is (= (page current) (dissoc (observation/restore prior packet) :view-heads)))
        (is (= :changed (:error (observation/restore nil packet))))
        (is (nil? (observation/receive 2 1 prior packet)))
        (when (= n (count current) 50)
          (cond
            (= rows current) (is (string? (get-in packet [:loaded "r" :chat :retain])))
            (= n (:id (peek current))) (is (true? (get-in packet [:loaded "r" :chat :shift])))
            :else (is (vector? (get-in packet [:loaded "r" :chat])))))))
    (let [first (prepare [{:id 1}])
          prior (observation/remember (assoc first :external {:remaining-ms 100} :room-mail {:remaining-ms 30}))
          basis (:view-heads first)
          same (channel/compact "a" basis (page [{:id 1}]))
          gone (channel/compact "a" basis (assoc (page []) :directory [] :loaded {}))]
      (is (= (page []) (channel/compact "a" nil (page []))))
      (is (vector? (:directory (channel/compact "b" basis (page [])))))
      (is (vector? (:directory (channel/compact "a" basis (assoc (page []) :membership-revision 8)))))
      (is (= :changed (:error (observation/restore (dissoc prior :chats) same))))
      (is (not-any? (observation/restore prior same) [:external :room-mail]))
      (is (= {} (:loaded (observation/restore prior gone))))
      (is (= :changed (:error (observation/restore prior
                                (assoc same :browsers {"p" {:request {} :data {:unchanged? true}}}))))))))

(deftest independent-projection-bases
  (let [slot (atom nil)
        old (Object.) current (Object.)
        entered (promise) finish (promise)
        slow (future
               (try
                 (projection/at slot old
                                (fn [_]
                                  (deliver entered true)
                                  (deref finish 10000 nil)
                                  (throw (ex-info "Old read failed" {}))))
                 (catch clojure.lang.ExceptionInfo _ :failed)))]
    (try
      (is (true? (deref entered 5000 nil)))
      ;; No shared monitor between immutable database values.
      (is (= :new (deref (future (projection/at slot current (constantly :new))) 5000 :blocked)))
      (finally (deliver finish true)))
    (is (= :failed (deref slow 5000 :blocked)))
    (let [writes (atom 0)]
      (add-watch slot :count (fn [& _] (swap! writes inc)))
      (is (= :new (projection/at slot current (constantly :wrong))))
      (is (zero? @writes)))))

(deftest a-reader-only-skips-a-proven-unrelated-append
  ;; Deliver after each stream read. Missing even one successor must
  ;; reconcile immediately, even if the latest wake looks unrelated.
  (doseq [coalesced? [true false]]
    (let [stream (channel/stream)
          cursor (:cursor @stream)
          seen (atom [])
          reads (atom 0)
          source (reify clojure.lang.IDeref
                   (deref [_]
                     (let [prior @stream]
                       (case (swap! reads inc)
                         1 (do (channel/invalidate! stream "other")
                               (when coalesced?
                                 (channel/invalidate! stream "mine")
                                 (channel/invalidate! stream "other")))
                         2 (when-not coalesced? (channel/invalidate! stream "mine"))
                         nil)
                       prior)))
          end (channel/cursor! source cursor 1000
                               (fn [room] (swap! seen conj room) (= room "mine")))]
      (is (= end (:cursor @stream)))
      (is (not= cursor end))
      (is (= (if coalesced? ["other"] ["other" "mine"]) @seen)))))
