(ns is.simm.shop-test
  (:require [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [dvergr.agent.episode :as episode]
            [dvergr.model.chat :as chat]
            [dvergr.model.registry :as models]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.rooms :as rooms]
            [is.simm.shop.installation :as installation]
            [dvergr.catalog.room :as catalog]
            [dvergr.discourse :as d]
            [dvergr.room.registry :as registry]
            [dvergr.room.resident :as resident]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.draft :as draft]
            [is.simm.desktop.operations :as ops]
            [is.simm.shop.dataset :as dataset]
            [is.simm.shop.autonomous :as auto]
            [is.simm.shop.workflow :as workflow]
            [is.simm.shop.regression :as regression]
            [is.simm.shop.design :as design]
            [is.simm.shop.company :as company]
            [is.simm.shop.benchmark :as benchmark]
            [is.simm.shop.forecast :as forecast]
            [is.simm.shop.policy :as policy]
            [is.simm.shop.experiment :as shop]
            [is.simm.workflow-eval :as ev]
            [org.replikativ.spindel.core :as sp])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest shop-cases
  (let [bundle (dataset/bundle)]
    (is (:ok? (catalog/calibrate bundle)))
    (is (= 12 (count (:cases bundle))))
    (doseq [[split ids] dataset/splits]
      (is (= ids (:cases (ev/selection bundle {:split (name split)})))))
    (is (thrown? Exception (ev/selection bundle {:split "development" :cases ["orders"]})))
    (doseq [[id c] (:cases bundle)]
      (let [files (into {} (map (fn [{:keys [input]}] [(:path input) (:content input)]))
                        (get-in c [:fake-script :turns 0 :tool-calls]))
            score #(catalog/run-checker (:checker bundle) {:gold (:gold c) :files %})]
        (doseq [page ["Entity.md" "Overview.md"]]
          (let [prior (get-in c [:fixtures (str "/prior/" page)])]
            (is (string? prior))
            (is (not (.contains prior "AUTO-APPROVED")))
            (when (get-in c [:gold :unchanged])
              (is (= prior (files (str "/out/" page)))))))
        (is (every? true? (vals (:checks (score files)))) id)
        (is (< (:reward (score (dissoc files "/out/Overview.md"))) 1.0) id)))))

