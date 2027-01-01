(ns is.simm.desktop.requests-test
  "What an agent asks for happens when a person says so."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [geschichte.repo :as repo]
            [is.simm.desktop.actions-test :as shed]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.scripted :as scripted]
            [is.simm.desktop.operations :as ops])
  (:import [java.time LocalDate ZoneOffset]))

(def ^:private lend "Actions/lend.action.clj")
(def ^:private take-back "Actions/return.action.clj")
(def ^:private until (str (.plusDays (LocalDate/now ZoneOffset/UTC) 9)))

(defn- team-with-shed
  "The team, with a shed in the Memory of its room. Everybody may ask Mira."
  [host admin]
  (let [{:keys [sam room agent] :as team} (c/team host admin) {:keys [memory]} (c/native host sam room)]
    (do! host sam :set-agent {:room room :agent agent :policy "contextual" :ask "room"
                              :basis (:agent-version (ops/invoke! host sam :workspace {:room room}))})
    (merge team {:memory memory} (select-keys (shed/shed! ((:file-conn host) memory) memory) [:drill :ladder :ana]))))

(defn- with-team
  "Mira makes the tool calls of `script` and then answers."
  [f]
  (c/with-company {:prepare team-with-shed}
    (fn [{:keys [sam room agent open] :as team}]
      (let [script (atom []) results (atom [])
            respond (fn [{found :results :keys [step]}]
                      (reset! results found)
                      (if-let [input (get @script step)]
                        (scripted/tool-call "simmis_action" input 0)
                        {:content "Please look." :usage {:input-tokens 0 :output-tokens 0}}))]
        (f (fn [g]
             (open
              (fn [host]
                (scripted/with-model* respond
                 (fn []
                   (g (assoc team :host host :results results
                             :view (fn [actor] (ops/invoke! host actor :workspace {:room room}))
                             :ask! (fn [actor & calls]
                                     (reset! script (vec calls)) (reset! results [])
                                     (do! host actor :ask-model {:room room :agent agent :text "Lend it"})
                                     (scripted/join! ((:lookup host) room))
                                     (vec (:requests (last (:chat (ops/invoke! host sam :workspace {:room room}))))))))))))))))))

