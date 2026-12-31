(ns is.simm.desktop.helper-review-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.scripted :refer [with-model tool-call join! proposed texts]]
            [datahike.api :as d]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.library :as lib]
            [dvergr.sandbox :as sandbox]
            [sci.core :as sci]
            [is.simm.desktop.model-turn :as turn]))

(defn- published [conn]
  (let [revision (files/head conn)]
    (mapv #(files/source conn % revision) ["Lane.md" "Bus.md" "Signal.md"])))

(defn- propose-with-two-writers! [host call request]
  (let [folder (str "/memories/" c/memory)
        conn ((:file-conn host) c/memory)
        origin (files/head conn)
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
                   (catch Exception _ [:refused (a/read-file y bus) (slurp lane)]))"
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
        seen (atom [])
        first-merge (promise)
        saved (promise)]
    (with-model (fn [{:keys [step results]}]
                  (reset! seen results)
                  ;; The first sibling landed. Advance main before the second can settle.
                  (when (= 3 step)
                    (deliver first-merge true)
                    (when-not (deref saved 60000 nil)
                      (throw (ex-info "Timed out waiting for the human edit" {}))))
                  (if-let [code (get steps step)]
                    (tool-call "clojure_eval" {:code code} 0) "Done"))
      (let [id (get-in (call :ask-model request) [:receipt :run])]
        (try
          (is (deref first-merge 60000 nil))
          (is (:receipt (call :save-file {:command (c/id) :memory c/memory :generation 1
                                         :basis (files/head conn) :path "Signal.md" :text "human"})))
          (finally (deliver saved true)))
        (join! host 150000)
        (let [run (turn/receipt host id)
              family (get-in (call :model-run {:run id :family true}) [:family :children])
              proposal (proposed host id)]
          (is (= :completed (:status run)))
          (is (nil? (:review-unavailable run)))
          (is (= {[:completed :merged] 2 [:completed :discarded] 1}
                 (frequencies (map (juxt :status :settlement) family))))
          (is (= (str "=> " (pr-str [:refused "bus" "lane"])) (nth @seen 3 nil)))
          (is (= "=> {:status :conflict, :paths [\"Lane.md\"]}" (nth @seen 4 nil)))
          (is (= "=> [:started true :completed [\"Bus.md\"]]" (nth @seen 5 nil)))
          (is (= "=> [\"bus\" \"bus\" \"lane\"]" (nth @seen 6 nil)))
          (is (= "=> :settled" (nth @seen 7 nil)))
          (is (= [id] (:runs proposal)))
          (is (= (if (= origin "empty") (files/head conn) origin) (:base proposal)))
          (is (= [nil nil "human"] (published conn)))
          (is (= {"Lane.md" "lane" "Bus.md" "bus"} (texts proposal)))
          proposal)))))

(defn- interrupt-after-publication! [conn call command]
  ;; The reviewed commit reached the Memory, but the proposal has not
  ;; recorded the decision yet. Let the real writer complete before stopping.
  (let [advance! d/fast-forward!]
    (with-redefs [d/fast-forward!
                  (fn [target & args]
                    (let [result (apply advance! target args)]
                      (when (identical? target conn)
                        (throw (ex-info "Interrupted after publication" {:reason :interrupted})))
                      result))]
      (is (= :interrupted (:error (call :decide-proposal command)))))))

(defn- review-and-reopen! [seeded?]
  (c/with-rooms {:peers ["Reader"]}
    (fn [{:keys [open owner] [peer] :peers}]
      (let [saved (atom nil)
            agent (c/id)
            request {:command (c/id) :agent agent :route "rehearsal" :text "Check draft"}]
        (open
          (fn [host]
            (let [call (c/as host owner)
                  conn ((:file-conn host) c/memory)
                  _ (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                    :persona "reviewer" :policy "manual"})))
                  _ (when seeded?
                      (is (:receipt (call :save-file {:command (c/id) :memory c/memory :generation 1
                                                      :basis (files/head conn) :path "Signal.md" :text "initial"}))))
                  proposal (propose-with-two-writers! host call request)
                  command {:command (c/id) :memory c/memory :proposal (:id proposal)
                           :tip (:tip proposal) :decision "accepted"}]
              (is (= :denied (:error (c/proposal host peer (:id proposal)))))
              (is (= :denied (:error (c/decide! host peer proposal "accepted"))))
              (let [stale (assoc command :command (c/id) :tip (apply str (repeat 40 "0")))]
                (is (= :stale (:error (call :decide-proposal stale)))))
              (is (= [nil nil "human"] (published conn)))
              (interrupt-after-publication! conn call command)
              (is (= ["lane" "bus" "human"] (published conn)))
              (reset! saved [command (files/head conn)]))))
        (open
          (fn [host]
            (let [call (c/as host owner)
                  [command revision] @saved
                  conn ((:file-conn host) c/memory)
                  receipt (:receipt (call :decide-proposal command))]
              (is (= revision (:revision receipt)))
              (is (= receipt (:receipt (call :decide-proposal command))))
              (is (= :accepted (:status (c/proposal host (:owner host) (:proposal command)))))
              (is (= revision (files/head conn)))
              (is (= ["lane" "bus" "human"] (published conn))))))))))

(deftest two-writers-in-one-memory
  (doseq [seeded? [false true]]
    (testing (if seeded? "existing Memory revision" "first human save")
      (review-and-reopen! seeded?))))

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
