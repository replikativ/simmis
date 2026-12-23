(ns is.simm.shop.company
  "A synthetic decision rehearsal. No publication or live business effects."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.agent.program :as program]
            [dvergr.discourse :as discourse]
            [hasch.core :as hasch]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.speaker :as speaker]
            [dvergr.agent.roster :as roster]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.files :as files]
            [is.simm.shop.experiment :as shop]))

(def fixture (edn/read-string (slurp (io/resource "is/simm/shop/company.edn"))))
(def brief-path "Company/Monday.md")
(def orders-path "Company/Orders.edn")
(def diagnostic-path "Experiments/Shop/diagnose.clj")

(defn templates [quiet?]
  (let [{:keys [name brief options columns history quiet]} fixture]
    {brief-path (str "# " name "\n\n" brief "\n\n" options)
     orders-path (pr-str {:columns columns :rows (if quiet? (into (subvec history 0 4) quiet) history)})
     diagnostic-path (slurp (io/resource "is/simm/shop/diagnose.sci"))}))

(defn diagnosis [text]
  (let [[category question reason & extra] (str/split-lines (str/trim (or text "")))]
    (if (and (#{"demand" "dispatch" "returns" "insufficient"} category)
             (not (str/blank? question)) (not (str/blank? reason)) (empty? extra))
      {:category category :question question :reason reason}
      {:category "insufficient" :reason "The response did not identify a single decision."})))

(defn analyst! [room basis author source entrypoint evidence]
  (let [{:keys [model resources provider]} (shop/author-grant author)
        team (roster/make-agent (roster/make-roster)
               {:id :analyst :tools #{} :sandbox #{}
                :program {:kind :sci :source source
                          :entrypoint entrypoint :args [] :timeout-ms 90000
                          :models #{model} :max-model-calls 1}})
        result @(program/hire-prepared-in!
                 room room team :analyst {:task {:evidence evidence :basis basis :model model}
                                          :resources resources :settlement :discard}
                 nil nil {:allocation allowance/policy
                          :delegation-policy {:tools #{} :sandboxes #{#{}} :providers #{provider}
                                              :program-kinds #{:sci}}})]
    (when-not (= :completed (:run/status result))
      (throw (ex-info "Analyst failed" (select-keys result [:run/error :run/id]))))
    {:text (:run/value result) :run (:run/id result) :basis basis :model model}))

(defn diagnose!
  "Use only the synthetic briefing and order book in the pinned Memory."
  [room db author]
  (let [snap (atom db)
        basis (files/head snap)
        read-file #(or (files/source snap % basis) (throw (ex-info "Missing fixture" {:path %})))
        evidence (str (read-file brief-path) "\n" (read-file orders-path))
        answer (analyst! room basis author (read-file diagnostic-path) 'shop.diagnose/main evidence)]
    (merge (dissoc answer :text) (diagnosis (:text answer)))))

(defn plans [{:keys [orders slots per-shift shift-cost newsletter-orders newsletter-cost]}]
  (vec (for [volume orders shifts (range 3) campaign [false true]]
         {:volume volume :shifts shifts :campaign campaign
          :arrivals (+ volume (if campaign newsletter-orders 0))
          :capacity (+ slots (* shifts per-shift))
          :weekly-cost (+ (* shifts shift-cost) (if campaign newsletter-cost 0))})))

(defn check-paths [{:keys [plans weeks initial]} paths]
  (when-not (and (vector? paths) (= (count plans) (count paths)))
    (throw (ex-info "Incomplete simulation" {})))
  (mapv (fn [{:keys [arrivals capacity] :as plan} path]
          (when-not (and (vector? path) (= weeks (count path)))
            (throw (ex-info "Incomplete weekly series" {})))
          (reduce (fn [waiting row]
                    (let [available (+ waiting arrivals)
                          sent (min capacity available)
                          left (- available sent)]
                      (when-not (= row [sent left])
                        (throw (ex-info "Shipment conservation failed" {:row row})))
                      left))
                  initial path)
          (assoc plan :path path))
        plans paths))

(defn project!
  "Exercise the proposed source in an isolated Run. Independently check
   every weekly transition before returning the scenario table."
  [room {:keys [proposal]}]
  (let [source (get-in proposal [:notes 0 :after])
        _ (when-not (seq source) (throw (ex-info "No candidate" {})))
        {:keys [planning history]} fixture
        task {:plans (plans planning) :weeks (:weeks planning) :initial (nth (peek history) 4)}
        team (roster/make-agent (roster/make-roster)
               {:id :projection :tools #{} :sandbox #{}
                :program {:kind :sci :entrypoint 'shop.rollout/main :args [] :timeout-ms 30000
                          :source (str source "\n" (slurp (io/resource "is/simm/shop/rollout.sci")))}})
        result @(program/hire-in! room room team :projection {:task task :settlement :discard}
                  {:delegation-policy {:providers #{} :tools #{} :sandboxes #{#{}} :program-kinds #{:sci}}})]
    (when-not (and (= :completed (:run/status result)) (= :discarded (:run/settlement-status result)))
      (throw (ex-info "Projection failed" (select-keys result [:run/error :run/id]))))
    {:run (:run/id result) :source source :plans (check-paths task (:run/value result))}))

(defn- checked-study
  "Validate a retained synthetic export before binding it to a demo room.
   Never evaluate source while opening a report."
  [{:keys [company baseline quiet selected builder projection revision balance] :as study}]
  (let [planning (:planning fixture)
        expected (plans planning)
        actual (:plans projection)]
    (when-not (and (= company fixture) (= revision (:basis baseline))
                   (= "dispatch" (:category baseline))
                   (every? uuid? [(:run quiet) (:run baseline) selected builder (:run projection)])
                   (string? (:source projection)) (<= 1 (count (:source projection)) 32768)
                   (number? balance) (<= 0 balance 100000)
                   (= expected (mapv #(dissoc % :path) actual)))
      (throw (ex-info "Unrecognized shop study" {})))
    (check-paths {:initial (nth (peek (:history company)) 4)
                  :weeks (:weeks planning) :plans expected}
                 (mapv :path actual))
    (select-keys study [:company :baseline :quiet :selected :builder :projection :revision :balance :attempts])))

(defn- example [study]
  (let [volume (second (get-in study [:company :planning :orders]))]
    {:weekly-orders volume
     :initial (nth (peek (get-in study [:company :history])) 4)
     :weeks (get-in study [:company :planning :weeks])
     :options (get-in study [:company :options])
     :question (get-in study [:baseline :question])
     :source (get-in study [:projection :source])
     :outcomes (mapv (fn [plan]
                       (assoc (select-keys plan [:shifts :campaign :weekly-cost])
                              :final-waiting (second (peek (:path plan)))))
                     (filter #(= volume (:volume %)) (get-in study [:projection :plans])))}))

(defn write-report!
  "A separate paid step on the pinned synthetic study. Archive a proposed
   Markdown file. The host attaches the exact source and owns all links."
  [room conn study author]
  (checked-study study)
  (when-not (= (:revision study) (files/head conn))
    (throw (ex-info "Study inputs have changed" {:reason :stale})))
  (let [data (example study)
        {:keys [run text] :as answer}
        (analyst! room (:revision study) author (slurp (io/resource "is/simm/shop/explain.sci"))
                  'shop.explain/main (pr-str data))
        _ (when-not (and (string? text) (<= 1 (count text) 4096) (not (str/blank? text)))
            (throw (ex-info "Missing decision note" {})))
        markdown (str "# " (:question data) "\n\n" (str/trim text)
                      "\n\n## Proposed simulator\n\n```clojure\n" (:source data) "\n```\n")
        proposal (draft/propose-note! conn "analyst" {:generation 1} (str run) "team" run markdown)]
    (assoc (dissoc answer :text) :proposal proposal :simulation (get-in study [:projection :run]))))

(defn report-card [study report]
  (let [{:keys [run basis simulation proposal]} report
        {:keys [cut notes]} proposal
        [{:keys [path after]}] notes]
    (when-not (and (uuid? run) (= basis (:revision study) (:basis cut))
                   (= simulation (get-in study [:projection :run]))
                   (= (str run) (:run cut)) (= 1 (count notes))
                   (= path (str "Notes/" run ".md"))
                   (= (:digest cut) (hasch/uuid notes))
                   (string? after) (<= (count after) 32768)
                   (str/starts-with? after (str "# " (get-in study [:baseline :question]) "\n\n"))
                   (str/ends-with? after (str "```clojure\n" (get-in study [:projection :source]) "\n```\n")))
      (throw (ex-info "Report does not match the simulation" {})))
    {:id (:id proposal) :time (:started proposal) :run run :simulation simulation :revision (:revision cut)
     :path path :markdown after :question (get-in study [:baseline :question])
     :answer (first (str/split (subs after (count (str "# " (get-in study [:baseline :question]) "\n\n"))) #"\n\s*\n"))}))

(defn announce!
  "Retryable host delivery into the pilot's own room. Never send imported
   content to members of the viewing room."
  [room {:keys [run question answer]}]
  (let [id (hasch/uuid [::report (:id room) run])]
    (speaker/ensure-post! room
      (assoc (discourse/message :analyst :team (str "**" question "**\n\n" answer) nil
                                 {:role :assistant :object {:kind ::report :id run}})
             :id id :thread-root-id id))
    id))


(defn display-report [{:keys [report announcement] :as study}]
  (cond-> (checked-study study)
    (and report (uuid? announcement))
    (assoc :card (assoc (report-card study report) :message (str announcement)))))

(defn author-demand!
  "Only the training prefix and business brief may reach the author."
  [room db author]
  (let [snapshot (atom db)
        basis (files/head snapshot)
        read! #(files/source snapshot % basis)
        rows (:rows (edn/read-string (read! orders-path)))]
    (analyst! room basis author (slurp (io/resource "is/simm/shop/forecast-author.sci"))
              'shop.forecast-author/main
              (str (read! brief-path) "\nTraining orders: " (pr-str (mapv second (take 5 rows)))))))
