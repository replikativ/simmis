(ns is.simm.desktop.models-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.models :as models]))

(def ^:private known
  {"paid" {:id "paid" :provider :openai :name "Paid 2" :capabilities #{:tools} :pricing {:input 2.0 :output 10.0}
           :long-context {:above 272000 :pricing {:input 4.0 :output 15.0 :cache-read 1.0}}}
   "plan" {:id "plan" :provider :claude-code :name "Paid 2 (Code CLI)" :capabilities #{:tools} :pricing {:input 0 :output 0}
           :list-price-of "paid"}
   "plan-default" {:id "plan-default" :provider :claude-code :name "Claude Code Paid 1 (default)" :capabilities #{:tools}
                   :pricing {:input 0 :output 0} :list-price-of "paid"}
   "plan-one" {:id "plan-one" :provider :claude-code :name "Paid 1" :capabilities #{:tools} :pricing {:input 0 :output 0}
               :list-price-of "paid"}
   "worthless" {:id "worthless" :provider :claude-code :name "A" :capabilities #{:tools} :pricing {:input 0 :output 0}}
   "old" {:id "old" :provider :openai :name "Old" :retired true :capabilities #{:tools} :pricing {:input 1.0 :output 1.0}}
   "mute" {:id "mute" :provider :openai :name "Mute" :capabilities #{} :pricing {:input 1.0 :output 1.0}}
   "cheap" {:id "cheap" :provider :openai :name "Cheap" :capabilities #{:tools} :pricing {:input 0.1 :output 0.5}}})

(use-fixtures :each
  (fn [f]
    (registry/ensure-models-loaded!)
    (let [before @providers/providers]
      (try (reset! providers/providers {:openai ::key :claude-code ::login})
           (with-redefs [registry/registry (atom (with-meta known (meta @registry/registry)))] (f))
           (finally (reset! providers/providers before))))))

(deftest an-admin-allows-models-or-whole-providers
  (is (= [] (models/configured nil) (models/configured " , ")))
  (is (= ["paid" "anything"] (models/configured "paid, anything,paid")) "exact ids are taken as written")
  (testing "a provider offers what can use tools and has a price, by name"
    (is (= ["cheap" "paid"] (models/configured "openai")))
    (is (= ["plan-one" "plan" "cheap" "paid"] (models/configured "claude-code,openai,cheap")) "one id per name"))
  (testing "no access, no models, and the admin is told"
    (is (= ["cheap"] (models/configured "fireworks,cheap")))
    (is (= ["fireworks"] (models/unreachable "fireworks, openai,cheap"))))
  (is (thrown-with-msg? Exception #"Reserved" (models/configured "openai,luna"))))

(deftest people-see-what-a-model-costs
  (is (= {"plan" {:name "Paid 2" :provider "Claude Code" :input 2.0 :output 10.0
                  :long {:input 4.0 :output 15.0 :above 272000}}
          "luna" {:name "Cheap" :provider "OpenAI" :input 0.1 :output 0.5}}
         (models/catalog {"luna" "cheap" "rehearsal" "local"} ["rehearsal" "luna" "plan" "unknown"])))
  (is (= {} (models/catalog {} ["rehearsal"]))))

(deftest a-subscription-can-need-more-than-the-usual-hold
  (is (= allowance/reserve (allowance/reserve-for "unknown") (allowance/reserve-for "paid")
         (allowance/reserve-for "plan")))
  (swap! registry/registry assoc "astra" {:id "astra" :provider :codex-subscription
                                          :context 272000 :max-output 128000 :list-price-of "list"}
         "list" {:id "list" :provider :openai :pricing {:input 8.0 :output 40.0}})
  (is (> (allowance/reserve-for "astra") (* 128000 40) allowance/reserve)))
