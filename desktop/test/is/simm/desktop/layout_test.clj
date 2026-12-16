(ns is.simm.desktop.layout-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.layout :as layout]))

(deftest saved-preferences-are-projected-before-use
  (doseq [bad [nil 42 {} {:tabs "intake"} {:tabs [:unknown]}]]
    (is (= (layout/initial) (layout/restore bad))))
  (is (= {:tabs [:history :intake] :active :history :pins #{:history}
          :width 75 :theme :system :split? false}
         (layout/restore {:tabs [:history :history :unknown :intake]
                          :active :gone :pins #{:history :gone}
                          :width 94 :split? "true" :theme :gone
                          :draft "do not store" :actor "old"}))))

(deftest split-join-and-restore
  (let [split (reduce layout/step (layout/initial)
                      [[:split] [:open :history] [:pin :intake] [:theme] [:width 34]])
        swapped (layout/step split [:swap])
        joined (layout/step swapped [:split])]
    (is (= [:intake :history] (:tabs split)))
    (is (= [:history :intake] (:tabs swapped)))
    (is (= :light (:theme swapped)))
    (is (= 34 (:width swapped)))
    (is (= :history (layout/focused joined)))
    (is (false? (:split? joined)))
    (is (= swapped (layout/step joined [:split])))
    (is (= swapped (layout/restore (edn/read-string (pr-str swapped)))))
    (is (= split (layout/step split [:close :intake])))
    (is (= [:history] (:tabs (reduce layout/step split [[:pin :intake] [:close :intake]]))))
    (let [closed (layout/step split [:close :history])]
      (is (= :intake (layout/focused closed)))
      (is (false? (:split? closed))))))

(deftest navigation-is-idempotent-and-does-not-change-pins
  (let [start (layout/initial)
        pinned (layout/step start [:pin :intake])
        other (layout/from-url pinned "history")]
    (is (= start (layout/step start [:close :intake])))
    (is (= "?workspace=history" (layout/href other)))
    (is (= #{:intake} (:pins other)))
    (is (= other (layout/from-url other "history")))
    (is (= :intake (layout/focused (layout/from-url other "intake"))))
    (doseq [bad [nil "" "admin"]]
      (is (= other (layout/from-url other bad))))
    (is (= pinned (layout/step other [:close :history])))))

(deftest split-keeps-new-focus-visible
  (let [layout (reduce layout/step (layout/initial)
                       [[:split] [:pin :history] [:open [:room "team" 0]] [:open [:memory "team" 0]] [:swap]])]
    (is (= [[:memory "team" 0] :intake [:room "team" 0] :history] (:tabs layout)))
    (is (= layout (layout/restore layout)))
    (is (= [[:memory "team" 0] :history] (take 2 (:tabs (layout/from-url layout "history")))))
    (is (= #{:history} (:pins layout)))))

(deftest scoped-copies-share-one-interest-and-heal-on-withdrawal
  (let [page (layout/pane :memory "studio")
        split (reduce layout/step (layout/initial) [[:open page] [:pin page] [:duplicate page]])
        copy (layout/focused split)
        healed (layout/reconcile split ["team"])]
    (is (not= page copy))
    (is (= [page copy] (layout/showing split)))
    (is (= ["studio"] (:rooms (layout/interests split))))
    (is (= "?workspace=memory.studio~1" (layout/href split)))
    (is (= copy (layout/focused (layout/from-url (layout/initial) "memory.studio~1"))))
    (is (= split (layout/restore split)))
    (is (= [:intake] (:tabs healed)))
    (is (empty? (:pins healed)))
    (is (= (layout/initial) (layout/from-url (layout/initial) "memory.unknown")))))

(deftest dragging-can-only-exchange-visible-tabs
  (let [room (layout/pane :room "team")
        l (reduce layout/step (layout/initial) [[:open room] [:open :history] [:pin room]])
        moved (layout/step l [:exchange room :intake])
        split (layout/step moved [:split])]
    (is (= [room :intake :history] (:tabs moved)))
    (is (= #{room} (:pins moved)))
    (is (= moved (layout/step moved [:exchange :unknown room])))
    (is (= split (layout/step split [:exchange room :intake])))
    (is (= (layout/step split [:swap]) (layout/step split [:exchange room :history])))))
