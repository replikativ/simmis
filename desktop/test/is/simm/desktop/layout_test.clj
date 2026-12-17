(ns is.simm.desktop.layout-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.layout :as layout]))

(defn run [& events] (reduce layout/step (layout/initial) events))
(def studio (layout/pane :memory "studio"))
(def room (layout/pane :room "team"))
(def directory [{:id "team" :memories [{:id "team" :native? true}]}
                {:id "studio" :memories [{:id "studio-notes" :native? true} {:id "team" :generation 8}]}])

(deftest saved-preferences-are-projected-before-use
  (doseq [bad [nil 42 {} {:columns "bad"} {:columns [42 {:tabs [:unknown]}]}]]
    (is (= (layout/initial) (layout/restore bad))))
  (is (= (run [:open :history] [:pin :history])
         (layout/restore {:columns [{:tabs [:intake :history :unknown :history] :selected :history}]
                          :pins #{:history :gone} :theme :bad :cuts [42] :actor "old" :draft "drop"}))))

(deftest split-join-and-restore
  (is (= (layout/initial) (run [:split])))
  (let [l (run [:open :history] [:open :intake] [:split] [:width 0 34] [:pin :history] [:theme])
        joined (layout/step l [:join])]
    (is (= [:intake :history] (layout/showing l)))
    (is (= l (layout/restore (edn/read-string (pr-str l)))))
    (is (= :light (:theme l)))
    (is (= [34] (:cuts l)))
    (is (= [80] (:cuts (layout/step l [:width 0 100]))))
    (is (= [:intake] (layout/showing joined)))
    (is (= #{:history} (:pins joined)))
    (is (= l (layout/step l [:close :history])))
    (is (= [:history] (layout/showing (layout/step l [:close :intake]))))))

(deftest navigation-is-idempotent-and-does-not-change-pins
  (let [l (run [:pin :intake]) other (layout/from-url l "history")]
    (is (= (layout/initial) (run [:close :intake])))
    (is (= "?workspace=history" (layout/href other)))
    (is (= #{:intake} (:pins other)))
    (is (= other (layout/from-url other "history")))
    (is (= :intake (layout/focused (layout/from-url other "intake"))))
    (doseq [bad [nil "" "admin" "room.a~0" "room.a.b.1"]]
      (is (= other (layout/from-url other bad))))
    (is (= l (layout/step other [:close :history])))))

(deftest independent-stacks
  (let [l (run [:open room] [:split] [:open studio] [:split] [:open :research])
        moved (layout/step l [:move studio 2])]
    (is (= [:research :intake room] (layout/showing l)))
    (is (= [studio :research] (get-in l [:columns 0 :tabs])))
    (is (= [:research :intake studio] (layout/showing moved)))
    (is (= studio (layout/focused moved)))
    (is (= moved (layout/restore moved)))
    (is (= [47 67] (:cuts (layout/step moved [:width 0 90]))))
    (is (= [:research :intake room] (layout/showing (layout/step moved [:open room]))))))

(deftest scoped-copies-share-one-interest-and-heal-on-withdrawal
  (let [split (run [:open studio] [:pin studio] [:context studio] [:duplicate studio])
        copy (layout/focused split)
        healed (layout/reconcile split (take 1 directory))]
    (is (= [studio copy] (layout/showing split)))
    (is (= ["studio"] (:rooms (layout/interests split))))
    (is (= "?workspace=memory.studio~1" (layout/href split)))
    (is (= copy (layout/focused (layout/from-url (layout/initial) "memory.studio~1"))))
    (is (= split (layout/restore split)))
    (is (= (layout/initial) healed))
    (is (= (layout/initial) (layout/reconcile (layout/from-url (layout/initial) "memory.unknown") directory)))))

(deftest shared-links-never-follow-a-new-grant
  (let [l (layout/from-url (layout/initial) "memory.studio.team.8")
        changed (assoc-in directory [1 :memories 1 :generation] 9)]
    (is (= l (layout/reconcile l directory)))
    (is (= [["studio" "team" 8]] (:documents (layout/interests l))))
    (is (= (layout/initial) (layout/reconcile l changed)))))

(deftest exchange-keeps-focus-and-context
  (let [l (run [:open room] [:context room] [:split])
        moved (layout/step l [:exchange room :intake])]
    (is (= [:intake room] (layout/showing moved)))
    (is (= #{room} (:contexts moved)))
    (is (= room (layout/focused moved)))
    (is (= moved (layout/step moved [:exchange :unknown room])))))

(deftest alongside-and-column-moves-preserve-inactive-siblings
  (let [l (run [:open :history] [:open room] [:alongside studio] [:bottom studio])
        swapped (layout/step l [:swap])]
    (is (= [room studio] (layout/showing l)))
    (is (= [:intake :history room] (get-in swapped [:columns 1 :tabs])))
    (is (= studio (layout/focused swapped)))
    (is (= #{studio} (:bottom (layout/restore swapped))))
    (is (= l (layout/step swapped [:swap])))
    (is (= [room studio] (layout/showing (layout/step l [:exchange :history room]))))
    (is (= 3 (count (layout/showing (layout/step l [:alongside studio])))))))

(deftest scoped-navigation-roundtrips
  (let [id (str (random-uuid)) revision (str (random-uuid))]
    (doseq [tab [(layout/address room {:anchor id})
                 (layout/address room {:execution id})
                 (layout/address room {:thread id})
                 (layout/address studio {:path "Docs/Test!.md" :revision revision :block id})
                 (layout/address studio {:path "Docs/Test.md" :fragment "^sample"})
                 (layout/address [:memory "studio" 0 "team" 8]
                                 {:path "Test.md" :fragment "Counting visits" :revision revision})]]
      (is (= tab (layout/focused (layout/from-url (layout/initial) (layout/route tab))))))))
