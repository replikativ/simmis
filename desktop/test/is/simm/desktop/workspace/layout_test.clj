(ns is.simm.desktop.workspace.layout-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.workspace.layout :as layout]))

(defn run [& events] (reduce layout/step (layout/initial) events))
(def studio (layout/pane :memory "studio"))
(def room (layout/pane :room "team"))
(def directory [{:id "team" :manage-room? true :memories [{:id "team" :native? true}]}
                {:id "studio" :memories [{:id "studio-notes" :native? true} {:id "team" :generation 8}]}])

(deftest saved-preferences-are-projected-before-use
  (doseq [bad [nil 42 {} {:columns "bad"} {:columns [42 {:tabs [:unknown]}]}]]
    (is (= (layout/initial) (layout/restore bad))))
  (is (= (run [:open :history] [:pin :history])
         (layout/restore {:columns [{:tabs [:inbox :history :unknown :history] :selected :history}]
                          :pins #{:history :gone} :theme :bad :cuts [42] :actor "old" :draft "drop"}))))

(deftest split-join-and-restore
  (is (= (layout/initial) (run [:split])))
  (let [l (run [:open :history] [:open :inbox] [:split] [:width 0 34] [:pin :history] [:theme])
        joined (layout/step l [:join])]
    (is (= [:inbox :history] (layout/showing l)))
    (is (= l (layout/restore (edn/read-string (pr-str l)))))
    (is (= :light (:theme l)))
    (is (= [34] (:cuts l)))
    (is (= [80] (:cuts (layout/step l [:width 0 100]))))
    (is (= [:inbox] (layout/showing joined)))
    (is (= #{:history} (:pins joined)))
    (is (= l (layout/step l [:close :history])))
    (is (= [:history] (layout/showing (layout/step l [:close :inbox]))))))

(deftest navigation-is-idempotent-and-does-not-change-pins
  (let [l (run [:pin :inbox]) other (layout/from-url l "history")]
    (is (= (layout/initial) (run [:close :inbox])))
    (is (= "?workspace=history" (layout/href other)))
    (is (= #{:inbox} (:pins other)))
    (is (= other (layout/from-url other "history")))
    (is (= :inbox (layout/focused (layout/from-url other "inbox"))))
    (doseq [bad [nil "" "admin" "room.a~0" "room.a.b.1"]]
      (is (= other (layout/from-url other bad))))
    (is (= l (layout/step other [:close :history])))))

(deftest independent-stacks
  (let [l (run [:open room] [:split] [:open studio] [:split] [:open :feed])
        moved (layout/step l [:move studio {:column 2}])]
    (is (= [:feed :inbox room] (layout/showing l)))
    (is (= [studio :feed] (get-in l [:columns 0 :tabs])))
    (is (= [:feed :inbox studio] (layout/showing moved)))
    (is (= studio (layout/focused moved)))
    (is (= moved (layout/restore moved)))
    (is (= [47 67] (:cuts (layout/step moved [:width 0 90]))))
    (is (= [:feed :inbox room] (layout/showing (layout/step moved [:open room]))))))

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

(deftest insertion-and-edge-splits
  (let [l (run [:open room] [:context room] [:pin room] [:open :history])
        move #(layout/step %1 [:move %2 %3])
        front (move l :history {:column 0 :slot 0})
        left (move l room :left)
        three (move left :history :right)
        merged (move three room {:column 2 :slot 0})]
    (is (= [:history :inbox room] (layout/tabs front)))
    (is (= l (move front :history {:column 0 :slot 3})))
    (is (= [room :history] (layout/showing left)))
    (is (= [room :inbox :history] (layout/showing three)))
    (is (= [:inbox room] (layout/showing merged)))
    (is (= [room :history] (get-in merged [:columns 1 :tabs])))
    (is (= [50] (:cuts merged)))
    (is (= #{room} (:contexts merged) (:pins merged)))
    (is (= room (layout/focused merged)))
    (is (= merged (layout/step merged [:close room])))
    (is (= merged (layout/restore merged)))
    (is (= l (move l :unknown {:column 0})))
    (is (= three (move three :inbox :right)))
    (doseq [bad [{:column 3} {:column 0 :slot 4} {:column 0 :slot -1} nil]]
      (is (= l (move l room bad))))))

(deftest alongside-and-column-moves-preserve-inactive-siblings
  (let [l (run [:open :history] [:open room] [:alongside studio] [:bottom studio])
        swapped (layout/step l [:swap])]
    (is (= [room studio] (layout/showing l)))
    (is (= [:inbox :history room] (get-in swapped [:columns 1 :tabs])))
    (is (= studio (layout/focused swapped)))
    (is (= #{studio} (:bottom (layout/restore swapped))))
    (is (= l (layout/step swapped [:swap])))
    (is (= [room studio] (layout/showing (layout/step l [:move :history {:column 0 :slot 0}]))))
    (is (= 3 (count (layout/showing (layout/step l [:alongside studio])))))))

(deftest scoped-navigation-roundtrips
  (let [id (str (random-uuid)) revision (str (random-uuid))]
    (doseq [tab [(layout/address room {:anchor id})
                 (layout/address room {:execution id})
                 (layout/proposal-tab id revision)
                 (layout/address room {:thread id})
                 (layout/address studio {:path "Docs/Test!.md" :revision revision :block id})
                 (layout/address studio {:path "Docs/Test.md" :fragment "^sample"})
                 (layout/address [:memory "studio" 0 "team" 8]
                                 {:path "Test.md" :fragment "Counting visits" :revision revision})]]
      (is (= tab (layout/focused (layout/from-url (layout/initial) (layout/route tab))))))))

(deftest proposals-have-a-stable-perspective-without-subscribing-to-room-chat
  (let [l (layout/from-url (layout/initial) "proposals")]
    (is (= :proposals (layout/focused l)))
    (is (= "?workspace=proposals" (layout/href l)))
    (is (= [] (:rooms (layout/interests l))))
    (is (= l (layout/reconcile (layout/restore l) directory [])))))

(deftest a-proposal-is-a-tab-of-its-own
  (let [[memory id] (repeatedly #(str (random-uuid)))
        tab (layout/proposal-tab memory id)
        l (run [:open tab])
        thread (layout/address room {:thread id})]
    (is (= {:memory memory :proposal id} (layout/proposal tab)))
    (is (nil? (layout/proposal room)))
    (is (nil? (layout/room tab)))
    (is (= {:rooms []} (layout/interests l)) "it loads by itself")
    (is (= tab (layout/focused (layout/reconcile (layout/restore l) directory []))))
    (is (= [tab thread] (layout/showing (layout/step l [:discuss thread tab]))))
    (is (= l (layout/step l [:duplicate tab])))
    (doseq [wrong [(assoc tab 2 1) (assoc tab 3 "draft") (conj tab {:path "A.md"}) [:proposal memory]]]
      (is (= (layout/initial) (run [:open wrong]))))))

(deftest settings-follow-the-room
  (let [settings (layout/address room {:settings true})
        opened (layout/from-url (layout/initial) "room.team!settings")]
    (is (= settings (layout/focused opened)))
    (is (= "room.team!settings" (layout/route settings)))
    (is (= ["team"] (:rooms (layout/interests opened))))
    (is (= opened (layout/reconcile opened directory)))
    (is (not (some #{settings} (layout/tabs (layout/reconcile opened [])))))))

(deftest settings-require-the-current-scope
  (let [shared (layout/settings-tab (layout/attachment "studio" {:id "team" :generation 8}))
        opened (layout/from-url (layout/initial) "memory.studio.team.8!settings")
        all (reduce layout/step opened [[:pin shared] [:open :organization] [:open :system] [:open :settings]])
        permissions {:organization {:people []} :system {:template {}}}]
    (is (= shared (layout/focused opened)))
    (is (= "memory.studio.team.8!settings" (layout/route shared)))
    (is (= {:rooms []} (layout/interests opened)))
    (is (= all (layout/reconcile (layout/restore all) directory [] permissions)))
    (is (= #{:inbox :settings shared} (set (layout/tabs (layout/reconcile all directory)))))
    (let [revoked (layout/reconcile all (assoc-in directory [1 :memories 1 :generation] 9))]
      (is (empty? (:pins revoked)))
      (is (= #{:inbox :settings} (set (layout/tabs revoked)))))
    (testing "Members see who is in a room, whoever owns it"
      (is (some #{(layout/settings-tab room)}
                (layout/tabs (layout/reconcile (run [:open (layout/settings-tab room)])
                                               (assoc-in directory [0 :manage-room?] false))))))))

(deftest historical-tree-has-a-distinct-address
  (let [ref {:revision (str (random-uuid))}
        pane (layout/address [:memory "team" 0 "notes" 3] ref)
        l (layout/from-url (layout/initial) (layout/route pane))]
    (is (= pane (layout/focused l)))
    (is (not= pane (layout/base pane)))
    (is (not= pane (layout/focused (layout/reconcile l [{:id "team" :memories [{:id "notes" :generation 4}]}]))))))

(deftest examples-are-optional
  (is (= [:feed :inbox :issues :proposals :history :accounting] layout/perspectives))
  (doseq [tab [:intake :campaigns :research :simulations]]
    (is (= (layout/initial) (layout/from-url (layout/initial) (name tab))))
    (is (= (layout/initial) (layout/restore {:columns [{:tabs [tab]}]})))))

(deftest chat-links-name-files-as-agents-do
  (let [memory (str (random-uuid))
        info {:id "case" :memories [{:id memory :generation 1 :native? true} {:id "shared" :generation 4}]}
        file (fn [memory generation path] {:room "case" :memory memory :generation generation :path path})
        proposal (str (random-uuid))
        reviews [{:runs ["r"] :id proposal :version 2 :status :draft :memory memory :paths ["Case/Overview.md"]}]
        to (partial layout/file-link info reviews)]
    (is (= (file memory 1 "Documents/Refusal letter.pdf") (to "Documents/Refusal letter.pdf")))
    (is (= (file memory 1 "Case/J. Lindqvist.md") (to "Case/J. Lindqvist")))
    (is (= (file "shared" 4 "Team/Rates.md") (to "/memories/shared/Team/Rates#2026")))
    (let [tab (layout/address (layout/pane :memory "case") {:proposal proposal :path "Case/Overview.md"})]
      (is (= {:room "case" :review tab} (to "Case/Overview") (to (str "/memories/" memory "/Case/Overview.md"))))
      (is (= tab (layout/focused (layout/from-url (layout/initial) (layout/route tab)))))
      (is (= tab (layout/focused (run [:open (:review (to "Case/Overview"))])))))
    (is (= (file memory 1 "Case/Overview.md")
           (layout/file-link info (map #(assoc % :status :accepted) reviews) "Case/Overview")))
    (is (every? nil? (map to ["/memories/other/Secret.md" "/etc/passwd" "" "#Heading"])))))

(deftest discussions-reuse-a-side-stack
  (let [a (layout/address room {:thread (str (random-uuid))})
        b (layout/address room {:thread (str (random-uuid))})
        opened (run [:open room] [:discuss a room] [:pin a])
        switched (layout/step opened [:discuss b room])
        returned (layout/step switched [:discuss a room])]
    (is (= [room a] (layout/showing opened)))
    (is (= [room b] (layout/showing switched)))
    (is (= [room a] (layout/showing returned)))
    (is (= #{a} (:pins switched)))
    (is (= switched (layout/restore switched)))
    (is (= [room a] (layout/showing (layout/step switched [:close b]))))
    (is (= opened (layout/step opened [:discuss b studio])))
    (is (= [:issues a] (layout/showing (run [:open :issues] [:discuss a :issues]))))
    (is (= [room a] (layout/showing (run [:open a] [:open room] [:discuss a room]))))))

(deftest a-tab-of-a-memory-stays-in-its-draft
  (let [id (str (random-uuid))
        notes [:memory "alpha" 0 "notes" 2]
        path "Light/Québec ! #1.scene.js"
        file (layout/address notes {:path path :proposal id})
        all (layout/address notes {:proposal id})
        directory [{:id "alpha" :title "Alpha" :memories [{:id "notes" :generation 2 :title "Notes"}]}]]
    (doseq [tab [file all (layout/address notes {:proposal "new"}) (layout/address notes {:path path :proposal "new"})
                 (layout/address notes {:path "A.md" :proposal id :block (str (random-uuid))})]
            :let [l (layout/from-url (layout/initial) (layout/route tab))]]
      (is (= tab (layout/focused (layout/restore l))))
      (is (= tab (layout/focused (layout/reconcile (layout/restore l) directory []))))
      (is (= notes (layout/base tab))))
    (testing "what opens from it opens in the draft"
      (is (= id (layout/draft file)))
      (is (= (layout/address notes {:path "B.md" :proposal id}) (layout/address file {:path "B.md"})))
      (is (= all (layout/listing file)))
      (is (= notes (layout/listing (layout/address notes {:path "B.md"})))))
    (testing "until one leaves it"
      (is (= (layout/address notes {:path path}) (layout/address file {:path path :proposal nil})))
      (is (= notes (layout/address file {:proposal nil})))
      (is (nil? (layout/draft (layout/settings-tab file)))))
    (testing "a draft has no other revisions, and a proposal no files of its own"
      (doseq [suffix [(str "in:" id "/" (random-uuid) "!A.md") "in:x!A.md" "in:" (str "in:" id "/")
                      (str "in:" id "/!" (apply str (repeat 513 "x")))]
              :let [tab (layout/focused (layout/from-url (layout/initial) (str (layout/route notes) "!" suffix)))]]
        (is (not= {:path "A.md" :proposal id} (layout/resource tab)) suffix)
        (is (contains? #{nil {:proposal id}} (layout/resource tab)) suffix))
      (is (= (layout/initial)
             (layout/from-url (layout/initial) (str (layout/route (layout/proposal-tab (str (random-uuid)) id)) "!1!x")))))))
