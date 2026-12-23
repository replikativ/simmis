(ns is.simm.desktop.speaker-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.room.resident :as resident]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.speaker :as speaker]))

(deftest explicit-address
  (doseq [text ["@guide" " @Guide: help" "@guide, intake" "@guide research sales"]]
    (is (= :guide (speaker/address text))))
  (doseq [text ["@guided" "@guide.me" "@guide@example.test" "name@guide"
                "Can @guide help?" "@other @guide" "@everyone" ""]]
    (is (= :team (speaker/address text)))))

(def ^:private room (str (random-uuid)))

(defn- with-guide [path f]
  (ledger/with-room path room "Guide"
    (fn [control]
      (let [guide (speaker/open! control)
            balance (r/balance control)]
        (try
          (f guide control)
          (is (= balance (r/balance control)))
          (finally (speaker/close! guide)))))))

(deftest addressed-replies-survive-reopen
  (let [path (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-guide-" (make-array java.nio.file.attribute.FileAttribute 0)))
        parent (d/message :reviewer :guide "@Guide intake name, summary" nil {:role :user})
        retry (d/message :reviewer :guide "@guide research callback delays" nil {:role :user})
        id (atom nil)]
    (try
      (with-guide path
        (fn [guide room]
          (doseq [ignored [(assoc parent :to :team) (assoc parent :from :guide)
                           (assoc parent :content "Hello @guide")]]
            (is (nil? (speaker/respond! guide room ignored))))
          (is (zero? (:position (resident/observe guide))))
          (d/post! room parent)
          (let [reply (speaker/respond! guide room parent)]
            (reset! id (:id reply))
            (is (= [:guide :team (:id parent) (:id parent)]
                   ((juxt :from :to :in-reply-to :thread-root-id) reply)))
            (is (re-find #"confirm contact\." (:content reply)))
            (is (= @id (:id (speaker/respond! guide room parent))))
            (is (= 1 (:position (resident/observe guide)))))
          ;; The post exists even if the first publication of its reply failed.
          (d/post! room retry)
          (with-redefs [d/post! (fn [& _] (throw (ex-info "interrupted" {})))]
            (is (thrown-with-msg? Exception #"interrupted" (speaker/respond! guide room retry))))))
      (with-guide path
        (fn [guide room]
          (is (= @id (:id (speaker/respond! guide room parent))))
          (is (zero? (:position (resident/observe guide))))
          (is (re-find #"Research plan — callback delays" (:content (speaker/respond! guide room retry))))
          (doseq [post [parent retry]]
            (let [thread (d/messages room {:thread-root-id (:id post)})]
              (is (= (:id post) (:id (first thread))))
              (is (= [:reviewer :guide] (mapv :from thread)))
              (is (= [:user :assistant] (mapv :role thread)))))))
      (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))
