(ns is.simm.desktop.screens-test
  "Who sees a shared screen, and what stays of it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.screens :as screens]
            [muschel.fs :as mfs]))

(defn- jpeg [n] (byte-array (map unchecked-byte [0xFF 0xD8 0xFF n])))

(deftest pictures-and-speech-as-files
  (c/with-directory
    (fn [root]
      (let [room (c/id) share {:id (c/id) :room room :who "Åsa Example" :start 1000}
            seen (atom [share]) fs (screens/filesystem root #(deref seen))
            save! (fn [at] (screens/save-picture! root room (:id share) at (jpeg (mod at 100))))
            folder (str "/" (screens/folder-name share))]
        (save! 61001) (save! 2002)
        (screens/add-speech! root room (:id share) 2002 " Now the\ninvoice ")
        (is (= [2002 61001] (screens/pictures root room (:id share))))
        (is (= [folder] (map #(str "/" (:name %)) (mfs/list-dir fs "/"))))
        (is (= 4 (count (mfs/list-dir fs folder))))
        (is (= 1 (last (mfs/read-bytes fs (str folder "/latest.jpg")))))
        (is (str/ends-with? (mfs/read-file fs (str folder "/speech.txt")) "  Now the invoice\n"))
        (testing "nothing else can be read or changed"
          (is (every? nil? [(mfs/read-bytes fs (str folder "/../../x")) (mfs/read-bytes fs folder)
                            (mfs/open-sink fs (str folder "/latest.jpg") false) (mfs/delete fs (str folder "/latest.jpg"))]))
          (is (thrown? Exception (screens/save-picture! root "../x" (:id share) 1 (jpeg 1))))
          (is (thrown? Exception (screens/save-picture! root room (:id share) 1 (.getBytes "<svg/>")))))
        (testing "losing the right takes effect at once"
          (reset! seen nil)
          (is (nil? (mfs/read-bytes fs (str folder "/latest.jpg"))))
          (is (nil? (mfs/list-dir fs "/"))))))))

(deftest a-share-in-its-room
  (c/with-company
    (fn [{:keys [admin open]}]
      (let [ids (atom nil)]
        (open
          (fn [{root :screens :as host}]
            (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim") lee (c/add-person! host admin "Lee")
                  room (c/room! host sam "Launch")
                  share! (fn [actor event data] (ops/share-screen! host room actor event data))
                  card (fn [actor] (some :shared (:chat (ops/invoke! host actor :workspace {:room room}))))
                  ask (fn [actor op args] (ops/invoke! host actor op (merge {:room room} args)))]
              (do! host sam :add-member {:room room :person kim})
              (is (nil? (share! lee :started {})) "only people of the room share into it")
              (let [id (share! kim :started {:sound true})]
                (screens/save-picture! root room id 5000 (jpeg 7))
                (screens/add-speech! root room id 5000 "This total is wrong")
                (testing "the room sees who shares, and only that person sees the pictures"
                  (is (= ["Kim" false nil] ((juxt :who :mine? :end) (card sam))))
                  (is (:mine? (card kim)))
                  (is (= {:times [5000]} (ask kim :screen-pictures {:share id})))
                  (is (= "/9j/Bw==" (:base64 (ask kim :screen-pictures {:share id :at 5000}))))
                  (is (= [:denied :denied] (map #(:error (ask % :screen-pictures {:share id})) [sam lee])))
                  (is (= :busy (:error (ask kim :clear-screen {:share id})))))
                (share! sam :finished {:share id})
                (is (nil? (:end (card sam))) "nobody ends the share of somebody else")
                (dotimes [_ 2] (share! kim :finished {:share id}))
                (testing "what was said is posted once, in the thread of the share"
                  (let [thread (:id (some #(when (:shared %) %) (:chat (ops/invoke! host sam :workspace {:room room}))))
                        said (:chat (ops/invoke! host sam :workspace {:room room :thread thread}))]
                    (is (= 1 (count (filter #(str/includes? (:text %) "This total is wrong") said))))
                    (is (= [1 true] ((juxt :pictures (comp some? :transcript)) (card sam))))))
                (is (= :denied (:error (ask sam :clear-screen {:share id}))))
                (is (:ok (ask kim :clear-screen {:share id})))
                (is (:cleared? (card sam)))
                (is (= {:times []} (ask kim :screen-pictures {:share id}))))
              (reset! ids {:sam sam :room room :open (share! sam :started {})}))))
        (testing "a restart ends what was running"
          (open
            (fn [host]
              (let [{:keys [sam room open]} @ids]
                (is (some? (:end (some #(when (= open (:id (:shared %))) (:shared %))
                                       (:chat (ops/invoke! host sam :workspace {:room room}))))))))))))))
