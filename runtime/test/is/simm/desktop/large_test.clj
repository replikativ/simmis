(ns is.simm.desktop.large-test
  "Files that a Memory keeps beside its history."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.io.binary :as binary]
            [geschichte.lfs.store :as store]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.operations :as ops])
  (:import [java.io ByteArrayInputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def memory "7c1b7c06-6b8f-4f3e-9d55-0d4b1b1f0a02")
(defn- id [] (str (random-uuid)))
(defn- why [f] (try (f) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest a-large-file-is-beside-the-history
  (let [root (.toFile (Files/createTempDirectory "simmis-large-" (make-array FileAttribute 0)))
        video (byte-array 3000000 (byte 9))
        put! (fn [conn path raw & [cmd]]
               (let [file (large/put! conn (ByteArrayInputStream. raw) (alength ^bytes raw))]
                 (files/save! conn "owner" (with-meta (merge {:command (id) :basis (files/head conn) :path path} cmd) {::files/large file}))
                 file))
        arrange! (fn [conn kind more] (why #(:receipt (arrange/write! conn "owner" (merge {:op :arrange-files :kind kind :command (id) :basis (files/head conn)} more)))))
        read-all (fn [conn oid] (some-> (large/store conn false) (store/open-stream oid) .readAllBytes alength))]
    (try
      (files/with-stores root {}
        (fn [lookup]
          (let [conn (lookup memory)]
            (is (nil? (large/store conn false)) "without large files there is no second store")
            (files/save! conn "owner" {:command (id) :basis "empty" :path "Notes.md" :text "See [the call](Calls/Team%20a.webm)"})
            (let [{:keys [oid size]} (put! conn "Calls/Team a.webm" video)
                  uploaded (files/head conn)
                  shown #(files/document conn {:path %})]
              (is (= [3000000 3000000] [size (read-all conn oid)]))
              (testing "an exact range or a bounded whole file"
                (let [read! #(files/large-bytes conn {:path "Calls/Team a.webm" :revision uploaded :offset %1 :length %2})]
                  (is (java.util.Arrays/equals ^bytes video ^bytes (read! 0 nil)))
                  (is (= [9 9] (vec (read! (- size 2) 2))))
                  (is (= :invalid (why #(read! -1 1))))
                  (is (= :invalid (why #(read! 1 Long/MAX_VALUE))))
                  (with-redefs [binary/max-bytes 2]
                    (is (= :limit (why #(read! 0 nil))))
                    (is (= [9 9] (vec (read! 1 2))))))
                (is (= :missing (why #(files/large-bytes conn {:path "Notes.md" :revision uploaded :offset 0})))))
              (testing "readers see its size, and get no bytes with the text"
                (is (= {:path "Calls/Team a.webm" :revision uploaded :binary true :size 3000000 :large {:oid oid :size 3000000}}
                       (shown "Calls/Team a.webm")))
                (is (= {:path "Calls/Team a.webm" :revision uploaded :large {:oid oid :size 3000000}}
                       (files/download (atom @conn) {:path "Calls/Team a.webm"})))
                (is (= [["Calls/Team a.webm" 3000000]]
                       (map (juxt :path :size) (:files (files/listing conn (files/tree conn) {:folder "Calls"}))))))
              (testing "Git clients are told"
                (is (= "/Calls/Team[[:space:]]a.webm filter=lfs diff=lfs merge=lfs -text\n" (:text (shown ".gitattributes")))))
              (testing "a second one, after which the first can still be undone"
                (put! conn "Data.csv" (.getBytes "a,b\n1,2\n"))
                (is (= 8 (:size (shown "Data.csv"))) "also one that would be text")
                (is (nil? (:text (shown "Data.csv"))))
                (is (= 2 (count (str/split-lines (:text (shown ".gitattributes"))))))
                (is (map? (arrange! conn "undo" {:revision uploaded})))
                (is (= :missing (why #(shown "Calls/Team a.webm"))))
                (is (map? (arrange! conn "restore" {:revision uploaded :path "Calls/Team a.webm"}))))
              (testing "other attributes are never lost"
                (is (= [3000000] (keep #(when (= "Calls/Team a.webm" (:path %)) (:size %)) (:files (files/browse conn {})))) "also in the overview")
                (let [text (:text (shown ".gitattributes"))
                      save! (fn [raw] (files/save! conn "owner" {:command (id) :basis (files/head conn) :path ".gitattributes"
                                                                 :base64 (.encodeToString (java.util.Base64/getEncoder) raw)}))]
                  (save! (byte-array [0 1 2]))
                  (is (= :attributes (why #(put! conn "More.webm" (byte-array 9)))))
                  (save! (.getBytes ^String text))
                  (is (map? (arrange! conn "delete" {:files [{:path ".gitattributes"} {:path "Data.csv"}]})))
                  (is (map? (arrange! conn "undo" {:revision (files/head conn)})))
                  (is (= text (:text (shown ".gitattributes"))))))
              (testing "a path that has an ordinary file again has no rule"
                (let [rule? #(str/includes? (:text (shown ".gitattributes")) "/Data.csv ") large (files/head conn)]
                  (is (rule?))
                  (files/save! conn "owner" {:command (id) :basis large :path "Data.csv" :text "a,b\n"})
                  (is (not (rule?)))
                  (is (map? (arrange! conn "undo" {:revision (files/head conn)})))
                  (is (= [true 8] [(rule?) (:size (shown "Data.csv"))]))))
              (testing "nor does one that is gone"
                (put! conn "Brief.webm" (byte-array 7))
                (is (str/includes? (:text (shown ".gitattributes")) "/Brief.webm "))
                (is (map? (arrange! conn "undo" {:revision (files/head conn)})))
                (is (not (str/includes? (:text (shown ".gitattributes")) "/Brief.webm "))))
              (testing "a pointer is no text to save"
                (is (= :invalid (why #(files/save! conn "owner" {:command (id) :basis (files/head conn) :path "Pointer.txt"
                                                                 :text (String. (large/pointer-bytes {:oid oid :size size}))})))))
              (testing "nor can the attributes themselves be large"
                (is (= :attributes (why #(put! conn ".gitattributes" video)))))
              (testing "moved, with the links to it"
                (is (map? (arrange! conn "move" {:files [{:path "Calls" :destination "Meetings"}]})))
                (is (= oid (get-in (shown "Meetings/Team a.webm") [:large :oid])))
                (is (str/includes? (:text (shown "Notes.md")) "Meetings/Team%20a.webm"))
                (is (str/includes? (:text (shown ".gitattributes")) "/Meetings/Team[[:space:]]a.webm ")))
              (testing "what cannot be saved"
                (is (= :limit (why #(put! conn "Budget.xlsx" video))) "Office files are read")
                (is (= :invalid (why #(large/put! conn (ByteArrayInputStream. (byte-array 5)) 6))))
                (is (= :space (with-redefs [large/room? (constantly false)] (why #(large/put! conn (ByteArrayInputStream. (byte-array 5)) 5)))))
                (is (= :limit (why #(large/room! conn (* 3 1024 1024 1024)))))
                (is (= :missing (why #(files/save! conn "owner" (with-meta {:command (id) :basis (files/head conn) :path "No.webm"}
                                                                  {::files/large {:oid (apply str (repeat 64 "0")) :size 5}}))))))
              (testing "a proposal reads the same store"
                (branches/with-service lookup []
                  (fn [service]
                    (let [proposal (branches/propose! service memory "owner"
                                                      {:id (random-uuid) :branch "x" :title "Another" :message "Another" :author "o"
                                                       :files {"Copy.webm" (large/pointer-bytes {:oid oid :size size})} :from {:revision (files/head conn)}})]
                      (is (= {:large {:oid oid :size size}}
                             (files/contents conn (branches/file service memory (:id proposal) {:path "Copy.webm" :side "after"}))))))))
              (testing "hiding a pointer also hides its earlier revisions"
                (put! conn "Hidden.webm" (byte-array [1 2]))
                (let [sample {:path "Hidden.webm" :revision (files/head conn) :offset 1 :length 1}]
                  (is (= [2] (vec (files/large-bytes conn sample))))
                  (is (map? (arrange! conn "hide" {:files [{:path "Hidden.webm"}]})))
                  (is (= :missing (why #(files/large-bytes conn sample))))))
              (testing "erased, and not taken again"
                (store/erase! (large/store conn false) oid)
                (is (= :missing (why #(files/large-bytes conn {:path "Calls/Team a.webm" :revision uploaded :offset 0}))))
                (is (= :erased (get-in (shown "Meetings/Team a.webm") [:large :state])))
                (is (= :erased (why #(put! conn "Again.webm" video)))))))))
      (files/with-stores root {}
        (fn [lookup]
          (is (= 8 (get-in (files/document (lookup memory) {:path "Data.csv"}) [:large :size])))
          (is (nil? (get-in (files/document (lookup memory) {:path "Data.csv"}) [:large :state])) "after a restart")))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(deftest nothing-new-begins-when-the-disk-is-full
  (c/with-company {:prepare c/team}
    (fn [{:keys [sam room agent open]}]
      (open
       (fn [host]
         (let [mine (c/native host sam room) left (atom 0)
               write (fn [] {:command (id) :path "Plan.md" :text "Plan" :basis (:revision (c/call! host sam :files mine))})]
           (is (< 0 (large/left (:organization host))))
           (is (every? (ops/catalog) contract/always-ops))
           (with-redefs [large/left (fn [_] @left)]
             (testing "no messages, files, rooms or Runs"
               (doseq [[op args] {:post {:room room :text "Hello"} :save-file (merge mine (write)) :create-room {:title "Two"}
                                  :ask-model {:room room :agent agent :route "rehearsal" :text "Go on"}}]
                 (is (= :space (c/refused host sam op args)) op)))
             (testing "but people read, and can make room"
               (is (seq (c/directory host sam)))
               (is (:receipt (c/do! host sam :set-programs {:room room :programs []}))))
             (testing "and it goes on by itself once there is room"
               (reset! left large/least-spare)
               (is (:receipt (c/do! host sam :post {:room room :text "Hello"})))))))))))
