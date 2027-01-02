(ns is.simm.desktop.memory-mount-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as dh]
            [dvergr.agent.workspace :as ws]
            [dvergr.discourse :as d]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.substrate.geschichte :as gs]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.memory-mount :as mount]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.rooms :as rooms]
            [muschel.fs :as fs]))

(defn- save [conn path text]
  (files/save! conn "author" {:command (c/id) :basis (files/head conn) :path path :text text}))

(def sid (memory-fs/system-id c/memory))

(defn- filesystem [room]
  (gs/filesystem (gs/workspace-by-id! (:ctx room) sid)))

(defn- with-child [parent f]
  (let [child (d/fork-room parent {:isolation :ctx :plan :empty})]
    (try (f child)
         (finally (when-not (d/settlement child) (d/discard child))))))

(deftest forks-carry-files-and-never-into-the-memory
  (c/with-rooms {}
    (fn [{:keys [open]}]
      (open
       (fn [{:keys [control file-conn] :as host}]
         (let [memory (file-conn c/memory)
               w (ws/open! control :author)
               held (ws/room-of w)
               authority {:bounds {[c/memory :main] {:rights #{:read :propose}}} :memories []}]
           (try
             (save memory "A.md" "base")
             (is (not (systems/has? (:ctx held) sid)))
             (memory-fs/attach! control host [c/memory])
             (is (memory-fs/registered? control c/memory))
             (is (not (systems/has? (:ctx control) sid)))
             (memory-fs/reach! control w [c/memory])
             (is (= "base" (fs/read-file (filesystem held) "/A.md")))
             (with-child held
               (fn [run]
                 (fs/write-string! (filesystem run) "/A.md" "written in a Run" false)
                 (is (= "base" (fs/read-file (filesystem held) "/A.md")))
                 (d/merge-room held run)
                 (is (= :merged (:op (d/settlement run))))))
             (let [change (first (:changes (memory-fs/review-input w file-conn authority)))]
               (is (= {"A.md" "written in a Run"}
                      (update-vals (memory-fs/written change (:basis change)) files/decode))))
             (is (= "base" (:text (files/document memory {:path "A.md"}))))
             (with-child held
               (fn [run]
                 (is (= "written in a Run" (fs/read-file (filesystem run) "/A.md")))))
             (testing "a concurrent change of a different file survives catch-up"
               (save memory "Other.md" "human")
               (memory-fs/catch-up! w file-conn #{c/memory})
               (is (= "human" (fs/read-file (filesystem held) "/Other.md")))
               (is (= ["A.md"] (get-in (memory-fs/status w file-conn #{c/memory})
                                        [:memories c/memory :unadopted]))))
             (testing "an overlapping edit stays behind for review"
               (save memory "A.md" "overlapping edit")
               (memory-fs/catch-up! w file-conn #{c/memory})
               (is (true? (get-in (memory-fs/status w file-conn #{c/memory})
                                  [:memories c/memory :behind?])))
               (is (= "written in a Run" (fs/read-file (filesystem held) "/A.md"))))
             (is (thrown? clojure.lang.ExceptionInfo (d/merge-room control held)))
             (is (= "overlapping edit" (:text (files/document memory {:path "A.md"}))))
             (finally (ws/discard! w))))))
      (open
       (fn [{:keys [control]}]
         (is (not (memory-fs/registered? control c/memory)))
         (is (not (systems/has? (:ctx control) sid))))))))

(deftest reject-dirty-origin-and-missing-binding
  (c/with-rooms {}
    (fn [{:keys [open]}]
      (open
       (fn [{:keys [control file-conn] :as host}]
         (let [memory (file-conn c/memory)
               w (ws/open! control :author)]
           (try
             (is (thrown? clojure.lang.ExceptionInfo (memory-fs/reach! control w [c/memory])))
             (is (thrown? clojure.lang.ExceptionInfo
                          (memory-fs/attach! control (assoc host :file-conn (constantly (file-conn c/other-memory)))
                                             [c/memory])))
             (repo/write! memory "Other.md" (.getBytes "not part of this Run" "UTF-8"))
             (doseq [staged? [false true]]
               (when staged? (repo/stage! memory ["Other.md"]))
               (is (thrown? clojure.lang.ExceptionInfo (memory-fs/attach! control host [c/memory])))
               (is (not (memory-fs/registered? control c/memory))))
             (finally (ws/discard! w)))))))))

(deftest withdrawal-closes-a-cached-mount
  (c/with-rooms {:rooms [c/room c/other-room]}
    (fn [{:keys [open owner]}]
      (open
       (fn [{:keys [control file-conn] :as host}]
         (let [other (file-conn c/other-memory)
               link! #(c/do! host owner :link-memory
                             (merge {:destination c/room :memory c/other-memory} %))
               w (ws/open! control :author)]
           (try
             (save other "Page.md" "shared")
             (link! {:mode "attach" :permission "read"})
             (memory-fs/attach! control host [c/other-memory])
             (memory-fs/reach! control w [c/other-memory])
             (let [world (:ctx (ws/room-of w))
                   cached (gs/filesystem (gs/workspace-by-id! world (memory-fs/system-id c/other-memory)))]
               (is (= "shared" (fs/read-file cached "/Page.md")))
               (is (thrown? clojure.lang.ExceptionInfo (fs/write-string! cached "/Page.md" "overwrite" false)))
               (testing "a read-only mount remains pinned after a human edit"
                 (save other "Page.md" "new")
                 (let [rights {:bounds {[c/other-memory :main] {:rights #{:read}}}}]
                   (memory-fs/catch-up! w file-conn (memory-fs/writable rights)))
                 (is (= "shared" (fs/read-file cached "/Page.md")))
                 (is (true? (get-in (memory-fs/status w file-conn #{c/other-memory})
                                    [:memories c/other-memory :behind?])))
                 (let [fresh (ws/open! control :reader)]
                   (try
                     (memory-fs/reach! control fresh [c/other-memory])
                     (is (= "new" (gs/read-workspace!
                                    (gs/workspace-by-id! (:ctx (ws/room-of fresh))
                                                         (memory-fs/system-id c/other-memory))
                                    #(files/source % "Page.md" (files/head %)))))
                     (finally (ws/discard! fresh)))))
               (link! {:mode "detach"})
               (is (thrown? clojure.lang.ExceptionInfo (fs/read-file cached "/Page.md")))
               (is (thrown? clojure.lang.ExceptionInfo
                            (memory-fs/attach! control (assoc host :file-conn (fn [_] (is false)))
                                               [c/other-memory]))))
             (finally (ws/discard! w)))))))))

(deftest shutdown-keeps-borrowed-memories-until-unloaded
  (c/with-rooms {}
    (fn [{:keys [root organization]}]
      ;; A stuck close, a live writer and a pending lease each require
      ;; another join. Earlier stages and native releases must run just once.
      (let [events (atom [])
            owners (atom {})
            first-at? (fn [stage]
                        (let [[before] (swap-vals! events conj stage)]
                          (not (some #{stage} before))))
            close d/close-room! drain lifecycle/drain! unload systems/unload!
            handle gs/handle release dh/release]
        (with-redefs [d/close-room! (fn [room & [opts]]
                                     (if (first-at? :close) {:status :stuck} (close room (or opts {}))))
                      lifecycle/drain! (fn [ids timeout]
                                         (if (first-at? :drain) {:ledger :live-writers} (drain ids timeout)))
                      systems/unload! (fn [w]
                                        (when (first-at? :unload)
                                          (throw (ex-info "Pending unload" {:type ::systems/pending-unload})))
                                        (unload w))
                      gs/handle (fn [id conn]
                                  (when-not (= sid id) (swap! owners assoc :scratch conn))
                                  (handle id conn))
                      dh/release (fn [conn & args]
                                   (doseq [[key held] @owners :when (identical? held conn)]
                                     (swap! events conj key))
                                   (apply release conn args))]
          (files/with-stores root
            (fn [lookup]
              (let [host {:file-conn lookup :fence (Object.) :organization organization}]
                (rooms/with-registry root host
                  (fn [room _ ready!]
                    (memory-fs/attach! room host [c/memory])
                    (swap! owners assoc :memory (lookup c/memory) :ledger (:conn (:store room)))
                    (ready! room))
                  (fn [{:keys [open!]}]
                    (open! {:id c/room :title "Shutdown"})))))))
        (is (= [:close :close :drain :drain :unload :unload :scratch :ledger :memory] @events))))))

(deftest a-hold-preserves-the-directory-but-never-a-withdrawn-grant
  (c/with-rooms {:rooms [c/room c/other-room]}
    (fn [{:keys [organization owner]}]
      (let [person (parse-uuid owner)
            room (parse-uuid c/room)
            memory (parse-uuid c/other-memory)
            descriptor {:id :test :incarnation room}
            authorize (#'mount/authorizer :test room (random-uuid) "scratch" organization)
            access #(authorize @organization descriptor (mount/system-id memory) memory %)
            change! #(org/change! organization person (merge {:command (random-uuid) :room room :memory memory} %))
            hold (random-uuid)
            builds (atom 0)
            state (atom {})
            root (atom (Object.))
            host {:organization organization :existing-memory (constantly root)}
            prepared #(hash-map :db @organization :roots {memory @root} :state state
                                :assignment [nil nil nil] :catalog :prepared)
            catalog #(:catalog (#'ops/current-inputs host :agent % {:state state}))
            view org/view]
        (change! {:op :attach :level :propose})
        (with-redefs [org/view (fn [db actor] (swap! builds inc) (view db actor))]
          (let [proof (access :write) inputs (prepared)]
            (is (some? proof))
            (credit/hold! organization {:id hold :person person :room room :most 100})
            (is (= proof (access :write)))
            (credit/settle! organization hold 10)
            (is (= proof (access :write)))
            (is (= 1 @builds))
            (is (= :prepared (catalog inputs)))
            (reset! root (Object.))
            (is (nil? (catalog inputs))))
          (testing "even updates outside the organization command log invalidate grants"
            (let [inputs (prepared) grant (#'org/attachment @organization room memory)]
              (dh/transact organization [[:db/add (:db/id grant) :grant/permission :read]])
              (is (nil? (catalog inputs)))
              (is (nil? (access :write)))
              (is (some? (access :read)))
              (is (= 2 @builds))))
          (testing "a different tracking policy cannot certify later reads"
            (dh/transact organization {:tx-data [] :tx-options {:track-dependencies
                                                               {::org/view {:namespaces #{"room"}}}}})
            (is (some? (access :read)))
            (dh/transact organization [[:db/add [:party/id person] :simmis.party/status :suspended]])
            (is (nil? (access :read)))
            (is (= 4 @builds)))
          (testing "two missing tokens do not match"
            (dh/transact organization {:tx-data [] :tx-options {:track-dependencies {::org/view nil}}})
            (is (nil? (access :read)))
            (dh/transact organization [[:db/add [:party/id person] :simmis.party/status :active]])
            (is (some? (access :read)))
            (is (= 6 @builds))))))))
