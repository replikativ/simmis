(ns is.simm.desktop.workspace-google-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.drive-import :as drive]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.room-calendar :as calendar]
            [is.simm.desktop.google-calendar :as google-calendar]
            [is.simm.desktop.server-test :as server]
            [jsonista.core :as json])
  (:import [java.lang ProcessBuilder$Redirect]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-provider [provider exercise]
  (let [process (.start (doto (ProcessBuilder. ["node" "test/workspace/fixtures.mjs" provider])
                          (.redirectError ProcessBuilder$Redirect/INHERIT)))
        root (.toFile (Files/createTempDirectory "workspace" (make-array FileAttribute 0)))]
    (try
      (with-open [in (io/reader (.getInputStream process))
                  out (io/writer (.getOutputStream process))]
        (let [read! #(let [line (deref (future (.readLine in)) 20000 nil)]
                       ;; Closing the reader waits on the blocked readLine.
                       (when-not line
                         (.destroyForcibly process)
                         (throw (ex-info "Fixture failed to respond" {:provider provider})))
                       line)
              {:keys [port token calendar]} (json/read-value (read!) json/keyword-keys-object-mapper)
              file (io/file root "fixture")
              fixed @#'google/fixed-reader
              advance! (fn []
                         (.write out "update\n")
                         (.flush out)
                         (is (= "updated" (read!))))]
          (spit file token)
          (let [fetch (with-redefs [google/fixed-reader (fn [_ pattern token!]
                                                          (fixed (str "http://127.0.0.1:" port) pattern token!))]
                        (google/reader (str file)))]
            (exercise fetch advance! calendar root))))
      (finally
        (.destroyForcibly process)
        (.waitFor process)
        (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest team-calendar-follows-changes
  (with-provider "calendar"
    (fn [fetch advance! id _]
      (let [selection {:calendar id :titles? true :room-calls? true}
            room (str (random-uuid))
            day "2026-04-02"
            now (:from (period/coordinates {:date day}))
            refresh #(google-calendar/observe fetch selection now)
            snapshot (atom (refresh))]
        (#'server/with-server
          (fn [post port]
            (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  home (:id (first (:directory (post "/observe" token {}))))
                  created (post "/command" token {:op :create-room :title "Operations" :command room})
                  view #(:schedule (post "/command" token {:op :calendar :room room :date day}))
                  first-view (view)
                  [busy meeting] (:events first-view)]
              (is (= room (get-in created [:receipt :id])))
              (let [other (post "/command" token {:op :calendar :room home :date day})]
                (is (= day (:date other)))
                (is (not (contains? other :schedule))))
              (is (= ["Busy" false true] ((juxt :title :room-call? :all-day?) busy)))
              (is (= ["Planning" true] ((juxt :title :room-call?) meeting)))
              (is (not (re-find #"Private appointment|@group.calendar" (pr-str first-view))))
              (let [{:keys [exit err]} (shell/sh "node" "test/workspace/calendar.cjs" (str port) day room)]
                (is (zero? exit) err))
              (advance!)
              (reset! snapshot (refresh))
              (let [events (:events (view))]
                (is (= ["Rescheduled"] (mapv :title events)))
                (is (= (:id meeting) (:id (first events))))
                (is (< (:from meeting) (:from (first events))))
                (is (false? (:room-call? (first events)))))))
          {:room-events (fn [requested interval]
                          (when (= room requested) (calendar/project @snapshot interval now)))})))))

(deftest nested-drive-folder-import
  (with-provider "drive"
    (fn [fetch advance! _ root]
      (let [selection {:folders ["team"]}
            preview #(drive/plan fetch selection)
            plan (preview)
            {:keys [folders path]} (ffirst (:batches plan))
            stage! #(drive/stage! fetch selection (:revision %1) 0 (io/file root %2))]
        (is (= ["Operations" "Plans"] (mapv :name folders)))
        (is (= [:restricted] (mapv :skipped (:skipped plan))))
        (is (= 1 (:staged (stage! plan "first"))))
        (advance!)
        (is (thrown? clojure.lang.ExceptionInfo (stage! plan "next")))
        (is (not (.exists (io/file root "next"))))
        (is (= 1 (:staged (stage! (preview) "next"))))
        (files/with-store (io/file root "memory") (str (random-uuid))
          (fn [conn]
            (let [publish (fn [dir]
                            (files/save! conn "Ada" {:command (str (random-uuid)) :basis (files/head conn)
                                                     :path path :text (slurp (io/file root dir path))})
                            (files/head conn))
                  one (publish "first")
                  two (publish "next")]
              (is (= "one" (files/source conn path one)))
              (is (= "two" (files/source conn path two))))))))))
