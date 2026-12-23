(ns is.simm.desktop.calculation
  "Recalculate only on explicit request. Do not run untrusted workbook
   calculations on the room heap or give the worker any model credentials."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [is.simm.desktop.office :as office])
  (:import [java.lang ProcessBuilder$Redirect]
           [java.nio.file Files]
           [java.util.concurrent Semaphore TimeUnit]))

(defonce ^:private capacity (Semaphore. 2))

(defn- calculate [bytes request]
  (let [dir (.toFile (Files/createTempDirectory "simmis-sheet-" (make-array java.nio.file.attribute.FileAttribute 0)))
        book (io/file dir "model.xlsx")
        args (io/file dir "inputs.edn")
        result (io/file dir "result.edn")]
    (try
      (with-open [out (io/output-stream book)] (.write out ^bytes bytes))
      (spit args (pr-str request))
      (let [builder (doto (ProcessBuilder. ^java.util.List
                                          [(str (io/file (System/getProperty "java.home") "bin" "java"))
                                           "-Xmx256m" "-XX:TieredStopAtLevel=1" "-XX:ActiveProcessorCount=2"
                                           "-cp" (System/getProperty "java.class.path")
                                           "clojure.main" "-m" "is.simm.desktop.sheet"
                                           (str book) (str args) (str result)])
                      (.redirectError ProcessBuilder$Redirect/DISCARD)
                      (.redirectOutput ProcessBuilder$Redirect/DISCARD))
            _ (.clear (.environment builder))
            worker (.start builder)]
        (try
          (.close (.getOutputStream worker))
          (cond
            (not (.waitFor worker 30 TimeUnit/SECONDS)) {:error :timeout}
            (not (zero? (.exitValue worker))) {:error :calculation-failed}
            :else (edn/read-string (slurp result)))
          (finally
            (when (.isAlive worker)
              (.destroyForcibly worker)
              (.waitFor worker)))))
      (finally (doseq [file [result args book dir]] (io/delete-file file true))))))

(defn analyze [raw {:keys [ranges inputs] :or {ranges [] inputs {}} :as options}]
  (let [ref? #(and (string? %) (<= 1 (count %) 128))]
    (cond
      (not (and (map? options) (every? #{:ranges :inputs} (keys options))
                (vector? ranges) (<= (count ranges) 32) (every? ref? ranges)
                (map? inputs) (<= (count inputs) 64) (every? ref? (keys inputs))
                (every? #(and (number? %) (Double/isFinite (double %))) (vals inputs))))
      {:error :invalid-request}
      (not (.tryAcquire capacity)) {:error :busy}
      :else
      (try
        (calculate (office/validate! "workbook.xlsx" raw)
                   {:ranges (vec (seq ranges)) :inputs (into {} (map (fn [[k v]] [k (double v)])) inputs)})
        (finally (.release capacity))))))
