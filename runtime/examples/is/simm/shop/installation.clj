(ns is.simm.shop.installation
  "Opt-in installation of a trusted synthetic study in the demo desktop."
  (:require [clojure.edn :as edn]
            [hasch.core :as hasch]
            [dvergr.discourse :as d]
            [is.simm.desktop.proposal :as proposal]
            [is.simm.desktop.speaker :as speaker]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.operations :as ops]
            [is.simm.shop.autonomous :as auto]
            [is.simm.shop.workflow :as workflow]
            [is.simm.shop.wiki-trial :as wiki-trial]
            [is.simm.shop.regression :as regression]
            [is.simm.shop.benchmark :as benchmark]
            [is.simm.shop.company :as company]
            [is.simm.shop.design :as design]
            [is.simm.shop.experiment :as shop]))

(defn- create! [host op args]
  (let [result (ops/invoke! host (:owner host) op args)]
    (when-not (:receipt result)
      (throw (ex-info "Could not install study" {:operation op :error (:error result)})))))

(defn- submit! [host id command changes]
  (let [submission (ops/stage-recording! host id command changes)]
    (when-not (and (:id submission) (= changes (:notes submission)))
      (throw (ex-info "Recording differs from the retained proposal" {})))
    submission))

(defn- with-experiment [host id study key operation changes flag]
  (if-let [experiment (get study key)]
    (let [command (str (hasch/uuid [operation id experiment]))
          cut (submit! host id command (changes experiment))]
      (-> study
          (assoc-in [key :review] (:id cut))
          (assoc-in [:card flag] true)))
    study))

(defn- wiki-reports! [host id {:keys [changes tasks reports author]} feedback]
  (let [stage (fn [notes previous]
                (let [command (str (hasch/uuid (cond-> [::wiki id notes] previous (conj previous))))
                      row (ops/stage-recording! host id command notes previous)]
                  (when-not (= notes (:notes row))
                    (throw (ex-info "Wiki recording differs from submission" {})))
                  row))
        source (when feedback (stage (assoc-in changes [0 :after] (:original tasks)) nil))
        submission (stage changes (:id source))]
    (when feedback
      (let [control (:control ((:lookup host) id))
            root (proposal/discuss! control source)
            parent (speaker/lookup-message control (parse-uuid root))]
        (doseq [[kind label] [[:request "Reviewer"] [:answer "Agent"]]]
          (speaker/ensure-post! control
            (assoc (d/reply :automation :team (str label " · Recorded rehearsal\n" (kind feedback))
                            parent {:role :assistant})
                   :id (hasch/uuid [::feedback (:id submission) kind]))))))
    (ops/comparisons
     (mapv #(assoc % :review (:id submission) :author author :tasks tasks
                     :regression? (boolean feedback)) reports))))

(defn install! [{:keys [owner lookup file-conn] :as host} {:keys [card projection] :as study}]
  (let [wiki (some-> (:wiki-trial study) wiki-trial/recording)
        feedback (get-in study [:wiki-trial :feedback])
        study (dissoc study :wiki-trial)
        comparison (when-let [proof (:regression study)]
                     (regression/report (:workflow study) (:repair study) proof))
        id (str (hasch/uuid [::room (:run card)]))
        _ (when-not (lookup id)
            (create! host :create-room {:command id :title "Juniper House" :basis (ops/directory-version host)}))
        desk (lookup id)
        memory (:native-id desk)
        conn (file-conn memory)
        seed (str (hasch/uuid [::inputs id]))
        changes [{:path shop/path :before shop/starter :after (:source projection)}
                 {:path (:path card) :before nil :after (:markdown card)}]
        command (str (hasch/uuid [::replay id]))]
    (when-not (get-in @(:state desk) [:receipts (:command agents/studio-agent)])
      (create! host :add-agent (assoc agents/studio-agent :room id)))
    ;; A single atomic input commit. Never reset edits on subsequent starts.
    (when-not (files/receipt conn owner seed)
      (let [inputs (merge (company/templates false) (shop/templates))]
        (files/publish-files! conn owner {:command seed :basis (files/head conn) :path company/brief-path}
          (fn [snapshot]
            (when (some #(files/source snapshot % (files/head snapshot)) (keys inputs))
              (throw (ex-info "Study inputs already exist" {})))
            [inputs (constantly [])]))))
    (let [submission (submit! host id command changes)
          forecast (with-experiment host id study :forecast ::forecast benchmark/changes :forecast?)
          design-study (with-experiment host id forecast :design ::design design/changes :design?)
          first-study (with-experiment host id design-study :independent ::independent auto/changes :independent?)
          planned (with-experiment host id first-study :workflow ::workflow workflow/changes :workflow?)
          study (with-experiment host id planned :repair ::repair
                                 #(workflow/repair-changes (:workflow planned) %) :repair?)
          reports (when wiki (wiki-reports! host id wiki feedback))
          message (company/announce! (:control desk) card)
          report (update (assoc study :regression comparison) :card assoc :message (str message) :review (:id submission)
                           :wiki-trial? (boolean reports)
                           :source-path shop/path :source (:source projection)
                           :submitted (get-in submission [:cut :revision])
                           :evidence (assoc (select-keys study [:builder :attempts :selected :balance :revision])
                                            :diagnosis (get-in study [:baseline :run])
                                            :model (get-in study [:baseline :model])))]
      (assoc host :lookup (fn [key]
                            (cond-> (lookup key)
                              (= key id) (assoc :shop-study report)
                              (and reports (= key id)) (assoc :comparisons reports)))))))

(defn load-study [path]
  (reduce (fn [result [k env]]
            (if-let [file (System/getenv env)]
              (assoc result k (edn/read-string (slurp file)))
              result))
          (company/display-report (edn/read-string (slurp path)))
          [[:forecast "SIMMIS_SHOP_FORECAST"] [:design "SIMMIS_SHOP_DESIGN"]
           [:independent "SIMMIS_SHOP_INDEPENDENT"] [:workflow "SIMMIS_SHOP_WORKFLOW"]
           [:repair "SIMMIS_SHOP_REPAIR"] [:regression "SIMMIS_SHOP_REGRESSION"]
           [:wiki-trial "SIMMIS_SHOP_WIKI_TRIAL"]]))
