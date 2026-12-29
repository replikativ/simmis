;; The owner of a file asks, and an admin decides.
(ns is.simm.desktop.erasure-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization])
  (:import [java.io ByteArrayInputStream]))

(deftest a-large-file-is-erased-for-good
  (with-redefs [ops/in-background! #(%)]
   (c/with-company {:prepare c/team}
    (fn [{:keys [admin sam kim room open]}]
      (open
       (fn [host]
         (let [{:keys [id generation]} (first (:memories (some #(when (= room (:id %)) %) (c/directory host sam))))
               conn ((:file-conn host) id)
               scope {:room room :memory id :generation generation}
               raw (.getBytes "a call that somebody wants gone")
               upload! (fn [path & [other]] (let [raw (or other raw)] (ops/upload! host sam (merge scope {:command (c/id) :basis (files/head conn) :path path :create-only true})
                                               (ByteArrayInputStream. raw) (alength raw) (constantly true))))
               _ (is (:receipt (upload! "Calls/Private.webm")))
               _ (is (:receipt (upload! "Copy.webm")))
               before (files/head conn)
               ask (assoc scope :path "Calls/Private.webm" :revision before)
               look #(:large (:document (ops/invoke! host % :files ask)))
               mine #(get-in (ops/invoke! host % :rooms {}) [:settings :personal :erasures])
               decide #(refused host %1 :decide-erasure {:erasure %2 :decision %3})]
           (testing "only its owner asks, for a large file"
             (is (= :denied (refused host kim :ask-erasure ask)))
             (is (some? (refused host admin :ask-erasure ask)) "an admin is not in the room")
             (is (= :missing (refused host sam :ask-erasure (assoc ask :path "No.webm")))))
           (let [request (fn [] (get-in (do! host sam :ask-erasure ask) [:receipt :id])) first-one (request)]
             (is (= :unchanged (refused host sam :ask-erasure ask)))
             (testing "who sees it"
               (is (= [["Calls/Private.webm" (alength raw) "Sam" "Launch" :asked]] (map (juxt :path :size :by :title :status) (mine admin))))
               (is (= [first-one] (map :id (mine sam))))
               (is (= [2 0] (map #(count (select-keys (first (mine %)) [:memory :oid])) [sam admin])) "an admin cannot tell which")
               (is (empty? (mine kim))))
             (testing "who decides"
               (is (= :denied (decide sam first-one "approved")))
               (is (= :denied (decide kim first-one "withdrawn")))
               (is (not-any? #(= "simmis_decide-erasure" (:name %)) @(:tool-defs (mcp/session host admin))) "nor a program of the admin")
               (is (not (contains? @(:tool-handlers (mcp/session host admin)) "simmis_decide-erasure")))
               (is (nil? (:state (look sam)))))
             (testing "kept, asked again, withdrawn"
               (do! host admin :decide-erasure {:erasure first-one :decision "refused"})
               (is (= [:refused] (map :status (mine sam))))
               (is (= :decided (decide admin first-one "approved")))
               (let [again (request)]
                 (do! host sam :decide-erasure {:erasure again :decision "withdrawn"})
                 (is (empty? (mine admin)))
                 (is (= :missing (decide admin again "approved")))))
             (testing "a failure after the approval loses nothing and holds up no other"
               (upload! "Other.webm" (.getBytes "another call"))
               (let [state (files/state conn)
                     other (get-in (do! host sam :ask-erasure (assoc ask :path "Other.webm" :revision (files/head conn))) [:receipt :id])
                     last-one (request) erase! large/erase!
                     oid (fn [id] (some #(when (= id (:id %)) (:oid %)) (mine sam)))
                     left #(set (map (juxt :id :status) (mine admin)))]
                 (with-redefs [large/store (constantly nil)]
                   (doseq [id [other last-one]] (do! host admin :decide-erasure {:erasure id :decision "approved"})))
                 (is (= #{[other :approved] [last-one :approved]} (left)) "decided, though the store is not there")
                 (is (= :decided (decide sam last-one "withdrawn")))
                 (with-redefs [large/erase! (let [failing (oid other)] (fn [conn oid by] (if (= oid failing) (throw (ex-info "Stopped" {})) (erase! conn oid by))))]
                   (ops/finish-erasures! host))
                 (is (= #{[other :approved]} (left)) "as at the next start")
                 (do! host admin :decide-erasure {:erasure other :decision "approved"})
                 (is (not= state (files/state conn)) "open pages look again")))
             (testing "gone in every version and under every name, and said so"
               (is (empty? (mine admin)))
               (is (= :erased (:state (look sam)) (:state (look kim))))
               (is (nil? (ops/fetch host sam ask)))
               (is (= :erased (get-in (files/document conn {:path "Copy.webm"}) [:large :state])))
               (let [head (files/head conn)]
                 (is (= :erased (:error (upload! "Again.webm"))))
                 (is (= head (files/head conn))))
               (is (= :erased (refused host sam :ask-erasure ask)))
               (is (= before (:revision (files/document conn {:path "Copy.webm" :revision before}))) "the history is as it was"))
             (testing "the log of the organization has no name of the file"
               (is (not (str/includes? (pr-str (datahike.api/q '[:find [?r ...] :where [_ :simmis.audit/request ?r]] @(:organization host))) "Private.webm"))))))))))))
