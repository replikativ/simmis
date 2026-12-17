(ns is.simm.desktop.bootstrap-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.substrate.home-lock :as home-lock]
            [dvergr.substrate.paths :as paths]
            [geschichte.repo :as repo]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.documents.starter-bundle :as starter])
  (:import [java.nio.file Files]))

(defn- with-profile [f]
  (let [root (.toFile (Files/createTempDirectory "simmis-source" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (with-redefs [paths/home (constantly (.getAbsolutePath root))]
      (try
        (f root)
        (finally
          (home-lock/release!)
          (doseq [file (reverse (file-seq root))] (io/delete-file file)))))))

(defn- reason [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest reviewed-source-is-inert-and-preserved
  (with-profile
    (fn [root]
      (let [id (str (random-uuid))
            _ (is (= starter/packaged-digest (bootstrap/prepare!)))
            {:keys [revision initial files] :as seed} (bootstrap/ensure! root id)
            read! #(bootstrap/source root id revision %)
            config (workspace/repository-config (io/file root "room-source" id))
            inert "(throw (ex-info \"do not run me\" {}))"]
        (is (= initial revision))
        (is (= starter/commit (:commit seed)))
        (is (= starter/upstream (:upstream seed)))
        (is (= starter/packaged-digest (:manifest seed)))
        (is (= 33 (count files)))
        (is (= (get-in (starter/read-packaged!) [:files "user.clj" :sha256]) (:sha256 (read! "user.clj"))))
        (is (re-find #"not auto-loaded or executed" (:text (read! "README.md"))))
        (is (= :invalid (reason #(read! "../user.clj"))))
        (is (= seed (bootstrap/ensure! root id)))
        (let [conn (d/connect config)]
          (try
            (repo/write! conn "user.clj" (starter/utf8-bytes inert))
            (repo/remove! conn "code/starter-provenance.edn")
            (repo/remove! conn "README.md")
            (repo/stage-all! conn)
            (repo/commit! conn {:message "Local edits"})
            (repo/write! conn "user.clj" (starter/utf8-bytes "private unstaged changes"))
            (finally (d/release conn))))
        (let [reopened (bootstrap/ensure! root id)]
          (is (= initial (:initial reopened)))
          (is (not= revision (:revision reopened)))
          (is (not-any? #{"README.md" "code/starter-provenance.edn"} (:files reopened)))
          (is (= :stale (reason #(read! "user.clj"))))
          (is (= inert (:text (bootstrap/source root id (:revision reopened) "user.clj"))))
          (let [conn (d/connect config)]
            (try (is (= "private unstaged changes" (starter/decode-utf8 (repo/read conn "user.clj"))))
                 (finally (d/release conn)))))))))

(deftest unknown-and-unattested-stores
  (with-profile
    (fn [root]
      (doseq [id ["" "../bad" nil "team/other"]]
        (is (= :invalid (reason #(bootstrap/ensure! root id)))))
      (is (= :unavailable (reason #(bootstrap/source root "team" "absent" "user.clj"))))
      (is (not (.exists (io/file root "room-source"))))
      (let [config (workspace/repository-config (io/file root "room-source" "team"))]
        (d/create-database config)
        (let [conn (d/connect config)]
          (try (repo/init! conn) (finally (d/release conn))))
        (is (= :unavailable (reason #(bootstrap/ensure! root "team"))))
        (let [conn (d/connect config)]
          (try (is (empty? (repo/files conn))) (finally (d/release conn))))))))

(deftest failed-initialization-does-not-publish-an-empty-room
  (with-profile
    (fn [root]
      (with-redefs [repo/write! (fn [& _] (throw (ex-info "Interrupted import" {:reason :interrupted})))]
        (is (= :interrupted (reason #(bootstrap/ensure! root "studio")))))
      (is (= :unavailable (reason #(bootstrap/source root "studio" "unused" "user.clj"))))
      (is (= starter/packaged-digest (:manifest (bootstrap/ensure! root "studio")))))))