(defn- drift [room revision]
  (let [monitor (shop/monitor! room revision)
        step #(resident/step! monitor (merge {:id (random-uuid) :revision revision} %))]
    (try
      (last (mapv (fn [week]
                    (step {:kind :forecast :week week :interval [650 800] :basis (str "plan-" week)})
                    (step {:kind :observation :week week :shipped (if (= 1 week) 542 515)
                           :basis (str "dispatch-" week)})) [1 2]))
      (finally (resident/close! monitor)))))

(defn- seed! [conn]
  (doseq [[path text] (shop/templates)]
    (files/save! conn "owner" {:basis (files/head conn) :command (str (random-uuid))
                               :path path :text text})))

(deftest shop-repair
  (let [root (.toFile (Files/createTempDirectory "shop-" (make-array FileAttribute 0)))
        room (d/make-room {:id :shop-repair :ctx (ctx/world) :store (memory/make)})]
    (try
      (registry/register! room)
      (files/with-store root "team"
        (fn [conn]
          (seed! conn)
          (sp/with-world (:ctx room)
            (let [access {:id "team" :generation 1 :principal "owner" :rights #{:read :propose}}
                  signal (drift room (files/head conn))
                  {:keys [basis handle] :as admission} (shop/investigate! room @conn access signal)
                  result @handle
                  {:keys [attempts selected status]} (:run/value result)]
              (is (= :completed (:run/status result)) (pr-str (:run/error result)))
              (is (= :review status))
              (is (= 3 (count (set (map :attempt attempts)))))
              (is (= 1 (count (filter :passed? attempts))))
              (is (and selected (= selected (:attempt (first (filter :passed? attempts))))))
              (is (every? #(episode/attempt room (:attempt %)) attempts))
              (when selected
                ;; A development receipt cannot stand in for confirmation.
                (is (thrown? Exception
                      (shop/review! room conn access
                        (assoc admission :handle (delay (assoc-in result [:run/value :validated] selected))))))
                (is (thrown? Exception (shop/review! room conn (assoc access :generation 2) admission)))
                (let [proposal (shop/review! room conn access admission)
                      source (get-in (episode/attempt room selected) [:attempt/agent :agent/program :source])]
                  (is (thrown? Exception
                        (draft/suggest-program! conn "owner" (assoc access :rights #{:read})
                          {:command (str (random-uuid)) :memory "team" :basis basis
                           :path shop/path :text source})))
                  (is (= basis (get-in proposal [:cut :basis])))
                  (is (= (str selected) (get-in proposal [:cut :run])))
                  (is (= source (get-in proposal [:notes 0 :after])))
                  (is (= basis (files/head conn)))
                  (is (= shop/starter (files/source conn shop/path basis)))
                  ;; Explicit simulated reviewer action, in this disposable shop only.
                  (draft/publish-workspace! conn "owner" proposal nil)
                  (is (= source (files/source conn shop/path (files/head conn))))
                  (is (thrown? Exception (shop/review! room conn access admission)))
                  (is (thrown? Exception (shop/investigate! room @conn access signal)))
                  (let [next-run @(:handle (shop/start! room @conn access))]
                    (is (= :unchanged (get-in next-run [:run/value :status])))
                    (is (= 1 (count (get-in next-run [:run/value :attempts])))))))))))
      (finally (d/close-room! room)
               (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest forecast-before-observing
  (let [program (shop/monitor! {:id :shop} "v1")
        step #(resident/step! program (merge {:id (random-uuid) :revision "v1"} %))
        predict #(step {:kind :forecast :week % :interval [500 600] :basis (str "forecast-" %)})
        observe #(step {:kind :observation :week %1 :shipped %2 :basis (str "dispatch-" %1)})]
    (try
      (is (= :invalid (observe 1 620)))
      (is (= :recorded (predict 1)))
      (is (= :already-forecast (predict 1)))
      (is (= :invalid (step {:week 1 :kind :observation :basis "forecast-1" :shipped 501})))
      (is (= :refresh-inference (:action (observe 1 621))))
      (is (= :stale (observe 1 621)))
      (is (= :recorded (predict 2)))
      (is (false? (:miss? (observe 2 550))))
      (is (= :recorded (predict 3)))
      (is (= :refresh-inference (:action (observe 3 640))))
      (is (= :recorded (predict 4)))
      (is (= :request-model-review (:action (observe 4 650))))
      (is (= :held (predict 5)))
      (finally (resident/close! program)))))

(deftest authorized-comparisons
  (let [data {:format :simmis/paired-v1 :title "First" :rows [{}]}
        second-report (assoc data :title "Second")
        catalog (ops/comparisons [data second-report])
        desk {:owner "owner" :people {"owner" "Owner" "member" "Member"}
              :state (atom {}) :delivery {:closed? (atom false)} :comparisons catalog}
        call #(ops/invoke! desk %1 :evaluation-report %2)
        id (:id (second catalog))]
    (is (= :denied (:error (call "member" {}))))
    (is (= data (:comparison (call "owner" {}))))
    (is (= second-report (:comparison (call "owner" {:report id}))))
    (is (= id (:id (first (ops/comparisons [second-report data])))))
    (is (= :missing (:error (call "owner" {:report (str (random-uuid))}))))
    (is (every? #(= #{:title :id} (set (keys %))) (:reports (call "owner" {}))))))

(defn with-shop! [root f]
  (when-not (.mkdir (io/file root))
    (throw (ex-info "Choose a new experiment directory" {})))
  (ledger/with-private root (str (random-uuid)) "Shipping model"
    (fn [room]
      (registry/register! room)
      (binding [allowance/*grants* [{:id :initial :microdollars 100000}]]
        (allowance/provision! room))
      (files/with-store root "team"
        (fn [conn]
          (seed! conn)
          (sp/with-world (:ctx room)
            (f room conn)))))))

(defn install! [conn quiet?]
  (doseq [[path text] (company/templates quiet?)]
    (files/save! conn "owner" {:basis (files/head conn) :command (str (random-uuid))
                               :path path :text text})))

(defn repair! [room conn author trigger]
  (let [access {:id "team" :principal "owner" :generation 1 :rights #{:read :propose}}
        head (files/head conn)
        admission (case trigger
                    :commission (shop/start! room @conn access author)
                    :drift (shop/investigate! room @conn access (drift room head) author))
        result @(:handle admission)
        proposal (when (= :review (get-in result [:run/value :status]))
                   (shop/review! room conn access admission))]
    {:run (:run/id result) :room (:id room) :status (:run/status result)
     :error (:run/error result) :value (:run/value result)
     :metrics (select-keys (:run/metrics result) [:models :model-calls :spend])
     :proposal proposal :balance (allowance/balance room)
     :unchanged? (= head (files/head conn))}))

(defn pilot!
  "Explicit synthetic pilot in a fresh, retained profile. Caller owns
   the directory. Never targets the running desktop or adopts the result."
  [root model]
  (with-shop! root #(repair! %1 %2 {:model model :microdollars 100000} :drift)))

(deftest authored-repair
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))
        calls (atom [])
        memorized "(ns shop.model) (defn main [_] [8 10 9 6 0])"
        correct "(ns shop.model) (defn main [weeks] (mapv (fn [[w a c]] (min c (+ w a))) weeks))"]
    (try
      (models/ensure-models-loaded!)
      (with-redefs [models/registry (atom @models/registry)
                    chat/chat (fn [messages opts]
                               (let [n (count (swap! calls conj messages))]
                                 {:model (:model opts) :content (if (= 1 n) memorized correct)
                                  :usage {:input-tokens 100 :output-tokens 50}}))]
        (models/register-model! {:id "shop-test-author" :provider :test
                                 :pricing {:input 1.0 :output 2.0}})
        (let [result (pilot! root "shop-test-author")
              [original first-edit second-edit] (get-in result [:value :attempts])]
          (is (= :completed (:status result)) (pr-str (:error result)))
          (is (= 2 (count @calls) (get-in result [:metrics :model-calls])))
          (is (not (.contains (pr-str @calls) (pr-str shop/validation))))
          (is (false? (:passed? original)))
          (is (:passed? first-edit))
          (is (false? (get-in first-edit [:validation :passed?])))
          (is (get-in second-edit [:validation :passed?]))
          (is (= correct (get-in result [:proposal :notes 0 :after])))
          (is (:unchanged? result))
          (is (= 99600M (:balance result)))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(defn- finish! [root room conn study model]
  (let [file (io/file root "report.edn")
        report (if (.exists file)
                 (edn/read-string (slurp file))
                 (let [r (company/write-report! room conn study {:model model :microdollars 90000})]
                   (spit file (pr-str r))
                   r))
        card (company/report-card study report)
        message (company/announce! room card)
        result (assoc study :report report :announcement message :balance (allowance/balance room))]
    (spit (io/file root "reported-study.edn") (pr-str result))
    result))

(defn report!
  "Resume reporting from a closed pilot. Reuse its staged note when available."
  [root model]
  (let [read! #(edn/read-string (slurp (io/file root %)))
        study (read! "study.edn")
        room-id (subs (name (:room (read! "repair.edn"))) (count "private-"))]
    (ledger/with-private root room-id "Shipping model"
      (fn [room]
        (registry/register! room)
        (files/with-store root "team"
          (fn [conn]
            (sp/with-world (:ctx room)
              (finish! root room conn study model))))))))

(defn company-pilot!
  "Compare the same business under contrasting records. Only an explicit
   dispatch diagnosis on the baseline can commission a shipping model."
  [root model]
  (with-shop! root
    (fn [room conn]
      (let [author {:model model :microdollars 90000}
            record! (fn [file data] (spit (io/file root file) (pr-str data)) data)
            diagnose (fn [quiet?]
                       (install! conn quiet?)
                       (record! (if quiet? "quiet.edn" "baseline.edn")
                                (company/diagnose! room @conn author)))
            quiet (diagnose true)
            baseline (diagnose false)
            repair (when (= "dispatch" (:category baseline))
                     (record! "repair.edn" (repair! room conn author :commission)))
            projection (when (:proposal repair)
                         (company/project! room repair))
            study (record! "study.edn"
                 {:company company/fixture :quiet quiet :baseline baseline :projection projection
                  :balance (allowance/balance room)
                  :revision (files/head conn) :builder (:run repair)
                  :attempts (get-in repair [:value :attempts])
                  :selected (get-in repair [:value :selected])})]
        (if projection (finish! root room conn study model) study)))))

(deftest projection-checks
  (let [task {:initial 5 :weeks 2 :plans [{:arrivals 3 :capacity 7}]}]
    (is (= [[7 1] [4 0]] (:path (first (company/check-paths task [[[7 1] [4 0]]])))))
    (doseq [bad [[] [[[7 1]]] [[[7 1] [7 0]]] [[[8 0] [3 0]]]]]
      (is (thrown? Exception (company/check-paths task bad))))
    (is (= "insufficient" (:category (company/diagnosis "dispatch"))))
    (is (= "insufficient" (:category (company/diagnosis "publish\nquestion\nreason"))))))

(defn- with-demo [root owner f]
  (let [open! #(ops/with-workspace %1 nil owner {owner "Owner"} nil (constantly nil) %2)]
    (ledger/with-studio root
      (fn [control]
        (open! control
          (fn [studio]
            (files/with-stores root
              (fn [lookup]
                (rooms/with-registry root open!
                  (fn [id desk]
                    (rooms/sourced lookup id (get-in @(:state studio) [:catalog :rooms id :native]) nil desk))
                  (fn [registry]
                    (doseq [id (:created (:catalog @(:state studio)))]
                      ((:install! registry) id "Juniper House"))
                    (f (merge studio registry {:studio studio :file-conn lookup}))))))))))))

(defn- check-installation! [root report]
  (let [owner (str (random-uuid))
        inspect (fn [host]
                  (let [room (first (:created (:catalog @(:state (:studio host)))))
                        desk ((:lookup host) room)
                        conn ((:file-conn host) (:native-id desk))
                        {:keys [review message source]} (get-in desk [:shop-study :card])
                        args {:room room :review review}
                        page (ops/invoke! host owner :workspace args)
                        cut (:selected-review page)]
                    (is (= :denied (:error (ops/invoke! host "outsider" :workspace args))))
                    (is (= 1 (count (:review-cuts @(:state desk)))))
                    (is (= [message] (mapv :id (:chat page))))
                    (is (= source (get-in cut [:notes 0 :after])))
                    (is (= 2 (count (:comparisons cut))))
                    {:room room :conn conn :cut cut}))
        boot #(installation/install! % report)
        pending (with-demo root owner
                  (fn [base]
                    (let [{:keys [conn cut]} (inspect (boot base))]
                      (is (nil? (:decision cut)))
                      (is (= (:basis cut) (files/head conn)))
                      (is (= shop/starter (files/source conn shop/path (files/head conn))))
                      (is (nil? (files/source conn (get-in cut [:notes 1 :path]) (files/head conn))))
                      (:id cut))))]
    (with-demo root owner
      (fn [base]
        (let [host (boot base)
              {:keys [room conn cut]} (inspect host)]
          (is (= pending (:id cut)))
          (is (= :approved (get-in (ops/invoke! host owner :decide-workspace
                                     {:room room :command pending :run (:run cut) :decision "approved"})
                                   [:receipt :decision])))
          (is (= :approved (get-in (inspect (boot base)) [:cut :decision])))
          (doseq [{:keys [path after]} (:notes cut)]
            (is (= after (files/source conn path (files/head conn))))))))))

(deftest shop-decision
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))
        calls (atom 0)]
    (try
      (models/ensure-models-loaded!)
      (with-redefs [models/registry (atom @models/registry)
                    chat/chat (fn [messages opts]
                                (swap! calls inc)
                                {:model (:model opts) :usage {:input-tokens 100 :output-tokens 50}
                                 :content (let [prompt (pr-str messages)]
                                            (cond
                                              (.contains prompt "Markdown decision note") "Two shifts help.\n\n## How?\nCapacity caps shipments."
                                              (.contains prompt "315 620") "demand\nTest demand?\nSales fell."
                                              (.contains prompt "744 525") "dispatch\nAdd shifts?\nQueue grew."
                                              :else "(ns shop.model) (defn main [xs] (mapv (fn [[w a c]] (min c (+ w a))) xs))"))})]
        (models/register-model! {:id "shop-test-author" :provider :test
                                 :pricing {:input 1.0 :output 2.0}})
        (let [study (company-pilot! root "shop-test-author")
              report (company/display-report study)
              desk {:owner "owner" :people {"owner" "Owner" "member" "Member"}
                    :state (atom {}) :delivery {:closed? (atom false)} :shop-study report}]
          (is (= 5 @calls))
          (is (= "Two shifts help." (get-in report [:card :answer])))
          (is (.contains (get-in report [:card :markdown]) "```clojure"))
          (is (= (:announcement study) (:announcement (report! root "shop-test-author"))))
          (is (= 5 @calls))
          (is (thrown? Exception (company/display-report (assoc-in study [:report :simulation] (random-uuid)))))
          (is (thrown? Exception (company/display-report (assoc-in study [:report :proposal :notes 0 :after] "changed"))))
          (is (= :missing (:error (ops/invoke! desk "owner" :shop-study {:report (str (random-uuid))}))))
          (is (= "demand" (get-in report [:quiet :category])))
          (is (= "dispatch" (get-in report [:baseline :category])))
          (is (= 18 (count (get-in report [:projection :plans]))))
          (is (= 99000M (:balance report)))
          (check-installation! (io/file root "desktop") report)
          (is (= :denied (:error (ops/invoke! desk "member" :shop-study {}))))
          (is (= report (ops/invoke! desk "owner" :shop-study {})))
          (is (thrown? Exception (company/display-report (assoc study :revision "moved"))))
          (is (thrown? Exception (company/display-report (assoc-in study [:projection :plans 0 :path 0] [1 0]))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest demand-and-nested-rooms
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))
        {:keys [orders planning]} (benchmark/inputs)
        candidate (forecast/source "demand")]
    (try
      (with-shop! root
        (fn [room _]
          (let [run #(forecast/predict! room candidate (subvec orders 0 5) 17 32)
                before (allowance/balance room)
                fit (run)
                draw #(policy/compare-policies planning fit 117 8)
                result (draw)]
            (is (= (dissoc fit :run) (dissoc (run) :run)))
            (is (= result (draw)))
            (is (= [0.0 840.0 1680.0] (mapv :cost (take 3 (:policies result)))))
            (is (= (subvec orders 5)
                   (mapv :observed (:weeks (forecast/summarize fit (subvec orders 5))))))
            (is (= before (allowance/balance room)))
            (is (thrown? Exception (forecast/validate! (assoc-in fit [:posterior/weights 0] -1))))
            (is (thrown? Exception (forecast/validate! (assoc-in fit [:posterior/values 0 1] -1)))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true)))))
  (is (= 2.5 (forecast/crps [0 10] [0.5 0.5] 5)))
  (is (= 1.0 (forecast/crps [7] [1.0] 8))))

(deftest strategy-replay-contract
  (let [planning {:slots 525 :per-shift 105 :shift-cost 210 :waiting 0 :target 1000}
        demands [[10 10 10 10] [20 20 20 20]]
        good {:checks {:ok true}
              :paths (mapv #(mapv (fn [a] [a 0 a 0 0]) %) demands)
              :probes [[0 0 0] [100 0 210] [525 75 0] [500 0 420] [735 0 420] [735 1065 420]]}
        verify #(design/verify! planning demands %)]
    (is (= 2 (:within (verify good))))
    (let [input {:planning planning :opts {:particles 2}}
          complete (assoc good :within 2 :total-cost 0)]
      (is (= 2 (:within (auto/verify! input complete))))
      (doseq [bad [(assoc complete :total-cost 210)
                   (assoc complete :within 1)
                   (assoc complete :paths (vec (repeat 2 (first (:paths good)))))]]
        (is (thrown? Exception (auto/verify! input bad)))))
    (doseq [bad [(assoc-in good [:checks :ok] false)
                 (update good :paths #(vec (reverse %)))
                 (assoc-in good [:paths 0 0] [10 0 10 0 0 0])
                 (assoc-in good [:paths 1 0] [20 1 20 0 210])
                 (assoc-in good [:paths 1 1] [20 0 21 0 0])
                 (assoc-in good [:probes 2] [600 0 0])]]
      (is (thrown? Exception (verify bad))))))

(deftest recorded-strategy-under-two-demand-models
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))]
    (try
      (with-shop! root
        (fn [room _]
          (let [before (allowance/balance room)
                study (design/study! room {:text (slurp (io/resource "is/simm/strategy.sci"))})]
            (is (= before (allowance/balance room)))
            (is (= 3 (count (:weeks (:holdout study)))))
            (doseq [runs [(:replicates study) (:stress study)]]
              (is (= [17 97] (mapv #(get-in % [:forecast :opts :seed]) runs)))
              (doseq [{:keys [staffing]} runs]
                (is (= [0 1 2 :adaptive :candidate] (mapv :shifts (:policies staffing))))
                (is (every? #(<= 0 (:within %) 128) (:policies staffing))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest autonomous-experiment
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))
        calls (atom [])
        source (slurp (io/resource "is/simm/independent.sci"))]
    (try
      (models/ensure-models-loaded!)
      (with-redefs [models/registry (atom @models/registry)
                    chat/chat (fn [messages opts]
                                (let [n (count (swap! calls conj messages))]
                                  {:model (:model opts)
                                   :content (if (= 1 n) "(defn main [_] {})" source)
                                   :usage {:input-tokens 100 :output-tokens 50}}))]
        (models/register-model! {:id "shop-test-author" :provider :test
                                 :pricing {:input 1.0 :output 2.0}})
        (with-shop! root
          (fn [room conn]
            (install! conn false)
            (let [head (files/head conn)
                  builder (auto/build! room @conn {:model "shop-test-author" :microdollars 100000})
                  study (auto/confirm! room builder)]
              (is (= 2 (count @calls)))
              (is (not (.contains (pr-str @calls) "706 728 744")))
              (is (= [false true] (mapv :passed? (:attempts builder))))
              (is (= head (:basis builder) (files/head conn)))
              (is (= 99600M (allowance/balance room)))
              (is (= 2 (count (auto/changes study))))
              (is (= 3 (count (get-in study [:holdout :forecast :weeks]))))
              (is (thrown? Exception (auto/certify! room (update builder :source str " "))))
              (is (thrown? Exception (auto/certify! room (assoc builder :run (random-uuid)))))
              (is (thrown? Exception (auto/changes (assoc-in study [:stress :code] nil))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(defn- check-regression-replay [room study]
  (let [{:keys [evidence report]} (regression/assess! room study study)
        compare! #(regression/report study study %)
        arm [:candidate :arms :simulator]
        change (fn [case-id field f] (update-in evidence (conj arm case-id field) f))]
    (is (= :review (:recommendation report)))
    (is (= 6 (count (:rows report))))
    (is (every? #(= :unchanged (:change %)) (:rows report)))
    ;; A gain in one regime cannot hide a smaller loss in another.
    (let [mixed (-> evidence
                    (update-in (conj arm [:rising 17] :crps) inc)
                    (assoc-in (conj arm [:quiet 17] :crps) 0.0))
          result (compare! mixed)]
      (is (= :retain (:recommendation result)))
      (is (= [:regression :improvement] (mapv :change (take 2 (:rows result))))))
    (is (= :retain (:recommendation (compare! (change :challenge :cost inc)))))
    (is (= :retain (:recommendation (compare! (change :stress :within dec)))))
    (doseq [bad [(assoc-in evidence [:original :basis] (random-uuid))
                 (assoc-in evidence [:candidate :candidate :code] (random-uuid))
                 (assoc-in evidence [:candidate :conditions :seeds] [17])
                 (update-in evidence arm dissoc [:quiet 193])
                 (reduce #(update-in %1 [%2 :arms :simulator] dissoc :challenge)
                         evidence [:original :candidate])
                 (assoc-in evidence (conj arm :stress :run)
                           (get-in evidence [:original :arms :simulator :stress :run]))
                 (assoc-in evidence (conj arm [:rising 17] :crps) ##NaN)
                 (assoc-in evidence (conj arm :challenge :within) 5)]]
      (is (thrown? Exception (compare! bad))))))

(deftest planner-selects-a-certified-refit
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))
        baseline (str (forecast/source "forecast") "\n" (slurp (io/resource "is/simm/independent.sci")))
        planner {:text (slurp (io/resource "is/simm/planner.sci")) :run (random-uuid)}]
    (try
      (with-shop! root
        (fn [room conn]
          (let [head (files/head conn)
                before (allowance/balance room)
                builder (workflow/search! room baseline planner)
                study (auto/confirm! room builder)
                weeks (get-in study [:holdout :forecast :weeks])]
            (is (= [3 3 4 4 5 5] (mapv :train (:attempts builder))))
            (is (= 4 (:selected builder)))
            (is (false? (:baseline? (auto/selected builder))))
            (is (every? :passed? (:attempts builder)))
            (is (= [706 728 744] (mapv :observed weeks)))
            (is (< (reduce + (map :crps weeks)) (reduce + (map :persistence weeks))))
            (is (= 3 (count (workflow/changes study))))
            (check-regression-replay room study)
            (let [repaired (-> study
                               (assoc-in [:builder :revisions] [{:error "Syntax error"}])
                               (update-in [:holdout :forecast :weeks 0 :crps] + 5.0))
                  summary (:after (last (workflow/repair-changes study repaired)))]
              (is (.contains summary "forecast regressed"))
              (is (thrown? Exception (workflow/repair-changes study study)))
              (is (thrown? Exception (workflow/repair-changes study
                                       (assoc-in repaired [:holdout :forecast :opts :seed] 87)))))
            (is (thrown? Exception (auto/certify! room (assoc builder :selected 5))))
            (is (thrown? Exception (auto/certify! room (assoc builder :selected 1))))
            (is (thrown? Exception (workflow/search! room baseline
                                     (assoc planner :text "(defn step [_ _] {:select 0})"))))
            (is (= before (allowance/balance room)))
            (is (= head (files/head conn))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest planner-debugging-stays-in-one-funded-run
  (let [root (io/file (System/getProperty "java.io.tmpdir") (str (random-uuid)))
        baseline (str (forecast/source "forecast") "\n" (slurp (io/resource "is/simm/independent.sci")))
        broken "(defn step [orders history] ("
        bad-forecast "(defn step [_ _] {:train 3 :forecast \"(defn forecast [xs] (\"})"
        valid "(defn step [_ history] (if (seq history) {:select 0} {:train 5}))"
        calls (atom [])
        author {:model "shop-debugger" :microdollars 100000}]
    (try
      (models/ensure-models-loaded!)
      (with-redefs [models/registry (atom @models/registry)
                    chat/chat (fn [messages opts]
                                (let [n (count (swap! calls conj messages))]
                                  {:model (:model opts) :content (case n 1 bad-forecast 2 valid broken)
                                   :usage {:input-tokens 100 :output-tokens 50}}))]
        (models/register-model! {:id "shop-debugger" :provider :test :pricing {:input 1.0 :output 2.0}})
        (with-shop! root
          (fn [room conn]
            (install! conn false)
            (let [head (files/head conn)
                  builder (workflow/develop! room @conn baseline author broken)]
              (is (= 2 (count @calls) (get-in builder [:metrics :model-calls])))
              (is (= [0 1] (mapv (comp count :attempts) (:revisions builder))))
              (is (= 0 (:selected builder)))
              (is (= builder (auto/certify! room builder)))
              (is (= 99600M (allowance/balance room)))
              ;; The second full grant exceeds what remains. A refusal must
              ;; make no provider calls and leave the available funds intact.
              (is (thrown-with-msg? Exception #"insufficient balance"
                                    (workflow/develop! room @conn baseline author nil)))
              (is (= 2 (count @calls)))
              (is (= 99600M (allowance/balance room)))
              (let [failed (workflow/develop! room @conn baseline (assoc author :microdollars 99600) nil)]
                (is (= :unresolved (:status failed)))
                (is (= 4 (count (:revisions failed)) (get-in failed [:metrics :model-calls])))
                (is (nil? (:source failed)))
                (is (thrown? Exception (auto/certify! room failed)))
                (is (= 98800M (allowance/balance room))))
              (is (not (.contains (pr-str @calls) "706 728 744")))
              (is (= head (files/head conn)))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))
