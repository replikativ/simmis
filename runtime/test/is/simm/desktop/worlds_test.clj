(ns is.simm.desktop.worlds-test
  "What is left of a simulation when its process is killed, and what somebody
   tried in it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.worlds :as worlds])
  (:import [java.util.concurrent TimeUnit]))

(def ^:private rules
  "Everybody who did something, and a crowd that comes and goes by chance."
  "(defn init [_] {:log [] :crowd {}})
   (defn step [state inputs {:keys [tick random]}]
     (let [state (reduce (fn [s {:keys [i by]}] (update s :log conj [by i])) state inputs)
           k [:guest (long (* 50 (random :who)))]]
       (update state :crowd (fn [c] (if (c k) (dissoc c k) (assoc c k (random [:mood (count c)])))))))
   (defn view [state] state)")

(defn- within [ms f]
  (loop [n (quot ms 20)] (or (f) (when (pos? n) (Thread/sleep 20) (recur (dec n))))))

(defn- done-by [frame person]
  (keep (fn [[who i]] (when (= who person) i)) (get-in frame [:state :log])))

(defn -main
  "Somebody does one thing after another. Prints what was confirmed, and with
   which state, until this process is killed."
  [folder person]
  (let [service (worlds/service folder) confirmed (atom 0)]
    (worlds/join! service :town rules person {:name person :actor person}
                  (fn [_ {:keys [seen tick state]}]
                    (let [n (get seen person 0)]
                      (when (> n @confirmed)
                        (reset! confirmed n)
                        (println (pr-str {:n n :tick tick :state (hash state)}))
                        (flush)))))
    (doseq [n (iterate inc 1)]
      (while (not (worlds/act! service :town person {:op :input :value {:i n} :n n})) (Thread/sleep 5))
      (Thread/sleep 7))))

(defn- killed
  "The last thing that was confirmed to a person before their process died."
  [folder person after-ms]
  (let [process (-> (ProcessBuilder. ^java.util.List
                     [(str (System/getProperty "java.home") "/bin/java") "-Xmx512m" "-Xss4m" "-cp" (System/getProperty "java.class.path")
                      "clojure.main" "-m" "is.simm.desktop.worlds-test" (str folder) person])
                    (.redirectErrorStream true) .start)]
    (try
      (with-open [lines (io/reader (.getInputStream process))]
        (let [confirmed (fn [line] (when (some-> line (.startsWith "{:n ")) (try (edn/read-string line) (catch Exception _ nil))))
              all (line-seq lines)
              begun (first (keep confirmed all))]
          (future (Thread/sleep (long after-ms)) (.destroyForcibly process))
          (last (cons begun (keep confirmed (rest all))))))
      (finally (.destroyForcibly process) (.waitFor process 10 TimeUnit/SECONDS)))))

(defn crash!
  "Kill one process after another that go on with the same simulation, and look
   at what is left, in another folder."
  [root rounds]
  (let [folder (io/file root "before")
        people (mapv #(str "person-" %) (range rounds))
        confirmed (into {} (for [p people] [p (killed folder p (rand-int 1500))]))
        moved (io/file root "after")
        _ (.renameTo folder moved)
        service (worlds/service (str moved))
        frame (atom nil)]
    (try
      (worlds/join! service :town rules "reader" {:name "Reader" :actor "reader"} (fn [_ f] (reset! frame f)))
      (is (within 10000 #(:state @frame)))
      (doseq [[person {:keys [n]}] confirmed :let [done (done-by @frame person)]]
        (is (pos? n))
        (is (<= n (count done)) "everything that was confirmed is there")
        (is (= (range 1 (inc (count done))) done) "in order and once"))
      (testing "and the way there leads through the same states"
        (let [{:keys [tick state]} (get confirmed (peek people))]
          (worlds/act! service :town "reader" {:op :look :value tick})
          (is (within 5000 #(= tick (:tick @frame))))
          (is (= state (hash (:state @frame))))))
      confirmed
      (finally (worlds/close! service)))))

(deftest a-killed-server-loses-nothing-that-was-confirmed
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "simmis-crash-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (crash! root 1)
         (finally (run! #(io/delete-file % true) (reverse (file-seq root)))))))

(def ^:private shop
  "Customers come by chance. More tills serve more of them. After half a
   minute streets are built, which are large and a part of their own on the disk."
  "(defn init [_] {:queue {} :served 0 :tills 1})
   (defn step [state inputs {:keys [tick random]}]
     (let [state (reduce (fn [s {:keys [tills]}] (if tills (assoc s :tills tills) (/ 1 0))) state inputs)
           state (if (= tick 300) (assoc state :streets (vec (range 3000))) state)
           state (if (< (random :come) 0.2) (assoc-in state [:queue tick] true) state)]
       (if (zero? (mod tick 10))
         (let [next (take (:tills state) (sort (keys (:queue state))))]
           (-> state (update :queue (fn [q] (apply dissoc q next))) (update :served + (count next))))
         state)))
   (defn view [{:keys [queue served tills]}] {:tills tills :metrics {\"Waiting\" (count queue) :served served}})")

(defn- frame-of [service key text id]
  (let [frame (atom nil)]
    (worlds/join! service key text "reader" {:name "Reader" :actor "reader"} (fn [_ f] (reset! frame f)))
    (is (within 5000 #(:state @frame)))
    (when id
      (worlds/act! service key "reader" {:op :show :value id})
      (is (within 5000 #(and (= id (:branch @frame)) (:state @frame)))))
    frame))

(deftest what-somebody-tries-is-kept-as-a-copy
  (doseq [watched? [false true]]
    (testing (if watched? "while people watch" "while nobody watches")
      (let [service (worlds/service nil) key [(random-uuid) :shop]
            frame (when watched? (frame-of service key shop nil))
            attempt! #(worlds/try! service key shop (merge {:title "Third till" :name "mira" :actor "m1" :seconds 90
                                                            :inputs [{:at 0 :value {:tills 3}}]} %))]
        (try
          (let [{:keys [id with without from] :as made} (attempt! {:start? true})]
            (is (= [1 0.0 90.0] [id from (:seconds made)]))
            (is (= [0.0 90.0] ((juxt (comp :second first) (comp :second peek)) with)))
            (is (= (first with) (first without)) "both begin alike")
            (is (< (get (peek with) "Waiting") (get (peek without) "Waiting")))
            (is (= with (:with (attempt! {:start? true}))) "and once more the same happens")
            (testing "people can go on in it"
              (let [frame (or frame (frame-of service key shop nil))]
                (is (within 5000 #(= 3 (count (:branches @frame)))))
                (is (= {:id 1 :name "Third till" :by "mira" :from {:branch 0 :tick 0}} (dissoc (second (:branches @frame)) :tick :metrics)))
                (is (= 1 (:tills (:state @frame))) "nobody was moved, and nothing changed for them")
                (worlds/act! service key "reader" {:op :show :value 1})
                (is (within 5000 #(= [1 3] ((juxt :branch (comp :tills :state)) @frame))))
                (is (<= 900 (:tick @frame) 990)))))
          (testing "and so can an agent"
            (let [{:keys [id with from]} (attempt! {:copy 1 :title "Two again" :inputs [{:at 5 :value {:tills 2}}]})]
              (is (= 3 id))
              (is (<= 90.0 from))
              (is (= 0.0 (:second (first with))))))
          (testing "what fails is told, and not kept"
            (is (re-find #"zero" (get-in (attempt! {:inputs [{:at 1 :value {}}]}) [:failure :message])))
            (is (thrown-with-msg? Exception #"no copy 9" (attempt! {:copy 9})))
            (is (= 4 (:id (attempt! {})))))
          (finally (worlds/close! service)))))))

(deftest a-copy-goes-on-exactly-like-the-one-that-was-tried
  (let [service (worlds/service nil) key [(random-uuid) :town]
        attempt! #(worlds/try! service key rules (merge {:title "Try" :name "mira" :start? true} %))]
    (try
      (let [states (atom {})
            ;; Past a saved state, where the order of a map could change.
            _ (attempt! {:seconds 61 :inputs [{:at 1 :value {:i 1}} {:at 60.5 :value {:i 2}}]})
            frame (frame-of service key rules 1)]
        (is (= [1 2] (done-by @frame "mira")))
        (is (within 5000 #(do (swap! states assoc (:tick @frame) (:state @frame)) (> (count @states) 5))))
        (attempt! {:seconds 63 :inputs [{:at 1 :value {:i 1}} {:at 60.5 :value {:i 2}}]})
        (worlds/act! service key "reader" {:op :show :value 2})
        (is (within 5000 #(and (= 2 (:branch @frame)) (>= (:tick @frame) 630))))
        (let [longer (:state @frame) tick (:tick @frame)]
          (worlds/act! service key "reader" {:op :show :value 1})
          (is (within 9000 #(and (= 1 (:branch @frame)) (>= (:last @frame) tick))))
          (worlds/act! service key "reader" {:op :look :value tick})
          (is (within 5000 #(= [1 tick] ((juxt :branch :tick) @frame))))
          (is (= longer (:state @frame)))))
      (finally (worlds/close! service)))))

(def ^:private diary
  "Something that becomes large and then stays as it is."
  "(defn init [_] {:pages [] :idle 0})
   (defn step [state inputs {:keys [tick]}]
     (cond-> state
       (<= tick 400) (update :pages conj [tick \"A page of the diary\"])
       (and (vector? inputs) (empty? inputs)) (update :idle inc)))
   (defn view [state] {:pages (count (:pages state)) :metrics {:idle (:idle state)}})")

(defn- in-a-folder [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "simmis-worlds-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f (str root)) (finally (run! #(io/delete-file % true) (reverse (file-seq root)))))))

(deftest what-was-tried-can-be-opened-again
  (in-a-folder
   (fn [folder]
     (let [key [(random-uuid) :diary] service (worlds/service folder)
           {:keys [without]} (worlds/try! service key diary {:title "Later" :name "mira" :start? true :seconds 61 :inputs []})]
       (is (= 610 (:idle (peek without))) "a tick without inputs gets an empty vector, as when it is watched")
       (worlds/close! service)
       (let [service (worlds/service folder) frame (frame-of service key diary 1)]
         (is (= [nil 400] [(:failure @frame) (:pages (:state @frame))]))
         (worlds/close! service))))))

(deftest a-simulation-goes-on-after-its-saved-state
  (in-a-folder
   (fn [folder]
     (let [key [(random-uuid) :diary]
           service (worlds/service folder)
           world (#'worlds/open-world service key diary)
           original (reduce (fn [b _] (#'worlds/tick-branch world b)) (get-in world [:branches 0]) (range 601))]
       (is (nil? (:failure original)))
       (#'worlds/close-world! (assoc-in world [:branches 0] original))
       (let [service (worlds/service folder) frame (frame-of service key diary nil)]
         (is (= [nil 400] [(:failure @frame) (:pages (:state @frame))]))
         (is (<= 601 (:tick @frame)))
         (worlds/close! service))))))

(deftest nothing-is-lost-while-a-branch-is-put-away
  (let [service (worlds/service nil) key [(random-uuid) :town]
        act! (fn [act] (worlds/act! service key "reader" act))
        settle! @#'worlds/settle! during (promise)]
    (try
      (worlds/try! service key rules {:title "Try" :name "mira" :start? true :seconds 1 :inputs []})
      (let [frame (frame-of service key rules 1)]
        (with-redefs [worlds/settle! (fn [b]
                                       (when-not (realized? during)
                                         (act! {:op :show :value 1})
                                         (deliver during (act! {:op :input :value {:i 1} :n 1})))
                                       (settle! b))]
          (act! {:op :show :value 0})
          (is (false? (deref during 5000 nil)) "come again")
          (is (within 5000 #(act! {:op :input :value {:i 1} :n 1})))
          (is (within 5000 #(and (= 1 (:branch @frame)) (= [1] (done-by @frame "Reader")))))))
      (finally (worlds/close! service)))))
