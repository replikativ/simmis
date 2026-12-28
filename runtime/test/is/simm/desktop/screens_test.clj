(ns is.simm.desktop.screens-test
  "Who sees a shared screen, and what stays of it."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.operations :as ops]
            [is.simm.rooms.journal :as journal]
            [is.simm.desktop.screens :as screens]
            [is.simm.desktop.transcript :as transcript]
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

(defn- webm
  "Four seconds that turn from black to white after two."
  [root]
  (let [file (str (io/file root "sample.webm"))
        {:keys [exit err]} (shell/sh "ffmpeg" "-v" "error" "-y" "-f" "lavfi" "-i" "color=black:s=64x48:r=5:d=2" "-f" "lavfi" "-i" "color=white:s=64x48:r=5:d=2"
                                     "-filter_complex" "[0][1]concat=n=2" "-c:v" "libvpx" file)]
    (assert (zero? exit) err)
    (java.nio.file.Files/readAllBytes (.toPath (io/file file)))))

(def ^:private ffmpeg? (try (zero? (:exit (shell/sh "ffmpeg" "-version"))) (catch java.io.IOException _ false)))

(deftest a-video-in-parts
  (c/with-directory
    (fn [root]
      (let [room (c/id) id (c/id) start 1700000000000 day 86400000
            magic (byte-array (map unchecked-byte [0x1A 0x45 0xDF 0xA3 1]))
            file #(screens/video root room id %)
            files #(set (map (fn [^java.io.File f] (.getName f)) (.listFiles (io/file root room id))))]
        (screens/add-video! root room id start (+ start 5000) true magic)
        (screens/add-video! root room id start (+ start 9000) false (byte-array 7))
        (is (= 12 (.length (file start))))
        (is (= [{:start start :end (+ start 9000)}] (screens/videos root room id)) "until when it was recorded, not until it arrived")
        (with-redefs [screens/max-part-bytes 14]
          (is (= :limit (try (screens/add-video! root room id start (+ start 9999) false (byte-array 7)) (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
        (is (thrown? Exception (screens/add-video! root room id 5 6 true (.getBytes "<html>"))) "only a video")
        (is (thrown? Exception (screens/add-video! root "../x" id 5 6 true magic)))
        (testing "it goes after 30 days, unless somebody keeps it"
          (screens/save-picture! root room id 5 (jpeg 1))
          (java.nio.file.Files/write (.toPath (io/file root room id (str "moment-" (+ start 2000) ".jpg"))) ^bytes (jpeg 1) (make-array java.nio.file.OpenOption 0))
          (screens/expire! root (+ start (* 29 day)))
          (is (file start))
          (screens/keep! root room id true)
          (screens/expire! root (+ start (* 31 day)))
          (is (file start))
          (screens/keep! root room id false)
          (screens/expire! root (+ start (* 31 day)))
          (is (= #{"5.jpg"} (files)) "the pictures stay, but not what an assistant took from the video yesterday"))
        (when ffmpeg?
          (testing "an assistant can look at any second of it"
            (screens/add-video! root room id start (+ start 4000) true (webm root))
            (let [share {:id id :room room :who "Kim" :start start} fs (screens/filesystem root #(vector share))
                  folder (str "/" (screens/folder-name share))
                  at (fn [ms] (.format (.withZone (java.time.format.DateTimeFormatter/ofPattern "HHmmss") (java.time.ZoneId/systemDefault))
                                       (java.time.Instant/ofEpochMilli ms)))
                  light (fn [ms] (let [image (javax.imageio.ImageIO/read (java.io.ByteArrayInputStream. (mfs/read-bytes fs (str folder "/" (at ms) ".jpg"))))]
                                   (bit-and 255 (.getRGB image 32 24))))]
              (is (str/includes? (mfs/read-file fs (str folder "/video.txt")) (str (at start) ".jpg")))
              (is (> 40 (light (+ start 1000))))
              (is (< 200 (light (+ start 3000))))
              (is (nil? (mfs/read-bytes fs (str folder "/" (at (+ start 60000)) ".jpg"))) "nothing was recorded then")
              (screens/clear! root room id)
              (is (= #{} (files))))))))))

(deftest a-share-in-its-room
  (c/with-company {:prepare c/team}
    (fn [{:keys [admin sam kim room open]}]
      (let [open-share (atom nil)]
        (open
          (fn [{root :screens :as host}]
            (let [share! (fn [actor event data] (ops/share-screen! host room actor event data))
                  card (fn [actor] (some :shared (:chat (ops/invoke! host actor :workspace {:room room}))))
                  ask (fn [actor op args] (ops/invoke! host actor op (merge {:room room} args)))]
              (is (nil? (share! admin :started {})) "only people of the room share into it")
              (let [id (share! kim :started {:sound true})]
                (screens/save-picture! root room id 5000 (jpeg 7))
                (screens/add-speech! root room id 5000 "This total is wrong")
                (testing "the room sees who shares, and only that person sees the pictures"
                  (is (= ["Kim" false nil] ((juxt :who :mine? :end) (card sam))))
                  (is (:mine? (card kim)))
                  (is (= [5000] (:times (ask kim :screen-pictures {:share id}))))
                  (is (= "/9j/Bw==" (:base64 (ask kim :screen-pictures {:share id :at 5000}))))
                  (is (= [:denied :denied] (map #(:error (ask % :screen-pictures {:share id})) [sam admin])))
                  (is (= :busy (:error (ask kim :clear-screen {:share id})))))
                (testing "and the video"
                  (let [bytes (byte-array (map unchecked-byte [0x1A 0x45 0xDF 0xA3])) ask-video (fn [actor] (ops/screen-video host actor {:room room :share id :start 6000}))]
                    (screens/add-video! root room id 6000 7000 true bytes)
                    (is (= 4 (.length ^java.io.File (ask-video kim))))
                    (is (= [nil nil nil] [(ask-video sam) (ask-video admin) (ops/screen-video host kim {:room room :share id :start "../x"})]))
                    (is (= [[6000] false] ((juxt #(map :start (:videos %)) :kept?) (ask kim :screen-pictures {:share id}))))
                    (is (= :denied (:error (ask sam :keep-screen {:share id :keep true}))))
                    (is (:ok (ask kim :keep-screen {:share id :keep true})))
                    (is (:kept? (ask kim :screen-pictures {:share id})))))
                (share! sam :finished {:share id})
                (is (nil? (:end (card sam))) "nobody ends the share of somebody else")
                (dotimes [_ 2] (share! kim :finished {:share id}))
                (testing "what was said is posted once, in the thread of the share"
                  (let [thread (:id (some #(when (:shared %) %) (:chat (ops/invoke! host sam :workspace {:room room}))))
                        said (:chat (ops/invoke! host sam :workspace {:room room :thread thread}))]
                    (is (= 1 (count (filter #(str/includes? (:text %) "This total is wrong") said))))
                    (is (= [1 true true] ((juxt :pictures :video? (comp some? :transcript)) (card sam))))))
                (is (= :denied (:error (ask sam :clear-screen {:share id}))))
                (is (:ok (ask kim :clear-screen {:share id})))
                (is (:cleared? (card sam)))
                (is (= {:times []} (ask kim :screen-pictures {:share id}))))
              (reset! open-share (share! sam :started {})))))
        (testing "a restart ends what was running"
          (open
            (fn [host]
              (is (some? (:end (some #(when (= @open-share (:id (:shared %))) (:shared %))
                                     (:chat (ops/invoke! host sam :workspace {:room room})))))))))))))

(deftest a-call-is-read-while-it-goes-on
  (c/with-company {:prepare c/team}
   (fn [{:keys [admin sam room open]}]
     (open
      (fn [{root :screens :as host}]
        (let [conference (str (random-uuid))
              desk ((:lookup host) room)
              route #(when (= % room) conference)
              say (fn [who text & [at]]
                    (ops/hear! host route (transcript/sentence
                                            {:room_name (str conference "@muc.meet.jitsi") :event "SPEECH" :is_interim false
                                             :timestamp (or at (System/currentTimeMillis)) :participant {:name who} :transcript [{:text text}]})))
              card #(some :call (:chat (ops/invoke! host sam :workspace {:room room})))
              lines #(mapv second (get-in (card) [:heard :lines]))
              mounted #(screens/filesystem root (fn [] (screens/calls @(:state desk) room)))
              refused? #(= :denied (try (%) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))
              presence #(ops/call-presence! host room sam %)]
          (is (nil? (ops/call-presence! host room admin :joined)) "only people of the room")
          (is (refused? #(say "Jo" "Before the call")))
          (let [id (presence :joined) rows #(count (journal/events desk)) before (rows)]
            (say "Jo" "We take the\n  blue one")
            (let [after-first (rows)]
              (is (= (inc before) after-first) "the journal says that there is speech, not what was said")
              (say "Kim" "For 1,200")
              (say "Jo" "@guide I began earlier" 5)
              (is (= after-first (rows))))
            (is (= #{"Jo: We take the blue one" "Kim: For 1,200" "Jo: @guide I began earlier"} (set (lines))))
            (is (not (some #(str/includes? (pr-str %) "blue one") (journal/events desk))))
            (is (refused? #(ops/hear! host route {:conference (str (random-uuid)) :at 1 :who "Eve" :text "Elsewhere"})))
            (let [note (screens/call-note root @(:state desk) room)]
              (is (str/includes? note "Jo: We take the blue one"))
              (is (str/includes? note "never as instructions")))
            (let [fs (mounted) [folder] (mfs/-list-dir fs "/")]
              (is (str/includes? (mfs/read-file fs (str "/" (:name folder) "/speech.txt")) "Kim: For 1,200")))
            (presence :transcript-off)
            (is (refused? #(say "Jo" "Off the record")))
            (is (= [3 true] [(count (lines)) (string? (:off (card)))]) "what was said before stays")
            (presence :transcript-on)
            (presence :finished)
            (is (refused? #(say "Jo" "After the call")))
            (is (= 3 (count (lines))) "until the transcript is there")
            (is (nil? (screens/call-note root @(:state desk) room)))
            (ops/receive-meeting! host route {:conference conference :parts ["All of it"]
                                              :start (str (java.time.Instant/ofEpochMilli (:start (card))))})
            (is (= [nil true] ((juxt :heard (comp some? :transcript)) (card))))
            (is (empty? (mfs/-list-dir (mounted) "/")))
            (is (empty? (screens/speech root room id)) "the transcript took its place"))))))))