(defn- loans [host memory]
  (count (filter #(re-find #"^Entities/" (:path %)) (:files (files/tree ((:file-conn host) memory))))))
(defn- head-commit [host memory]
  (let [conn ((:file-conn host) memory)] (repo/commit-by-id conn (parse-uuid (files/head conn)))))

(deftest an-agent-asks-and-a-person-decides
  (with-team
    (fn [serve]
      (let [open-request (atom nil)]
        (serve
         (fn [{:keys [host sam kim room memory drill ladder ana ask! view results]}]
           (let [lend-it {:memory memory :action lend :inputs {:tool drill :to ana :until until}}
                 answer (fn [actor id answer] (ops/invoke! host actor :answer-request {:room room :command (c/id) :request id :answer answer}))
                 state (fn [] (mapv :status (:requests (last (:chat (view kim))))))]
             (testing "the agent finds the actions and the pages they take"
               (is (= [] (ask! sam {:memory memory} {:memory memory :action lend} {:memory (c/id)})))
               (let [[all one denied] @results]
                 (is (= [lend take-back] (mapv :action (:actions (edn/read-string all)))))
                 (is (= [{:path "People/Ana.md" :title "Ana"}] (:pages (second (:inputs (first (:actions (edn/read-string one))))))))
                 (is (re-find #"refused" denied))))
             (testing "what the rules refuse, it reads at once"
               (is (= [] (ask! sam {:memory memory :action take-back :inputs {:tool drill}})))
               (is (re-find #"It is not on loan" (first @results)))
               (ask! sam (assoc-in lend-it [:inputs :to] "Tools/Drill.md") (assoc-in lend-it [:inputs :to] "Somebody"))
               (is (every? #(re-find #"To is not a page of the type member" %) @results)))
             (testing "asking changes nothing, and asking twice is one request"
               (let [head (files/head ((:file-conn host) memory))
                     ;; Pages by path, by title and by ID are the same request.
                     [{:keys [id says button status] :as request} & more]
                     (ask! kim (update lend-it :inputs merge {:tool "Tools/Drill.md" :to "Ana"}) lend-it)]
                 (is (nil? more))
                 (is (= [true "Lend" :open] [(str/starts-with? says "Lend Drill to Ana until ") button status]))
                 (is (every? #(re-find #"has not happened" %) @results))
                 (is (= [false true] (mapv #(str/includes? % "asked for this before") @results)))
                 (is (not-any? request [:text :digest :rules]))
                 (is (= head (files/head ((:file-conn host) memory))))
                 (testing "only somebody who may edit the Memory decides"
                   (is (= :denied (:error (answer kim id "do"))))
                   (is (= :denied (:error (answer kim id "always"))))
                   (is (= :decided (:error (answer sam id "undo"))))
                   (is (= :missing (:error (answer sam (c/id) "do")))))
                 (testing "then it is done once, by the person who pressed the button"
                   (let [cmd {:room room :command (c/id) :request id :answer "do"} done (ops/invoke! host sam :answer-request cmd)]
                     (is (:receipt done))
                     (is (= done (ops/invoke! host sam :answer-request cmd)))
                     (is (= :conflict (:error (ops/invoke! host sam :answer-request (assoc cmd :answer "no"))))))
                   (is (= :decided (:error (answer sam id "do"))))
                   (is (= 1 (loans host memory)))
                   (is (= [{:status :done :by "Sam"}] (mapv #(select-keys % [:status :by :allowed?]) (:requests (last (:chat (view kim)))))))
                   (let [{:geschichte.commit/keys [message author]} (head-commit host memory)]
                     (is (str/starts-with? message "Lent Drill to Ana until "))
                     (is (re-find #"Asked by: @mira" message))
                     (is (re-find #"^Sam <" author))))
                 (testing "and can be taken back"
                   (is (:receipt (answer sam id "undo")))
                   (is (= [:undone] (state)))
                   (is (= 0 (loans host memory))))))
             (testing "declining"
               (let [[{:keys [id]}] (ask! sam lend-it)]
                 (is (:receipt (answer sam id "no")))
                 (is (= [[:declined] 0] [(state) (loans host memory)]))))
             (testing "what is different by then is shown again first"
               (let [[{:keys [id]}] (ask! sam (assoc-in lend-it [:inputs :tool] ladder))
                     conn ((:file-conn host) memory)
                     source (:text (files/document conn {:path lend}))]
                 (files/save! conn sam {:command (c/id) :memory memory :generation 1 :basis (files/head conn) :path lend
                                        :text (str/replace source "Lend {tool}" "Hand {tool}")})
                 (is (re-find #"different now" (:problem (answer sam id "do"))))
                 (is (= [[:open] 0] [(state) (loans host memory)]))
                 (is (str/starts-with? (:says (first (:requests (last (:chat (view sam)))))) "Hand Ladder to Ana"))
                 (reset! open-request id))))))
        (testing "a question outlives a restart"
          (serve
           (fn [{:keys [host sam room memory view]}]
             (is (= [:open] (mapv :status (:requests (last (:chat (view sam)))))))
             (do! host sam :answer-request {:room room :request @open-request :answer "do"})
             (is (= 1 (loans host memory))))))))))

(deftest automatic-action-rechecks-its-authority
  (doseq [change [:withdraw :transfer-back]]
    (with-team
      (fn [serve]
        (serve
         (fn [{:keys [host sam kim room memory drill ladder ana ask! view]}]
           (let [lend-it #(hash-map :memory memory :action lend :inputs {:tool % :to ana :until until})
                 [{:keys [id]}] (ask! sam (lend-it drill))
                 invoke! ops/invoke! attempts (atom 0)]
             (do! host sam :answer-request {:room room :request id :answer "always"})
             ;; Intervene between choosing an automatic action and admitting it.
             (with-redefs [ops/invoke!
                           (fn [instance actor op args]
                             (when (and (= :answer-request op) (::ops/allowed instance))
                               (swap! attempts inc)
                               (case change
                                 :withdraw (do! host sam :withdraw-permission {:room room :memory memory :action lend})
                                 :transfer-back (do (do! host sam :transfer {:room room :person kim})
                                                    (do! host kim :transfer {:room room :person sam}))))
                             (invoke! instance actor op args))]
               (is (= [:open] (mapv :status (ask! kim (lend-it ladder)))))
               (is (= 1 @attempts))
               (is (empty? (:allowed (view sam))))
               (is (= 1 (loans host memory)))))))))))

(deftest the-owner-can-allow-an-action-in-a-room
  (with-team
    (fn [serve]
      (serve
       (fn [{:keys [host sam kim room memory drill ladder ana ask! view results]}]
         (let [lend-it #(hash-map :memory memory :action lend :inputs {:tool % :to ana :until until})
               [{:keys [id]}] (ask! sam (lend-it drill))]
           (do! host sam :answer-request {:room room :request id :answer "always"})
           (is (= [{:memory memory :action lend :title "Lend a tool"}] (:allowed (view sam))))
           (is (nil? (:allowed (view kim))))
           (testing "then it is done with the answer, for anybody who may ask the agent"
             (is (= [{:status :done :allowed? true :by "Sam"}] (mapv #(select-keys % [:status :allowed? :by]) (ask! kim (lend-it ladder)))))
             (is (re-find #"allowed this" (first @results)))
             (is (= 2 (loans host memory)))
             (is (re-find #"^mira <.*@agents" (:geschichte.commit/author (head-commit host memory)))))
           (testing "other actions still ask"
             (is (= [:open] (mapv :status (ask! kim {:memory memory :action take-back :inputs {:tool drill}})))))
           (testing "two in one answer that exclude each other: the second stays a question"
             (let [id (:id (first (:requests (last (:chat (view sam))))))]
               (do! host sam :answer-request {:room room :request id :answer "always"})
               (is (= [:done] (mapv :status (ask! sam {:memory memory :action take-back :inputs {:tool ladder}}))))
               (is (= [:done :open] (mapv :status (ask! sam (lend-it drill) (assoc-in (lend-it drill) [:inputs :until] (str (.plusDays (LocalDate/parse until) 1)))))))
               (is (= [:done] (mapv :status (ask! sam {:memory memory :action take-back :inputs {:tool drill}}))))))
           (testing "until its file changes"
             (let [conn ((:file-conn host) memory)]
               (files/save! conn sam {:command (c/id) :memory memory :generation 1 :basis (files/head conn) :path lend
                                      :text (str (:text (files/document conn {:path lend})) "\n;; other rules\n")})
               (is (= [:open] (mapv :status (ask! sam (lend-it drill)))))))
           (testing "or until the owner asks to be asked"
             (is (= :denied (refused host kim :withdraw-permission {:room room :memory memory :action take-back})))
             (do! host sam :withdraw-permission {:room room :memory memory :action take-back})
             (is (= :missing (refused host sam :withdraw-permission {:room room :memory memory :action take-back}))))
           (testing "and never for the next owner of the room"
             (do! host sam :transfer {:room room :person kim})
             (is (empty? (:allowed (view kim)))))))))))
