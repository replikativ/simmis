(ns is.simm.desktop.helper-review-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.scripted :refer [fixture with-model tool-call join! proposed texts decide!]]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.library :as lib]
            [dvergr.sandbox :as sandbox]
            [sci.core :as sci]
            [is.simm.desktop.model-turn :as turn]))

(deftest two-writers-in-one-memory
  (fixture
    (fn [open request]
      (open
        (fn [host call]
          (let [folder (str "/memories/" c/memory)
                conn ((:file-conn host) c/memory)
                source "(ns child (:require [clojure.string :as str])) (defn main [p & _] (spit p (if (str/ends-with? p \"Bus.md\") \"bus\" \"lane\")) :written)"
                steps [(str "(do (require '[dvergr.agent :as a] '[dvergr.room :as room] '[simmis.review :as review])
                                (def folder " (pr-str folder) ")
                                (def lane (str folder \"/Lane.md\")) (def bus (str folder \"/Bus.md\"))
                                (def team (a/make-agent (a/roster) {:id :writer :tools #{} :sandbox #{}
                                         :program {:kind :sci :entrypoint 'child/main :timeout-ms 30000 :source " (pr-str source) "}}))
                                (defn start [p] (a/hire! team :writer {:task p :access {folder :fork} :settlement :review}))
                                (def base (review/snapshot folder [\"Bus.md\"]))
                                (def both (review/snapshot folder [\"Bus.md\" \"Lane.md\"]))
                                (def x (start lane)) (def y (start bus))
                                (def rx @(a/result x)) (def ry @(a/result y))
                                (def fx (:run/world rx)) (def fy (:run/world ry))
                                [(:run/status rx) (:run/status ry)])")
                       "(do (def vx (room/review fx)) (def vy (room/review fy))
                            [(a/read-file x lane) (a/read-file y bus)])"
                       "(do (room/merge! (a/room-id) fx (:state vx)) (slurp lane))"
                       "(try (room/merge! (a/room-id) fy (:state vy)) :merged
                           (catch Exception _ [(:tier (room/review fy)) (a/read-file y bus) (slurp lane)]))"
                       "(review/prepare! y folder both [\"Bus.md\"])"
                       "(do (def job (review/prepare! y folder base [\"Bus.md\"]))
                            (def z (:handle job)) (def rz @(a/result z))
                            (def fz (:run/world rz))
                            [(:status job) (= (:source job) (a/run-id y)) (:run/status rz) (:run/value rz)])"
                       "(do (def vz (room/review fz))
                            [(a/read-file z bus) (a/read-file y bus) (slurp lane)])"
                       "(do (room/merge! (a/room-id) fz (:state vz))
                            (room/discard! fy) :settled)"
                       "[(slurp lane) (slurp bus)]"]
                seen (atom [])]
            (with-model (fn [{:keys [step results]}]
                          (reset! seen results)
                          (if-let [code (get steps step)]
                            (tool-call "clojure_eval" {:code code} 0) "Done"))
              (let [id (get-in (call :ask-model request) [:receipt :run])]
                (join! host 150000)
                (let [run (turn/receipt host id)
                      family (get-in (call :model-run {:run id :family true}) [:family :children])
                      proposal (proposed host id)]
                  (is (= :completed (:status run)))
                  (is (= 3 (count family)))
                  (is (= #{[:completed :merged] [:completed :discarded]} (set (map (juxt :status :settlement) family))))
                  (is (= (str "=> " (pr-str [:conflict "bus" "lane"])) (nth @seen 3 nil)))
                  (is (= "=> {:status :conflict, :paths [\"Lane.md\"]}" (nth @seen 4 nil)))
                  (is (= "=> [:started true :completed [\"Bus.md\"]]" (nth @seen 5 nil)))
                  (is (= "=> [\"bus\" \"bus\" \"lane\"]" (nth @seen 6 nil)))
                  (is (= "=> :settled" (nth @seen 7 nil)))
                  (is (nil? (files/source conn "Lane.md" (files/head conn))))
                  (is (= {"Lane.md" "lane" "Bus.md" "bus"} (texts proposal)))
                  (is (nil? (files/source conn "Bus.md" (files/head conn))))
                  (when (= {"Lane.md" "lane" "Bus.md" "bus"} (texts proposal))
                    (is (:receipt (decide! host proposal "accepted")))
                    (is (= ["lane" "bus"] (mapv #(files/source conn % (files/head conn)) ["Lane.md" "Bus.md"])))))))))))))

(deftest preparation-is-all-or-nothing
  (let [ctx (sandbox/create-base-ctx)
        _ (lib/inject! ctx nil)
        plan (sci/eval-string* ctx "simmis.review/plan")
        reserve (sci/eval-string* ctx "simmis.runs/call-reserve")
        base {"A" nil "B" "old"}
        edits {"A" "" "B" "new"}]
    (is (nil? (reserve "no-such-model")))
    (is (= {:status :ready :writes edits} (plan base base edits)))
    (is (= {:status :unchanged} (plan base base {"B" "old"})))
    (is (= {:status :conflict :paths ["A" "B"]} (plan base {"A" "other" "B" nil} edits)))
    (is (thrown? Exception (plan base base {"A" nil})))
    (is (thrown? Exception (plan base base {"C" "extra"})))
    (is (thrown? Exception (plan base {} edits)))
    (is (thrown-with-msg? Exception #"relative paths"
                          ((sci/eval-string* ctx "simmis.review/snapshot") "/memories/id" ["../outside"])))))
