(ns is.simm.simulation.network-test
  (:require [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.chat.schema :as chat]
            [dvergr.discourse :as d]
            [dvergr.room.store.datahike :as ds]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.simulation.dynamics-test :as basin]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.network :as net]
            [is.simm.simulation.room :as room]))

(def council
  {:version 1
   :components
   [{:kind :network :id :council
     :dynamics {:initial {:present 1} :inputs [:arrivals]
                :derived [{:id :quorum :rule :quorum/v1 :reads [:present]}]
                :schedules [{:every 1 :write :present :rule :count/v1 :reads [:present :arrivals]}]}
     :speakers [{:address :chair :subscriptions [] :rule :status/v1 :reads [:quorum]}
                {:address :clerk :subscriptions [] :rule :status/v1 :reads [:quorum]}
                {:address :auditor :subscriptions [:agent/reply] :rule :status/v1 :reads [:quorum]}]}]})

(def rules {:quorum/v1 #(>= % 3) :count/v1 + :status/v1 #(if % :quorate :waiting)})
(defn- wait-for [p]
  (loop [left 200]
    (cond (p) true (zero? left) false :else (do (Thread/sleep 10) (recur (dec left))))))

(defn- with-team [conn allowed f]
  (let [r (d/make-room {:id :council :ctx (ctx/world) :store (ds/make conn)})]
    (try (f (room/bind! r council {:rules rules :permit? (fn [_ _] @allowed)}))
         (finally (d/close-room! r)))))

(defn- checkpoint! [conn]
  (with-team conn (atom true)
    (fn [{:keys [room network] :as team}]
      (room/start! team)
      (let [id (net/ask! network :chair :clerk "Is there a quorum?" 1)]
        (is (wait-for #(= id (:clerk @(:heard network)))))
        (is (= #{id} (net/resume! network)))
        (is (false? (:quorum @(:view network))))
        (history/capture! conn room {} (room/export team))))))

(defn- answer! [conn]
  (let [allowed (atom false)]
    (with-team conn allowed
      (fn [{:keys [room network] :as team}]
        (let [body (history/read-cut conn (:id (first (:nodes (history/graph conn)))))
              id (first (keys (get-in body [:council :pending])))
              rid (net/reply-id :council id)]
          (room/recover! team body)
          (net/tick! network {:arrivals 2})
          (is (true? (:quorum @(:view network))))
          (is (= #{id} (net/resume! network)))
          (is (= 1 (count (d/messages room))))
          (reset! allowed true)
          (is (every? empty? (mapv deref (vec (repeatedly 2 #(future (net/resume! network)))))))
          (is (wait-for #(= rid (:auditor @(:heard network)))))
          (is (= [rid] (mapv :id (filter #(= id (:in-reply-to %)) (d/messages room)))))
          (is (= ":quorate" (:content (some #(when (= rid (:id %)) %) (d/messages room))))))))))

(defn- replay! [conn]
  ;; Deliberately reopen the older cut, before acknowledgement of the post.
  (with-team conn (atom true)
    (fn [{:keys [room network] :as team}]
      (let [body (history/read-cut conn (:id (first (:nodes (history/graph conn)))))]
        (room/recover! team body)
        (net/tick! network {:arrivals 0})
        (is (= #{} (net/resume! network)))
        (is (= 2 (count (d/messages room))))
        (is (= [":quorate"] (mapv :content (filter :in-reply-to (d/messages room)))))
        (let [q (net/ask! network :chair :clerk "Now?" 0)]
          (is (wait-for #(= (net/reply-id :council q) (:auditor @(:heard network)))))
          (is (= [":waiting"] (mapv :content (filter #(= q (:in-reply-to %)) (d/messages room))))))))))

(defn- setup! [conn] (chat/ensure-full-schema! conn) (history/install! conn))

(deftest interrupted-council
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (dh/create-database cfg)
    (let [conn (dh/connect cfg)]
      (try (setup! conn) (checkpoint! conn) (answer! conn) (replay! conn)
           (finally (dh/release conn))))))

(deftest natural-system-without-speakers
  (let [r (d/room :basin (ctx/world))
        spec {:version 1 :components [{:id :river :kind :network :dynamics basin/basin :speakers []}]}]
    (try
      (let [parent (room/bind! r spec {:rules basin/rules})]
        (room/start! parent)
        (net/tick! (:network parent) {:rain 2})
        (let [child (room/fork! parent)]
          (try
            (net/tick! (:network child) {:rain 0})
            (is (= 3.0 (:level @(:view (:network parent)))))
            (is (= 2.0 (:level @(:view (:network child)))))
            (is (= 3.0 (:gauge @(:view (:network child)))))
            (finally (d/discard (:room child))))))
      (finally (d/close-room! r)))))

(defn -main [phase path]
  (let [step (case phase "checkpoint" checkpoint! "answer" answer! "replay" replay!)
        cfg {:store {:backend :file :path path
                     :id (java.util.UUID/nameUUIDFromBytes (.getBytes ^String path "UTF-8"))}
             :schema-flexibility :write :keep-history? false}]
    (when (= phase "checkpoint") (dh/create-database cfg))
    (let [conn (dh/connect cfg)]
      (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
        (try (setup! conn) (step conn) (finally (dh/release conn)))
        (println phase @clojure.test/*report-counters*)
        (System/exit (if (clojure.test/successful? @clojure.test/*report-counters*) 0 1))))))
