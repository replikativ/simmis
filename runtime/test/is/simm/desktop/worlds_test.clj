(ns is.simm.desktop.worlds-test
  "What is left of a simulation when its process is killed."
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
