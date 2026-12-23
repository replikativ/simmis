(ns is.simm.desktop.bootstrap-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [geschichte.repo :as repo]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.files :as files]
            [is.simm.documents.starter-bundle :as starter])
  (:import [java.nio.file Files]))

(defn- profile [f]
  (let [root (.toFile (Files/createTempDirectory "simmis-source" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(defn- reason [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest published-in-native-memory
  (profile
   (fn [root]
     (let [ensure #(bootstrap/ensure! % "team" (bootstrap/prepare!))
           seed (files/with-store root "team" ensure)]
       (is (= starter/commit (:commit seed)))
       (files/with-store root "team"
         (fn [conn]
           (let [initial (:revision seed)
                 read! #(bootstrap/source conn seed initial %)
                 current #(-> (files/document conn {:path %}) :text)]
             (is (= initial (files/head conn)))
             (is (= :stale (reason #(bootstrap/ensure! conn "team" (assoc (bootstrap/prepare!) :digest "other")))))
             (is (= (:text (read! "user.clj")) (current "user.clj")))
             (is (seq (current "LICENSE")))
             (is (= initial (:revision (files/knowledge conn {:path "AGENTS.md"}))))
             (is (= :invalid (reason #(read! "../user.clj"))))
             (is (= :stale (reason #(bootstrap/source conn seed "old" "user.clj"))))
             (is (= :unavailable (reason #(bootstrap/ensure! conn "other" nil))))
             (files/save! conn "owner" {:command (str (random-uuid)) :basis initial :path "user.clj"
                                        :text "(throw (Exception.))"})
             (repo/write! conn "user.clj" (starter/utf8-bytes "private"))
             (is (= seed (ensure conn)))
             (is (= "(throw (Exception.))" (current "user.clj")))
             (is (= "private" (starter/decode-utf8 (repo/read conn "user.clj"))))
             (is (not= (current "user.clj") (:text (read! "user.clj")))))))))))

(deftest interrupted-install-and-existing-project
  (profile
   (fn [root]
     (files/with-store root "studio"
       (fn [conn]
         (is (= :stale (reason #(bootstrap/ensure! conn "studio" {:commit "other"}))))
         (let [prepare repo/prepare-files]
           (with-redefs [repo/prepare-files (fn [& args] (apply prepare args) (throw (ex-info "Stop" {:reason :interrupted})))]
             (is (= :interrupted (reason #(bootstrap/ensure! conn "studio" nil))))))
         (is (= "empty" (files/head conn)))
         (is (= starter/packaged-digest (:manifest (bootstrap/ensure! conn "studio" nil))))))
     (files/with-store root "team"
       (fn [conn]
         (files/save! conn "owner" {:command (str (random-uuid)) :basis "empty" :path "Notes.md" :text "Original"})
         (is (nil? (bootstrap/ensure! conn "team" nil)))
         (is (= ["Notes.md"] (mapv :path (:files (files/tree conn))))))))))
