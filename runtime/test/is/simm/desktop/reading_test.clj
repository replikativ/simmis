(ns is.simm.desktop.reading-test
  "What an assistant is given of a room's conversation, and what it can look up."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.asking-test :as asking]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.scripted :as scripted]))

(def ^:private with-team #'asking/with-team)

(defn- posts [task] (keep #(when (str/starts-with? % "{") (edn/read-string %)) (str/split-lines task)))

(deftest an-assistant-follows-the-discussion
  (with-team
    (fn [{:keys [host sam kim room agent change! ask!]}]
      (let [seen (atom []) answer (atom "Fine by me.")
            last-task #(:task (peek @seen))
            say (fn [who text & [reply]] (get-in (do! host who :post (cond-> {:room room :text text} reply (assoc :reply reply))) [:receipt :message]))
            stored #(let [conn (:conn ((:lookup host) room))]
                      (filter string? (map :v (d/datoms @conn :eavt))))]
        (scripted/with-model* (fn [step] (swap! seen conj step) (let [a @answer] (if (fn? a) (a step) a)))
          (fn []
            (testing "with nothing said before, the request stands alone"
              (ask! sam "Hello")
              (is (= "Hello" (last-task))))
            (let [price (say kim "The warehouse asks 4,200 a month, zebra terms")
                  _ (say sam "That is above what we planned")
                  side (say kim "Meanwhile, who books the flights?")
                  _ (say sam "I can book them" side)]
              (testing "what others said is there, in order, with who said it"
                (ask! sam "What do you think?")
                (let [task (last-task) said (posts task)]
                  (is (= [["Sam" "Hello"] ["Mira (you)" "Fine by me."] ["Kim" "The warehouse asks 4,200 a month, zebra terms"]
                          ["Sam" "That is above what we planned"] ["Kim" "Meanwhile, who books the flights?"] ["Sam" "I can book them"]]
                         (map (juxt :by :text) said)))
                  (is (= side (:reply-to (last said))))
                  (is (str/includes? task "In this room: Kim, Sam, Mira (assistant)."))
                  (is (str/ends-with? task "Current request from Sam:\nWhat do you think?"))
                  (is (= 1 (count (re-seq #"Hello" task))) "its own exchanges are not repeated")))
              (testing "it knows what is open, and a change of that does not refuse a waiting request"
                (let [issue (get-in (do! host sam :raise-issue {:room room :title "Book flights"}) [:receipt :command])
                      issue (or issue (:id (first (:rows (:issues (ops/invoke! host sam :workspace {:room room}))))))
                      ask {:room room :agent agent :text "What is left?"}
                      digest (get-in (ops/invoke! host sam :model-context ask) [:context :digest])]
                  (is (string? digest))
                  (do! host sam :change-issue {:room room :issue issue :basis (some #(when (= issue (:id %)) (:version %)) (mapcat :rows (:rooms (ops/invoke! host sam :issues {})))) :title "Book trains"})
                  (ask! sam "What is left?" {:context-digest digest})
                  (is (str/includes? (last-task) "Open issues: Book trains"))))
              (testing "it knows what is said in a call, which refuses no waiting request either"
                (let [conference (str (random-uuid)) route #(when (= % room) conference)
                      say #(ops/hear! host route {:conference conference :at (System/currentTimeMillis) :who "Kim" :text %})
                      ask {:room room :agent agent :text "What did we agree?"}]
                  (ops/call-presence! host room kim :joined)
                  (say "We take the quieter warehouse")
                  (let [digest (get-in (ops/invoke! host sam :model-context ask) [:context :digest])]
                    (say "From March")
                    (ask! sam "What did we agree?" {:context-digest digest}))
                  (is (str/includes? (last-task) "Kim: We take the quieter warehouse"))
                  (is (str/includes? (last-task) "Kim: From March"))
                  (is (str/ends-with? (last-task) "What did we agree?"))
                  (ops/call-presence! host room kim :finished)))
              (testing "in a thread it knows the thread and what goes on around it"
                (ask! sam "And the hotel?" {:thread side :route "rehearsal"})
                (is (str/includes? (last-task) (str "in the thread that starts with message " side)))
                (is (some #(= price (:id %)) (posts (last-task)))))
              (testing "it can search and read further back"
                (reset! answer (fn [{:keys [step results]}]
                                 (case step
                                   0 (scripted/tool-call "simmis_chat" {:search "zebra"} 0)
                                   1 (scripted/tool-call "simmis_chat" {:before side :limit 1} 0)
                                   2 (scripted/tool-call "simmis_chat" {:thread side} 0)
                                   3 (scripted/tool-call "simmis_chat" {:limit 500} 0)
                                   (do (reset! seen [{:task "" :results results}]) "Done"))))
                (ask! sam "Look it up")
                (let [[found earlier thread refused] (:results (first @seen))]
                  (is (str/includes? found price))
                  (is (str/includes? earlier "above what we planned"))
                  (is (not (str/includes? earlier "flights")))
                  (is (every? #(str/includes? thread %) ["flights" "I can book them" "And the hotel?"]))
                  (is (str/includes? refused "refused")))
                (reset! answer "Noted."))
              (testing "a deleted message is not given again, nor left in the logs that assistants can query"
                (is (some #(str/includes? % "zebra terms") (stored)))
                (do! host sam :change-message {:room room :message price :delete true})
                (is (not-any? #(str/includes? % "zebra terms") (stored)))
                (ask! sam "And now?")
                (is (not (str/includes? (last-task) "zebra terms")))
                (is (not-any? #(= price (:id %)) (posts (last-task)))))
              (testing "nor is a question that was deleted"
                (let [secret (:trigger (ask! sam "My number is 555 0199 0199, keep it"))]
                  (is (some #(str/includes? % "555 0199") (stored)))
                  (do! host sam :change-message {:room room :message secret :text "My number is with Kim"})
                  (is (not-any? #(str/includes? % "555 0199") (stored)))
                  (ask! sam "Anything else?")
                  (is (str/includes? (last-task) "My number is with Kim"))))
              (testing "the same question, asked once more, stays"
                (let [text "Which day suits everybody for the visit?"
                      [one two] [(:trigger (ask! sam text)) (:trigger (ask! sam text))]
                      asked (fn [] (into {} (keep #(when (= :ask-model (:op %)) [(:trigger %) (:text %)]))
                                         (map (comp edn/read-string :v) (d/datoms @(:conn ((:lookup host) room)) :aevt :desk/event))))]
                  (is (= [text text] (map (asked) [one two])))
                  (testing "each begins a thread of its own, with its answer in it"
                    (let [chat (:chat (ops/invoke! host sam :workspace {:room room}))]
                      (is (= [[one nil] [two nil]] (for [q [one two] m chat :when (= q (:id m))] [(:thread m) (:reply m)])))
                      (is (= [[one one] [two two]] (for [q [one two] m chat :when (= q (:reply m))] [(:thread m) (:reply m)])))))
                  (do! host sam :change-message {:room room :message one :delete true})
                  (is (= [conversation/deleted text] (map (asked) [one two])))))
              (testing "turned off, it knows only its own exchanges"
                (change! sam {:listen false})
                (ask! sam "First")
                (is (= "First" (last-task)))
                (let [asked (:trigger (ask! sam "Second question here"))]
                  (is (str/includes? (last-task) "Earlier in this conversation"))
                  (is (= [asked nil] (some #(when (= asked (:id %)) [(:thread %) (:reply %)])
                                           (:chat (ops/invoke! host sam :workspace {:room room}))))
                      "what it recalls is not where the question stands")
                  (is (not (str/includes? (last-task) "flights")))
                  (do! host sam :change-message {:room room :message asked :delete true})
                  (ask! sam "Third")
                  (is (str/includes? (last-task) "First"))
                  (is (not (re-find #"Second question|deleted" (last-task)))))))))))))

(deftest only-as-much-as-fits
  (let [fitting #'conversation/fitting row (fn [n] {:message/content (apply str (repeat n "x"))})]
    (is (= 2 (count (fitting 2400 (repeat 5 (row 1000))))))
    (is (= 1 (count (fitting 10 [(row 1000)]))) "at least the last one")
    (is (= 2 (count (fitting 13000 (repeat 5 (row 100000))))) "a long one counts with what is shown of it")))

(deftest a-room-assistant-looks-for-gaps
  (with-team
    (fn [{:keys [host room sam kim change! ask!]}]
      (change! sam {:ask "room"})
      (let [seen (atom []) calls (atom [])
            request {:from "2027-01-04T17:00Z" :until "2027-01-04T20:00Z" :minutes 30}]
        (reset! (:calendar-gaps host)
                (fn [id person input]
                  (swap! calls conj [id person])
                  (period/calendar-gaps input
                    (fn [{:keys [from until]}]
                      {:observed 1000 :events [{:title "Confidential" :from (+ from 3600000) :until until}]})
                    (constantly true))))
        (scripted/with-model*
          (fn [{:keys [step results]}]
            (case step
              0 (scripted/tool-call "simmis_calendar_gaps" request 0)
              1 (scripted/tool-call "simmis_calendar_gaps" (assoc request :room "elsewhere") 0)
              2 (scripted/tool-call "simmis_calendar_gaps" (assoc request :scope "personal") 0)
              3 (do (reset! (:calendar-gaps host) nil)
                    (scripted/tool-call "simmis_calendar_gaps" request 0))
              (do (reset! seen results) "Done")))
          #(ask! kim "Find an hour"))
        (let [[found refused private stopped] @seen]
          (is (= [[room nil]] @calls))
          (is (str/includes? private "refused"))
          (is (str/includes? found "2027-01-04T18:00:00Z"))
          (is (not (str/includes? found "Confidential")))
          (is (str/includes? refused "refused"))
          (is (str/includes? stopped ":unknown")))))))

(deftest personal-gaps-use-the-home-owner
  (with-team
    (fn [{:keys [host sam]}]
      (let [room (c/home host sam)
            desk ((:lookup host) room)
            agent (first (keys (:roster @(:state desk))))
            seen (atom nil)
            calls (atom [])]
        (do! host sam :set-room-model {:room room :basis 0 :route "rehearsal"})
        (reset! (:calendar-gaps host)
                (fn [id person input]
                  (swap! calls conj [id person])
                  (period/calendar-gaps input (constantly {:observed 1 :events []}) (constantly true))))
        (scripted/with-model*
          (fn [{:keys [step results]}]
            (if (zero? step)
              (scripted/tool-call "simmis_calendar_gaps"
                                  {:scope "personal" :minutes 30 :from "2027-01-04" :until "2027-01-06"
                                   :working_hours {:zone "America/New_York" :start "09:00" :end "12:00"
                                                   :days [1 2]}} 0)
              (do (reset! seen results) "Done")))
          (fn []
            (do! host sam :ask-model {:room room :agent agent :text "Check my availability"})
            (scripted/join! desk)))
        (is (= [[room sam]] @calls))
        (is (str/includes? (str @seen) ":complete"))
        (is (str/includes? (str @seen) "2027-01-04T09:00-05:00"))
        (is (str/includes? (str @seen) "2027-01-05T12:00-05:00"))))))

(deftest group-check-includes-the-requester
  (with-team
    (fn [{:keys [host room sam kim change! ask!]}]
      (change! sam {:ask "room"})
      (let [calls (atom [])
            request {:from "2027-01-04T17:00Z" :until "2027-01-04T20:00Z" :minutes 30}]
        (reset! (:calendar-gaps host)
                (fn [id person input]
                  (swap! calls conj [id person (:with input)])
                  {:status :unknown}))
        (scripted/with-model*
          (fn [{:keys [step]}]
            (case step
              0 (scripted/tool-call "simmis_calendar_gaps" (assoc request :scope "group" :with ["@sam"]) 0)
              1 (scripted/tool-call "simmis_calendar_gaps" (assoc request :scope "group") 0)
              2 (scripted/tool-call "simmis_calendar_gaps" (assoc request :with ["@sam"]) 0)
              "Done"))
          #(ask! kim "Find half an hour with @sam"))
        (is (= [[room kim ["@sam"]]] @calls))))))

(deftest a-scheduling-suggestion-needs-its-requester
  (with-team
    (fn [{:keys [host room sam kim change! ask!]}]
      (change! sam {:ask "room"})
      (let [event {:title "Planning" :people "Sam and Kim"
                   :from "2027-01-04T09:00-08:00" :until "2027-01-04T10:00-08:00"}
            edited (assoc event :title "Budget" :until "2027-01-04T09:30-08:00")
            read-card #(-> (ops/invoke! host % :workspace {:room room}) :chat last :requests first)
            events #(get-in (ops/invoke! host sam :calendar {:room room :date %}) [:schedule :events])
            result (atom nil)]
        (scripted/with-model*
          (fn [{:keys [step results]}]
            (case step
              0 (scripted/tool-call "simmis_suggest_event" (assoc event :room room) 0)
              1 (scripted/tool-call "simmis_suggest_event" (assoc event :from "2027-01-04T09:00") 0)
              (2 3) (scripted/tool-call "simmis_suggest_event" event 0)
              (do (reset! result results) "Please review.")))
          #(is (= :completed (:status (ask! kim "Suggest planning")))))
        (is (every? #(str/includes? % "refused") (take 2 @result)))
        (is (= 1 (count (:requests (last (:chat (ops/invoke! host kim :workspace {:room room})))))))
        (is (= [true :open event] ((juxt :mine? :status :event) (read-card kim))))
        (is (false? (:mine? (read-card sam))))
        (is (empty? (events "2027-01-04")))
        (let [id (:id (read-card kim))
              cmd {:request id :room room :command (c/id) :answer "do" :event edited}
              decide #(ops/invoke! host %1 :answer-request %2)]
          (is (= :denied (:error (decide sam cmd))))
          (is (= :invalid (:error (decide kim (dissoc cmd :event)))))
          (is (= :invalid (:error (decide kim (assoc cmd :answer "always")))))
          (is (= :invalid (:error (decide kim (assoc-in cmd [:event :until] (:from event))))))
          (let [done (decide kim cmd)]
            (is (:receipt done) done)
            (is (= done (decide kim cmd)))
            (is (= :conflict (:error (decide kim (assoc cmd :event event))))))
          (is (= [:done edited] ((juxt :status :event) (read-card sam))))
          (is (= ["Budget"] (mapv :title (events "2027-01-04"))))
          (is (empty? (events "2027-01-05")))
          (is (= :decided (:error (decide kim (assoc cmd :command (c/id))))))
          (scripted/with-model*
            (fn [{:keys [step results]}]
              (if (zero? step)
                (scripted/tool-call "simmis_calendar_gaps"
                                    {:from "2027-01-04T17:00Z" :until "2027-01-04T18:00Z" :minutes 30} 0)
                (do (reset! result (first results)) "Checked.")))
            #(ask! sam "Check the room calendar"))
          (is (str/includes? @result "17:30:00Z"))
          (is (not (str/includes? @result "Budget")))
          (let [undo (-> cmd (dissoc :event) (assoc :command (c/id) :answer "undo"))]
            (is (= :denied (:error (decide sam undo))))
            (is (:receipt (decide kim undo)))
            (is (empty? (events "2027-01-04")))))))))
