(ns is.simm.desktop.conversation-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.speaker :as speaker]))

(defn- with-desk [path actor f]
  (ledger/with-studio path
    (fn [room]
      (ops/with-workspace room nil actor {actor "Example"} nil (constantly nil)
        (fn [host]
          (f room (fn [op args] (ops/invoke! host actor op args))))))))

(deftest public-window-and-addressed-replay
  (let [path (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-conversation-" (make-array java.nio.file.attribute.FileAttribute 0)))
        actor (str (random-uuid))
        sender (keyword actor)
        root (d/message sender :team "Project")
        thread (str (:id root))
        secret (d/reply :manager :_runs "private" root)
        request {:command (str (random-uuid)) :text "@guide intake name contact" :reply thread}
        expected (atom nil)]
    (try
      (with-desk path actor
        (fn [room invoke!]
          (d/post! room root)
          ;; All 51 replies and the hidden message tie in wall clock time.
          ;; Their append order is the durable writer's local order.
          (let [ts (:ts root)]
            (doseq [i (range 51)]
              (d/post! room (assoc (d/reply sender :team (str i) root) :ts ts))
              (when (>= i 48)
                (let [view (invoke! :workspace {:thread thread})]
                  (is (= (min 50 (inc i)) (count (:chat view))))
                  (is (= (= i 50) (some? (:older view)))))))
            (d/post! room (assoc secret :ts ts)))
          (is (= (mapv str (range 51))
                 (mapv :text (:chat (invoke! :workspace {:thread thread :limit 100})))))
          (is (= :invalid (:error (invoke! :workspace {:limit 201}))))
          (let [hidden (str (:id secret))]
            (is (= :invalid (:error (invoke! :workspace {:before hidden}))))
            (is (= :invalid (:error (invoke! :workspace {:anchor hidden}))))
            (is (= ["Project"] (mapv :text (:chat (invoke! :workspace {:anchor thread})))))
            (is (= :denied (:error (invoke! :post (assoc request :reply hidden))))))
          (let [latest (invoke! :workspace {})
                ;; A newer public append between pages must not shift the cut.
                _ (d/post! room (d/message sender :team "Another thread"))
                earlier (invoke! :workspace {:before (:older latest)})]
            (is (= (mapv str (range 1 51)) (mapv :text (:chat latest))))
            (is (= (-> latest :chat first :id) (:older latest)))
            (is (= ["Project" "0"] (mapv :text (:chat earlier))))
            (is (nil? (:older earlier)))
            ;; Return to the same next page even after another root arrived.
            (is (= (-> latest :chat last :id) (:newer earlier)))
            (is (= (:chat latest) (:chat (invoke! :workspace {:anchor (:newer earlier)}))))
            (let [first-page (invoke! :workspace {:anchor thread :limit 20})
                  advance #(invoke! :workspace {:anchor (:newer %) :limit 20})
                  pages (take 4 (iterate advance first-page))]
              (is (= (concat ["Project"] (map str (range 51)) ["Another thread"])
                     (distinct (mapcat #(map :text (:chat %)) pages))))
              (is (nil? (:newer (last pages)))))
            (is (= {:author "Example" :text "Project"} (-> latest :chat first :parent))))
          (let [ack (invoke! :post request)
                request-id (get-in ack [:receipt :message])]
            (is (string? request-id))
            (is (= ack (invoke! :post request)))
            (is (= :conflict (:error (invoke! :post (dissoc request :reply)))))
            (is (:recorded (invoke! :receipt {:command (:command request)})))
            (let [latest (invoke! :workspace {:thread thread})
                  earlier (invoke! :workspace {:thread thread :before (:older latest)})
                  all (into (:chat earlier) (:chat latest))
                  reply (last all)]
              (is (= {:author "Example" :id thread :text "Project"} (:root latest) (:root earlier)))
              (is (= :denied (:error (invoke! :workspace {:thread (str (:id secret))}))))
              (is (= 53 (count all)))
              (is (every? #(= thread (:thread %)) all))
              (is (= speaker/label (:author reply)))
              (is (integer? (:time reply)))
              (is (some? (parse-uuid (get-in reply [:guide-activity :source-id]))))
              (is (= {:current? true :model-calls 0 :tool-calls 0}
                     (dissoc (:guide-activity reply) :source-id)))
              (is (not-any? :guide-activity (butlast all)))
              (is (= request-id (:reply reply)))
              (is (re-find #"confirm summary" (:text reply)))
              (reset! expected all)))))
      (with-desk path actor
        (fn [_ invoke!]
          (is (:receipt (invoke! :post request)))
          (let [latest (invoke! :workspace {:thread thread})
                earlier (invoke! :workspace {:thread thread :before (:older latest)})]
            (is (= @expected (into (:chat earlier) (:chat latest)))))))
      (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))

(deftest guide-admission-survives-reopen
  (let [path (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-guide-admission-" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (str (random-uuid))
        peer (str (random-uuid))
        open (fn [f]
               (ledger/with-profile path
                 (fn [room run]
                   (ops/with-workspace room run owner {owner "Owner" peer "Colleague"} nil (constantly nil)
                     (fn [host]
                       (f (partial ops/invoke! host owner) (partial ops/invoke! host peer)))))))
        command #(assoc % :command (str (random-uuid)))
        completed (command {:text "@guide intake contact"})
        interrupted (command {:text "@guide research callbacks"})
        pinned (command {:text "@guide check contact"})
        fresh (command {:text "@guide help"})
        pause (command {:enabled false :basis 0})
        original (atom nil)
        paused (atom nil)]
    (try
      (open
       (fn [admin colleague]
         (is (= {:guide-enabled true :guide-version 0 :name speaker/label
                 :source speaker/source :operations []}
                (admin :program {})))
         (is (= :denied (:error (colleague :program {}))))
         (is (= :denied (:error (colleague :set-guide pause))))
         (reset! original (colleague :post completed))
         (is (:receipt @original))
         ;; Commit the request but interrupt the worker before its reply.
         (with-redefs [speaker/respond! (fn [& _] (throw (ex-info "interrupted" {})))]
           (is (= :unavailable (:error (colleague :post interrupted)))))
         (reset! paused (admin :set-guide pause))
         (is (:receipt @paused))
         (is (= @paused (admin :set-guide pause)))
         (is (= :conflict (:error (admin :set-guide (assoc pause :enabled true)))))
         (is (= :stale (:error (admin :set-guide (command {:enabled true :basis 0})))))
         (let [view (colleague :workspace {})]
           (is (false? (:guide-enabled view)))
           (is (= (get-in @paused [:receipt :position]) (:guide-version view)))
           (is (= ["Colleague" speaker/label "Colleague"] (mapv :author (:chat view))))
           (is (= @original (colleague :post completed)))
           (is (= :conflict (:error (colleague :post (assoc completed :text "@guide help")))))
           (is (= :paused (:error (colleague :post interrupted))))
           (is (= :paused (:error (colleague :post fresh))))
           (is (= {:recorded false} (colleague :receipt (select-keys fresh [:command]))))
           (is (= (:chat view) (:chat (colleague :workspace {}))))
           (is (:receipt (colleague :post (command {:text "Discussion continues"})))))))
      (open
       (fn [admin colleague]
         (let [program (admin :program {})
               resume (command {:enabled true :basis (:guide-version program)})]
           (is (false? (:guide-enabled program)))
           (is (= @paused (admin :set-guide pause)))
           (is (= @original (colleague :post completed)))
           (is (= :paused (:error (colleague :post fresh))))
           (is (= :denied (:error (colleague :set-guide resume))))
           (is (:receipt (admin :set-guide resume)))
           (is (true? (:guide-enabled (colleague :workspace {}))))
           ;; Replaying an old pause receipt must not apply it a second time.
           (is (= @paused (admin :set-guide pause)))
           (is (true? (:guide-enabled (admin :program {}))))
           (is (:receipt (colleague :post interrupted)))
           (is (:receipt (colleague :post fresh)))
           (is (= ["Colleague" speaker/label "Colleague" "Colleague"
                   speaker/label "Colleague" speaker/label]
                  (mapv :author (:chat (colleague :workspace {}))))))))
      (open
       (fn [admin colleague]
         (is (true? (:guide-enabled (admin :program {}))))
         (is (= @original (colleague :post completed)))
         (is (= 7 (count (:chat (colleague :workspace {})))))
         (let [install #(command {:basis (:guide-version (admin :program {})) :text %})
               first-cmd (install "contact summary")]
           (is (= :denied (:error (colleague :install-checklist first-cmd))))
           (is (= :invalid (:error (admin :install-checklist (install "a a")))))
           (is (:receipt (admin :install-checklist first-cmd)))
           (is (= :stale (:error (admin :install-checklist (command first-cmd)))))
           (with-redefs [speaker/respond! (fn [& _] (throw (ex-info "interrupted" {})))]
             (is (= :unavailable (:error (colleague :post pinned)))))
           (is (:receipt (admin :install-checklist (install "name"))))
           (is (:receipt (admin :install-checklist first-cmd))))))
      (open
       (fn [admin colleague]
         (is (= ["name"] (get-in (admin :program {}) [:checklist :fields])))
         (is (:receipt (colleague :post pinned)))
         (is (= ["contact" "summary"]
                (-> (colleague :workspace {}) :chat last :guide-activity :checklist :fields)))
         (is (= "Checklist — confirm summary." (:text (last (:chat (colleague :workspace {}))))))))
      (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))


(deftest public-replies-do-not-expose-private-ancestors
  (let [path (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-visibility-" (make-array java.nio.file.attribute.FileAttribute 0)))
        actor (str (random-uuid))
        hidden (d/message :manager :_runs "private prompt")
        response (d/reply (keyword actor) :team "public outcome" hidden)]
    (try
      (with-desk path actor
        (fn [room invoke!]
          (d/post! room hidden)
          (d/post! room response)
          (d/post! room (d/message :agent :team "Finished" nil
                                   {:role :assistant
                                    :activities [{:activity/id (random-uuid)
                                                  :activity/kind :tool :activity/verb :invoke
                                                  :activity/status :failed :activity/tool-name "lookup"
                                                  :activity/outcome "private detail"}]}))
          (let [view (invoke! :workspace {})
                row (first (:chat view))]
            (is (= {:kind :tool :verb :invoke :tool "lookup" :status :failed}
                   (dissoc (get-in view [:chat 1 :work 0]) :id)))
            (is (not (.contains (pr-str view) "private detail")))
            (is (= "public outcome" (:text row)))
            (is (nil? (:parent row)))
            (is (nil? (:reply row)))
            (is (nil? (:thread row)))
            (is (not (.contains (pr-str view) (str (:id hidden)))))
            (is (not (.contains (pr-str view) "private prompt"))))))
      (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))
