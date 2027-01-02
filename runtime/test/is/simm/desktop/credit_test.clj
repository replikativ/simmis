(ns is.simm.desktop.credit-test
  "Allowances, own credit and what a room holds while an agent works."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.resource :as r]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.organization :as organization]
            [kontor.resource :as kontor]))

(defn- reason [f] (try (f) nil (catch Exception e (organization/reason e))))

(defn- with-people [f]
  (let [admin (random-uuid)]
    (c/with-organization (str admin) "Ada Admin"
      (fn [conn]
        (let [change! (fn [by request] (organization/change! conn by (merge {:command (random-uuid)} request)))
              sam (change! admin {:op :add-person :id (random-uuid) :home (random-uuid) :memory (random-uuid)
                                  :name "Sam" :email "sam@example.invalid" :role :user :password-hash "set"})]
          (f {:conn conn :admin admin :sam sam :change! change!
              :now #(credit/statement @conn %)
              :hold! #(let [id (random-uuid)] [id (credit/hold! conn {:id id :person %1 :room (random-uuid) :most %2})])}))))))

(deftest an-allowance-pays-before-own-credit
  (with-people
    (fn [{:keys [conn admin sam change! now hold!]}]
      (change! admin {:op :set-allowance :person sam :microdollars 1000})
      (let [payment {:id (random-uuid) :person sam :microdollars 500}]
        (credit/top-up! conn payment)
        (credit/top-up! conn payment)
        (is (= 500 (:own (now sam))) "a payment counts once")
        (is (= 1500 (:available (now sam)))))
      (let [[a held] (hold! sam 1200)
            [b rest] (hold! sam 1200)]
        (is (= [1200 300] [held rest]) "a second agent gets what is left")
        (is (= :no-credit (reason #(hold! sam 1))))
        (is (= [0 1500] ((juxt :available :held) (now sam))))
        (credit/settle! conn a 1100)
        (is (= [1000 100 100] ((juxt :used :own :available) (now sam))) "allowance first, then own credit")
        (credit/settle! conn b 0)
        (credit/settle! conn b 300)
        (is (= [1000 400 400 0] ((juxt :used :own :available :held) (now sam))) "settling again changes nothing")
        (is (= [1100] (map :spent (:rooms (now sam)))))
        (is (= (- 1000000000 1000) (:company (credit/overview @conn)))))
      (testing "a new month brings a new allowance and keeps own credit"
        (with-redefs [credit/this-month (constantly "2999-01")]
          (is (= [0 1400 []] ((juxt :used :available :rooms) (now sam)))))))))

(deftest admins-set-the-limits
  (with-people
    (fn [{:keys [conn admin sam change! now hold!]}]
      (is (= c/allowance (:allowance (now sam))))
      (change! admin {:op :set-allowance :microdollars 700})
      (is (= [700 700] (map (comp :allowance now) [admin sam])))
      (change! admin {:op :set-allowance :person sam :microdollars 0})
      (is (= [700 0] (map (comp :allowance now) [admin sam])))
      (is (= :no-credit (reason #(hold! sam 1))))
      (change! admin {:op :set-allowance :person sam :microdollars nil})
      (is (= 700 (:allowance (now sam))))
      (doseq [request [{:op :set-allowance :person sam :microdollars 9} {:op :set-allowance :microdollars 9}
                       {:op :change-credit :microdollars 9}]]
        (is (= :denied (reason #(change! sam request)))))
      (testing "an allowance is a limit, not money"
        (change! admin {:op :change-credit :microdollars -999999900})
        (is (= [100 700] ((juxt :available :allowance) (now sam))))
        (is (= :invalid (reason #(change! admin {:op :change-credit :microdollars -101}))))
        (let [command {:op :change-credit :microdollars 50 :command (random-uuid)}]
          (change! admin command)
          (change! admin command)
          (is (= 150 (:company (credit/overview @conn))) "a repeated command counts once")))
      (testing "admins see how much, not where"
        (let [[id] (hold! sam 60)]
          (credit/settle! conn id 60))
        (let [row (some #(when (= sam (:id %)) %) (organization/people @conn admin))]
          (is (= {:allowance 700 :used 60 :own-limit? false} (:credit row)))
          (is (nil? (:credit (first (organization/people @conn sam))))))))))

(deftest every-coin-is-somewhere
  (with-people
    (fn [{:keys [conn admin sam hold!]}]
      (credit/top-up! conn {:id (random-uuid) :person sam :microdollars 5000})
      (doall (pmap (fn [[who n spent]] (credit/settle! conn (first (hold! who n)) spent))
                   (for [i (range 12)] [(if (even? i) admin sam) (* 100 (inc i)) (* 30 i)])))
      (let [amount #(get (kontor/balance conn %) credit/unit 0M)]
        (is (zero? (amount (kontor/account-ref credit/held))))
        (is (= 1980M (amount kontor/sink-account)))
        (is (zero? (reduce + (map first (d/q '[:find ?n ?p :where [?p :kontor.posting/amount ?n]] @conn)))))))))

(deftest a-crash-loses-no-money
  (c/with-rooms {}
    (fn [{:keys [owner open organization]}]
      (let [person (parse-uuid owner)
            now #(credit/statement @organization person)
            hold! (fn [host] (let [id (random-uuid)]
                               (credit/hold! organization {:id id :person person :room (parse-uuid c/room) :most 1000})
                               id))]
        (testing "before the money reached the room"
          (open hold!)
          (is (= 1000 (:held (now))))
          (open (fn [_] (is (= [0 0] ((juxt :held :used) (now)))))))
        (testing "after it reached the room"
          (open (fn [host] (r/pay-in! (:control host) {:id (hold! host) :who "Test" :why "Held" :microdollars 1000})))
          (open (fn [host]
                  (is (= [0 0] ((juxt :held :used) (now))))
                  (is (zero? (allowance/balance (:control host)))))))
        (testing "after the room gave it back"
          (open (fn [host]
                  (r/pay-in! (:control host) {:id (hold! host) :who "Test" :why "Held" :microdollars 1000})
                  (#'allowance/pay-back! (:control host) (first (credit/open-holds @organization (parse-uuid c/room))))))
          (is (= 1000 (:held (now))))
          (open (fn [_] (is (= [0 0] ((juxt :held :used) (now)))))))))))

(deftest admission-rechecks-spending
  (with-people
    (fn [{:keys [conn admin sam change! now]}]
      (let [room! #(change! sam {:op :create-room :id (random-uuid) :memory (random-uuid) :title %})
            a (room! "A") b (room! "B")
            limit! #(change! sam {:op :set-room-limit :room a :microdollars %})
            desk {:organization conn :room-id (str a)}
            quote! #(allowance/funds desk false)
            reserve! (fn [room n]
                       (let [id (random-uuid)]
                         [id (credit/hold! conn {:id id :person sam :room room :most n})]))]
        (change! admin {:op :set-allowance :person sam :microdollars 100})
        (credit/top-up! conn {:id (random-uuid) :person sam :microdollars 50})
        (limit! 120)
        (is (= {:available 120 :limited? true} (quote!)))
        (testing "a competing room can consume an allowance after the quote"
          (let [[other held] (reserve! b 90)
                [id amount] (reserve! a 120)]
            (is (= [90 60] [held amount]))
            (is (= :no-credit (:unfunded (quote!))))
            (is (= :no-credit (reason #(reserve! a 1))))
            (credit/settle! conn id 30)
            (credit/settle! conn other 0)
            (is (= [10 30 120] ((juxt :used :own :available) (now sam))))
            (is (= {:spent 30 :held 0 :limit 120} (:budget (allowance/funds desk))))))
        (testing "the writer also sees a new room limit"
          (is (= 90 (:available (quote!))))
          (limit! 40)
          (let [[id amount] (reserve! a 90)]
            (is (= 10 amount))
            (is (= :room-spent (:unfunded (quote!))))
            (is (= :room-spent (reason #(reserve! a 1))))
            (is (= [{:id id :person sam :amount 10}] (credit/open-holds @conn a)))
            (credit/settle! conn id 10)))
        (testing "one UTC month per calculation, sampled again by the writer"
          (change! admin {:op :set-allowance :person sam :microdollars 40})
          (let [month (credit/this-month)
                calls (atom 0)]
            (with-redefs [credit/this-month #(if (= 1 (swap! calls inc)) month "2999-01")]
              (is (= :room-spent (:unfunded (quote!))))
              (is (= 1 @calls))
              (let [[id amount] (reserve! a 120)]
                (is (= 40 amount))
                (is (= 2 @calls))
                (is (= ["2999-01" 40 0]
                       ((juxt :simmis.hold/month :simmis.hold/company :simmis.hold/own)
                        (d/entity @conn [:simmis.hold/id id]))))
                (credit/settle! conn id 0)))))))))
