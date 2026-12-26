(ns is.simm.desktop.sharing-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.chat.sampling :as sampling]
            [is.simm.desktop.sharing :as sharing]
            [is.simm.desktop.writing-down :as writing-down])
  (:import [java.io ByteArrayInputStream]))

(deftest a-share-belongs-to-its-session
  (let [calls (atom []) access (atom 1) heard (atom "hello")
        host {:fence (Object.) :shares (atom {})
              :share-screen! (fn [room actor event data] (swap! calls conj [event room actor data]) "s1")
              :narrate (fn [_] {:text @heard})
              :save-picture! (fn [& args] (swap! calls conj [:picture (first args) (second args)]))
              :add-speech! (fn [& args] (swap! calls conj [:speech (last args)]))}
        membership (fn [_ _] @access)
        control! (fn [session data] (sharing/control! host session "kim" membership data))
        send! (fn [session kind & [authorize]]
                (sharing/receive! host session (or authorize (constantly "kim")) membership "s1" kind
                                  (ByteArrayInputStream. (byte-array 3))))]
    (is (= {:share "s1"} (control! "mine" {:event "start" :room "r" :sound true})))
    (is (= {:ok true} (control! "mine" {:event "heartbeat" :share "s1"})))
    (is (= [{:ok true} {:ok true}] [(send! "mine" :picture) (send! "mine" :sound)]))
    (is (= [[:started "r" "kim" {:sound true}] [:picture "r" "s1"] [:speech "hello"]] @calls))
    (testing "nobody else can use it, and it needs access and a session"
      (is (= :denied (:error (control! "other" {:event "stop" :share "s1"}))))
      (is (= :denied (:error (send! "other" :picture))))
      (is (= :denied (:error (send! "mine" :picture (constantly nil)))))
      (reset! access 2)
      (is (= :denied (:error (send! "mine" :sound))))
      (reset! access 1)
      (is (= 3 (count @calls))))
    (testing "a page that starts again ends what it shared before"
      (is (= {:share "s1"} (control! "mine" {:event "start" :room "r"})))
      (is (= [:finished :started] (map first (drop 3 @calls))))
      (reset! calls [1 2 3]))
    (sharing/expire! host (constantly true))
    (is (= 3 (count @calls)) "a live one goes on")
    (sharing/expire! host (constantly false))
    (is (= [:finished "r" "kim" {:share "s1"}] (last @calls)))
    (is (= :denied (:error (send! "mine" :picture))))
    (reset! access nil)
    (is (= :denied (:error (control! "mine" {:event "start" :room "r"}))))))

(deftest pieces-of-a-video
  (let [saved (atom []) fail (atom nil)
        host {:fence (Object.) :shares (atom {}) :share-screen! (constantly "s1")
              :add-video! (fn [_ _ start end first? bytes] (when @fail (throw (ex-info "" {:reason @fail})))
                            (swap! saved conj [(- end start) first? (alength ^bytes bytes)]))}
        membership (constantly 1)
        send! (fn [part piece size] (sharing/receive! host "mine" (constantly "kim") membership "s1" :video
                                                      (ByteArrayInputStream. (byte-array size)) {:part part :piece piece :age 60000 :length (* 5000 (inc piece))}))]
    (sharing/control! host "mine" "kim" membership {:event "start" :room "r"})
    (is (= (repeat 3 {:ok true}) [(send! 0 0 1) (send! 0 1 2) (send! 0 1 2)]) "one that arrives twice is kept once")
    (is (= [[5000 true 1] [10000 false 2]] @saved) "with how long it is until there")
    (is (= :gap (:error (send! 0 3 1))))
    (is (= :gap (:error (send! 1 1 1))) "a part starts with its first piece")
    (is (= {:ok true} (send! 1 0 9)))
    (is (= [true 9] (rest (peek @saved))))
    (is (= :gap (:error (send! 0 2 1))) "the last part is over")
    (reset! fail :space)
    (is (= :space (:error (send! 1 1 1))))
    (reset! fail nil)
    (is (= {:ok true} (send! 1 1 1)) "it can be sent again")
    (is (= [:invalid :denied] [(:error (send! nil 0 1))
                               (:error (sharing/receive! host "other" (constantly "kim") membership "s1" :video
                                                         (ByteArrayInputStream. (byte-array 1)) {:part 2 :piece 0 :age 0 :length 1}))]))))

(deftest when-a-picture-is-taken
  (let [frame (fn [different] (int-array (concat (repeat different 200) (repeat (- 5000 different) 0))))
        blank (frame 0) edited (frame 60)
        first-one (sampling/request {} 0 blank)
        arrived (sampling/answer first-one true)
        taken? #(identical? %3 (:pending (sampling/request %1 %2 %3)))]
    (is (identical? blank (:pending first-one)))
    (is (not (sampling/due? first-one 60000)) "one is on its way")
    (is (not (taken? arrived 60000 (frame 0))) "nothing changed")
    (is (not (taken? arrived 60000 (frame 40))) "a blinking cursor")
    (is (not (taken? arrived 5000 edited)) "too soon")
    (is (taken? arrived 20000 edited) "one digit changed")
    (is (taken? arrived 20000 (int-array 10)) "the window has another size")
    (testing "a picture that got lost is still due"
      (is (taken? (sampling/answer first-one false) 20000 blank)))))

(deftest a-page-of-what-a-file-says
  (let [saved (atom {}) heard (atom [{:start-seconds 0.0 :text "Good morning."} {:start-seconds 120.0 :text nil} {:start-seconds 240.0 :text "Goodbye."}])
        host {:fence (Object.) :transcribe-file (fn [bytes] (assert (= 3 (alength bytes))) {:chunks @heard})}
        recording (atom "AAAA")
        invoke! (fn [op {:keys [path download base64 create-only]}]
                  (case op
                    :files (cond download {:document (when (= path "Calls/Monday.mp3") {:base64 @recording})}
                                 path (when (@saved path) {:document {:path path}})
                                 :else {:head "h1"})
                    :save-file (do (assert create-only)
                                   (swap! saved assoc path (String. (.decode (java.util.Base64/getDecoder) ^String base64) "UTF-8")) {:receipt {}})))
        write! #(writing-down/write! host invoke! {:path %})]
    (is (= {:path "Calls/Monday transcript.md"} (write! "Calls/Monday.mp3")))
    (is (= ["**0:00** Good morning." "**4:00** Goodbye."] (re-seq #"\*\*.*" (@saved "Calls/Monday transcript.md"))))
    (testing "an existing page is opened, not replaced"
      (reset! heard [])
      (is (= {:path "Calls/Monday transcript.md"} (write! "Calls/Monday.mp3"))))
    (reset! saved {})
    (testing "what was hidden, deleted or replaced meanwhile is not written down"
      (doseq [now [nil "BBBB"]]
        (reset! recording "AAAA")
        (let [host (assoc host :transcribe-file (fn [_] (reset! recording now) {:chunks [{:start-seconds 0.0 :text "Secret."}]}))]
          (is (= {:error :missing} (writing-down/write! host invoke! {:path "Calls/Monday.mp3"})))
          (is (= {} @saved))))
      (reset! recording "AAAA"))
    (is (= {:error :silent} (write! "Calls/Monday.mp3")))
    (is (= {:error :missing} (write! "Calls/Gone.mp3")))
    (is (= {:error :invalid} (write! "Notes.md")))))
