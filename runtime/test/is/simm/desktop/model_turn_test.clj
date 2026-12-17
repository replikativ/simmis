(ns is.simm.desktop.model-turn-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.resource.dispatch :as dispatch]
            [dvergr.room.store :as store]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.rooms.journal :as journal]))

(defn- uuid [] (str (random-uuid)))

(defn- fixture [exercise]
  (let [path (.toFile (java.nio.file.Files/createTempDirectory "simmis-run-" (make-array java.nio.file.attribute.FileAttribute 0)))
        actor (uuid) agent (uuid)
        open (fn [f]
               (ledger/with-studio path
                 (fn [room]
                   (ops/with-workspace room nil actor {actor "Owner"} nil (constantly nil)
                     (fn [host]
                       (let [call (partial ops/invoke! host actor)]
                         (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                         :persona "reviewer" :policy "manual"})))
                         (f host call)))))))]
    (try (exercise open {:command (uuid) :agent agent :route "rehearsal" :text "Check draft"})
         (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))

(defn- join! [host]
  (when-let [worker (:worker @(:active (:models host)))]
    (is (not= :timeout (deref worker 15000 :timeout)))))

(defn- native [host id]
  (let [control (:control host)]
    (store/-load-run (:store control) (:id control) (parse-uuid id))))

(deftest governed-replay
  (fixture
   (fn [open request]
     (let [ack (atom nil)]
       (open
        (fn [host call]
          (is (= :denied (:error (call :ask-model (assoc request :route "luna")))))
          (is (= :denied (:error (call :ask-model (assoc request :agent (uuid))))))
          (is (= 10 (:remaining (turn/view host))))
          (reset! ack (call :ask-model request))
          (is (:receipt @ack))
          (is (= @ack (call :ask-model request)))
          (is (= :conflict (:error (call :ask-model (assoc request :text "Changed")))))
          (join! host)
          (let [id (get-in @ack [:receipt :run])
                result (:run (call :model-run {:run id}))]
            (is (= [:completed true 1 true] ((juxt :status :settled? :dispatches :published?) result)))
            (is (= :completed (:run/status (native host id))))
            (is (= [id id] (mapv #(get-in % [:model-run :run]) (:chat (call :workspace {})))))
            (is (= ["Owner" "Ada"] (mapv :author (:chat (call :workspace {})))))
            (is (= (:trigger result) (:reply (last (:chat (call :workspace {})))))))))
       (open
        (fn [host call]
          (is (= 9 (:remaining (turn/view host))))
          (is (= @ack (call :ask-model request)))
          (is (= 2 (count (:chat (call :workspace {})))))
          (is (= 9 (:remaining (turn/view host))))))))))

(deftest stop-before-physical-join
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [entered (promise) leave (java.util.concurrent.CompletableFuture.)]
          (with-redefs [turn/exchange! (fn [_ _ emit!]
                                        (dispatch/admit-model-dispatch!)
                                        (emit! "preview")
                                        (deliver entered true)
                                        (.join leave)
                                        {:content "late answer"})]
            (let [id (get-in (call :ask-model request) [:receipt :run])
                  stop {:command (uuid) :run id}]
              (try
                (is (= true (deref entered 5000 nil)))
                (is (= "preview" (get-in (call :workspace {}) [:models :runs 0 :preview])))
                (is (= :busy (:error (call :ask-model (assoc request :command (uuid))))))
                (is (= :busy (:error (call :set-agent {:agent (:agent request) :basis 1 :command (uuid) :policy "pause"}))))
                (is (:receipt (call :stop-model stop)))
                (is (:receipt (call :stop-model stop)))
                (is (= :stopping (:status (turn/receipt host id))))
                (is (not (:settled? (turn/receipt host id))))
                (finally (.complete leave true) (join! host)))
              (is (= [:cancelled true 1] ((juxt :status :settled? :dispatches) (turn/receipt host id))))
              (is (= :cancelled (:run/status (native host id))))
              (is (= 1 (count (:chat (call :workspace {})))))
              (is (= 9 (:remaining (turn/view host))))))))))))

(deftest crash-cuts
  (fixture
   (fn [open request]
     (let [lost (uuid) post! d/post!]
       (open
        (fn [host call]
          (with-redefs [d/post! (fn [room m]
                                  (if (= :team (:to m)) (throw (ex-info "before reply" {})) (post! room m)))]
            (is (:receipt (call :ask-model request)))
            (when-let [worker (:worker @(:active (:models host)))]
              (try @worker (catch Exception _ nil))))
          (is (= 1 (count (:chat (call :workspace {})))))
          (journal/record! host turn/fold {:op :ask-model :run lost :command (uuid) :route "rehearsal"})))
       (open
        (fn [host call]
          (is (= :interrupted (:status (turn/receipt host lost))))
          (is (= 2 (count (:chat (call :workspace {})))))
          (is (= 9 (:remaining (turn/view host))))
          (is (:receipt (call :ask-model request)))
          (is (= 2 (count (:chat (call :workspace {})))))))))))

(deftest provider-completion-is-explicit
  (let [probe #(#'turn/answer {:route "luna" :model "codex-subscription-luna-6"} %)
        response {:id "complete" :content "answer" :stop-reason :end-turn}]
    (is (= :completed (:status (probe response))))
    (is (:usage-incomplete? (probe response)))
    (doseq [partial [(dissoc response :id) (assoc response :stop-reason :max-tokens)
                     (assoc response :tool-calls [{:name "external"}]) (assoc response :content "")]]
      (is (thrown? Exception (probe partial))))))

(deftest one-dispatch-even-on-failure
  (fixture
   (fn [open request]
     (open
      (fn [host call]
        (let [calls (atom 0)]
          (with-redefs [turn/exchange! (fn [_ _ _]
                                        (dotimes [_ 2]
                                          (dispatch/admit-model-dispatch!)
                                          (swap! calls inc))
                                        {:content "must not publish"})]
            (let [ack (call :ask-model request)
                  id (get-in ack [:receipt :run])]
              (join! host)
              (is (= 1 @calls))
              (is (= [:failed true 1] ((juxt :status :settled? :dispatches) (turn/receipt host id))))
              (is (= 9 (:remaining (turn/view host))))
              (is (= ack (call :ask-model request)))
              (is (= 1 (count (:chat (call :workspace {})))))
              (is (= 1 @calls))))))))))
