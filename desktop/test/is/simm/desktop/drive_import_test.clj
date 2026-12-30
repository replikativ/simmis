(ns is.simm.desktop.drive-import-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.drive-import :as drive]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.file-sources :as sources]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.git-exchange :as git]
            [is.simm.desktop.google-read :as google]
            [jsonista.core :as json])
  (:import [java.nio.file Files]
           [java.io ByteArrayOutputStream]
           [org.apache.poi.xwpf.usermodel XWPFDocument]))

(defn- file-row [id]
  {:id id :name "../Marketing/notes.txt" :mimeType "text/plain" :size "3"
   :version "1" :parents ["rootId"] :trashed false :capabilities {:canDownload true :canCopy true}})

(defn- local [f]
  (let [root (.toFile (Files/createTempDirectory "drive-test" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest selecting-a-drive-is-explicit-and-paginated
  (let [seen (atom [])
        fetch (fn [path params _]
                (swap! seen conj [path params])
                (json/write-value-as-bytes
                  (case path
                    "/drive/v3/files/root" {:id "rootId" :name "Home" :trashed false :mimeType "application/vnd.google-apps.folder"}
                    "/drive/v3/files" (if (:pageToken params)
                                        {:files [(assoc (file-row "b") :mimeType "application/vnd.google-apps.shortcut")
                                                 (assoc (file-row "c") :size "90000000")
                                                 (assoc (file-row "d") :capabilities {:canDownload false})
                                                 (assoc (file-row "e") :mimeType "application/vnd.google-apps.document")
                                                 (assoc (file-row "f") :name "heavy.xlsx" :size "5000000")]}
                                        {:files [(file-row "a") (file-row "a2")] :nextPageToken "page2"}))))
        plan (drive/plan fetch {:my-drive true})
        batch (first (:batches plan))]
    (is (= 3 (:files plan)))
    (is (= 3 (count (set (map :path batch)))))
    (is (every? #(re-matches #"Drive/[^/]+" (:path %)) batch))
    (is (str/ends-with? (:path (last batch)) ".docx"))
    (is (= [:shortcut :too-large :restricted :too-large] (map :skipped (:skipped plan))))
    (is (= 3 (count @seen)))
    (is (= "page2" (:pageToken (second (last @seen)))))
    (is (thrown? Exception (drive/plan fetch {})))
    (is (thrown? Exception (drive/plan fetch {:my-drive false})))
    (is (thrown? Exception (drive/plan fetch {:my-drive true :files ["a"]})))
    (is (thrown? Exception (drive/plan fetch {:files ["../file"]})))
    (is (thrown? Exception (drive/plan (fn [p q n] (if (= p "/drive/v3/files")
                                                    (json/write-value-as-bytes {:files [] :incompleteSearch true})
                                                    (fetch p q n))) {:my-drive true})))
    (let [preview (fn [mib]
                    (with-redefs [git/max-pack (git/pack-limit mib)]
                      (drive/plan
                        (fn [path _ _] (json/write-value-as-bytes
                                         (assoc (file-row (last (str/split path #"/"))) :size "16777216")))
                        {:files ["a" "b" "c" "d"]})))
          small (preview "64")
          default (preview nil)]
      (is (= [3 1] (map count (:batches small))))
      (is (= [4] (map count (:batches default))))
      (is (not= (:revision small) (:revision default)))
      (is (= 4 (count (:skipped (preview "1"))))))))

(deftest a-shared-drive-stages-a-validated-office-export
  (local
    (fn [root]
      (let [selection {:shared-drive "team"}
            doc (assoc (file-row "doc") :name "Plan" :driveId "team" :parents ["team"]
                       :mimeType "application/vnd.google-apps.document")
            export (with-open [word (XWPFDocument.) out (ByteArrayOutputStream.)]
                     (.setText (.createRun (.createParagraph word)) "Team plan")
                     (.write word out)
                     (.toByteArray out))
            fetch (fn [path params _]
                    (if (= path "/drive/v3/files/doc/export")
                      (do (is (= "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                                 (:mimeType params)))
                          export)
                      (json/write-value-as-bytes
                        (case path
                          "/drive/v3/files/team" {:id "team" :driveId "team" :name "Team" :trashed false
                                                  :mimeType "application/vnd.google-apps.folder"}
                          "/drive/v3/files/doc" doc
                          "/drive/v3/files" (do (is (= ["drive" "team" true]
                                                       ((juxt :corpora :driveId :includeItemsFromAllDrives) params)))
                                                {:files [doc]})))))
            plan (drive/plan fetch selection)
            path (:path (ffirst (:batches plan)))
            dest (io/file root "stage")]
        (is (= 1 (:staged (drive/stage! fetch selection (:revision plan) 0 dest))))
        (is (str/ends-with? path ".docx"))
        (is (= "Team plan" (-> (office/preview path (Files/readAllBytes (.toPath (io/file dest path))))
                               :rows first :text)))))))

(deftest independent-imports-can-be-versioned-in-a-memory
  (local
    (fn [root]
      (let [selection {:files ["a"]}
            version (atom 1)
            fetch (fn [_ params _]
                    (if (:alt params) (.getBytes (if (= 1 @version) "one" "two") "UTF-8")
                        (json/write-value-as-bytes (assoc (file-row "a") :version (str @version)))))
            plan (drive/plan fetch selection)
            path (:path (ffirst (:batches plan)))
            first-copy (io/file root "first")
            second-copy (io/file root "second")]
        (is (= 1 (:staged (drive/stage! fetch selection (:revision plan) 0 first-copy))))
        (is (= "one" (slurp (io/file first-copy path))))
        (is (thrown? Exception (drive/stage! fetch selection (:revision plan) 0 first-copy)))
        (is (thrown? Exception (drive/stage! (fn [p q n] (when (:alt q) (swap! version inc)) (fetch p q n))
                                              selection (:revision plan) 0 second-copy)))
        (is (not (.exists second-copy)))
        (is (thrown? Exception (drive/stage! fetch selection (:revision plan) 0 second-copy)))
        (drive/stage! fetch selection (:revision (drive/plan fetch selection)) 0 second-copy)
        (files/with-store (io/file root "memory") (str (random-uuid))
          (fn [conn]
            (let [publish (fn [dir]
                            (files/save! conn "Ada" {:command (str (random-uuid)) :basis (files/head conn)
                                                     :path path :text (slurp (io/file dir path))})
                            (files/head conn))
                  first-head (publish first-copy)
                  second-head (publish second-copy)]
              (is (not= first-head second-head))
              (is (= "one" (files/source conn path first-head)))
              (is (= "two" (files/source conn path second-head))))))))))

(deftest a-connected-batch-is-bounded-and-rechecked
  (let [downloads (atom []) changed? (atom false) live? (atom true)
        scan (with-redefs [google/fixed-reader
                           (fn [origin pattern token!]
                             (fn [path params _]
                               (let [id (last (str/split path #"/"))
                                     token (token!)]
                                 (is (= "https://www.googleapis.com" origin))
                                 (is (re-matches pattern path))
                                 (is (= "fixture" token))
                                 (if (:alt params)
                                   (do (swap! downloads conj id) (.getBytes "one" "UTF-8"))
                                   (json/write-value-as-bytes
                                    (cond-> (file-row id)
                                      (= id "big") (assoc :size (str files/max-bytes))
                                      (and @changed? (= id "b") (seq @downloads)) (assoc :version "2")))))))]
               (:import! (drive/transport "fixture" #(deref live?))))
        selection {:files ["a" "b" "big"]}
        {:keys [batches read!]} (scan selection)]
    (is (= [["a" "b"] ["big"]] (mapv #(mapv :id %) batches)))
    (is (empty? @downloads))
    (is (thrown? Exception (read! 2)))
    (is (= 2 (count (read! 0))))
    (is (= ["a" "b"] @downloads))
    (reset! downloads [])
    (reset! changed? true)
    (is (thrown? Exception (read! 0)))
    (reset! live? false)
    (is (thrown? Exception (scan selection)))
    (is (not (drive/accepts? {:folders ["a/b"]})))
    (is (not (drive/accepts? {:my-drive true :folders ["team"]})))))

(deftest private-mirrors-can-recover-from-a-long-gap
  (let [busy? (atom false)
        starts (atom 0)
        fetch (fn [path {:keys [pageToken driveId]} _]
                (json/write-value-as-bytes
                  (case path
                    "/drive/v3/files/a" (assoc (file-row "a") :driveId "shared")
                    "/drive/v3/changes/startPageToken"
                    (do (swap! starts inc) {:startPageToken "fresh"})
                    "/drive/v3/changes"
                    (do (assert (= "shared" driveId))
                        (if (and (= "fresh" pageToken) (not @busy?))
                          {:changes [] :newStartPageToken "next"}
                          {:changes [{:fileId "elsewhere"}] :nextPageToken (str pageToken "x")})))))
        scan #(drive/mirror fetch {:files ["a"]} {:drive "shared" :token "old"})
        plan (scan)]
    (is (= 1 @starts))
    (is (= ["a"] (mapv :id (:rows plan))))
    (is (= {:drive "shared" :token "next"} ((:finish! plan))))
    ;; Never jump a gap that opened while staging the files.
    (reset! busy? true)
    (is (thrown? Exception ((:finish! plan))))
    (is (= 1 @starts))))

(deftest labels-do-not-own-private-history
  (let [connection {:person (str (random-uuid)) :provider :google :address "ada@example.invalid"}
        config {:label "Plans" :connection connection :selection {:folders ["team"]}}
        host {:account-offers [(assoc connection :permission :drive-read :accepts-mirror? drive/accepts?)]
              :external-accounts {:current (constantly {:revision "connected"})}}
        id (fn [config]
             (let [service (sources/service host [config] :accepts-mirror? (constantly {}) nil)]
               (:id (first ((:settings service) (:person connection))))))]
    (is (seq (id config)))
    (is (= (id config) (id (assoc config :label "Next quarter"))))
    (is (not= (id config) (id (assoc config :selection {:folders ["other"]}))))))
