(ns is.simm.desktop.sync.excerpt-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.sync.excerpt :as e]))

(def location {:room "studio" :memory "notes" :generation 3 :revision "abcdef123" :path "Page.md"})
(def doc {:revision "abcdef123" :path "Page.md" :text "secret# Title\nBody\nMore"
          :sections [{:from 6 :to 13} {:from 14 :to 18 :groups ["b"]} {:from 19 :to 23}]
          :fragments {"More" 19}})

(deftest preview-has-an-exact-target
  (let [invoke (fn [op args]
                 (is (= op :files))
                 (is (= location (dissoc args :compact :locate)))
                 (is (:compact args))
                 {:document doc})
        read! #(e/read-target invoke (merge location %))]
    (is (= "Title" (:title (read! {}))))
    (is (= "Body\nMore" (:detail (read! {}))))
    (is (= "Body" (:detail (read! {:block "b"}))))
    (let [id "00000000-0000-4000-8000-000000000001" text (str "- Drill\n- Saw ^" id "\n  - Blade\n")]
      (is (= "Saw\n  - Blade"
             (:detail (e/read-target (constantly {:document (assoc doc :text text :sections [{:from 0 :to (count text) :groups [] :items [{:from 2 :to 8} {:from 10 :to (count text) :id id}]}])})
                                     (assoc location :block id))))))
    (is (= "More" (:detail (read! {:fragment "More"}))))
    (is (= {:error :unavailable} (read! {:block "other"})))
    (is (= {:error :unavailable} (read! {:fragment "other"})))
    (doseq [reply [{:error :denied} {:document (assoc doc :revision "changed")}]]
      (is (= {:error :unavailable} (e/read-target (constantly reply) location))))))

(deftest schema-and-posts
  (let [entity {:fields [{:label "Stage" :id "s"} {:label "Person" :id "p" :target true}]
                :record {:roles ["customer"] :title "Example" :values {"s" "New" "p" "opaque" "other" "secret"}}}
        card (e/read-target (constantly {:document (assoc doc :domain entity)}) location)]
    (is (= "Example" (:title card)))
    (is (= "customer\nStage · New\nPerson · Linked record" (:detail card))))
  (let [msg {:room "studio" :message "m" :op :post}
        invoke (fn [op args]
                 (is (= :workspace op))
                 (is (= {:anchor "m" :room "studio" :compact true} args))
                 {:chat [{:author "Mira" :id "m" :text (apply str (repeat 500 "x"))}]})]
    (is (= 281 (count (:detail (e/read-target invoke msg)))))
    (is (= {:error :unavailable}
           (e/read-target (constantly {:chat [{:id "other" :text "wrong"}]}) msg)))))
