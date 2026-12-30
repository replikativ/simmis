(ns is.simm.desktop.file-import
  "Offer fixed copies from personal connections into standalone Memories.
   The adapter owns selection, metadata, bytes and source revision checks."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review]))

(defn- check [ok]
  (when-not ok (throw (ex-info "File import unavailable" {}))))

(defn- mapping [offers {:keys [connection memory selection label] :as config}]
  (let [offer (some #(when (and (:accepts-import? %)
                                (= connection (select-keys % [:person :provider :address]))) %) offers)]
    (check (and (= (set (keys config)) #{:connection :memory :selection :label})
                (string? label) (not (str/blank? label)) (<= (count label) 80)
                (string? memory) (= memory (str (parse-uuid memory)))
                offer ((:accepts-import? offer) selection)))
    (assoc config :id (str (hasch/uuid config)) :target (assoc connection :permission (:permission offer)))))

(defn- destination [{:keys [organization]} actor {:keys [memory target]}]
  (when (= actor (:person target))
    (org/private-file-destination @organization (parse-uuid actor) (parse-uuid memory))))

(defn- basis [{:keys [external-accounts file-conn] :as host} actor {:keys [memory target] :as item}]
  (when-let [destination (destination host actor item)]
    (when-let [grant ((:current external-accounts) target)]
      (let [conn (file-conn memory)]
        ;; Check on use so that opening Settings does not open every mapped Memory.
        (when (hidden/some? conn)
          (throw (ex-info "Destination has hidden files" {::hidden true})))
        {:target (assoc target :subject (:subject grant)) :revision (:revision grant)
         :destination destination :head (files/head conn)}))))

(defn- writes [rows values]
  (check (= (count values) (count rows)))
  (into {} (for [{:keys [path max-bytes]} rows]
             (let [raw (get values path)]
               (files/binary-path! path)
               (check (and (bytes? raw) (<= (alength ^bytes raw) max-bytes)
                           (not (large/pointer raw))))
               [path (or (when-not (files/binary? path) (files/decode raw)) raw)]))))

(defn- copy! [host actor {:keys [memory label selection connection]} initial live! plan index]
  (let [rows (get (:batches plan) index)
        _ (check (and (seq rows) (<= (reduce + (map :max-bytes rows)) files/max-bytes)))
        display (merge (select-keys connection [:provider :address])
                       {:action "file-import-v1" :label label :selection selection
                        :memory memory :destination (get-in initial [:destination :title])
                        :basis (:head initial) :batch (inc index) :total (count (:batches plan))
                        :skipped (count (:skipped plan))
                        :files (mapv #(select-keys % [:id :name :version :path :max-bytes]) rows)})
        decision (review/decide! host actor #(do (live!) {:display display}) identity)]
    (if (:error decision)
      decision
      (let [values (writes rows ((:read! plan) index))
            command {:command (str (random-uuid)) :memory memory :basis (:head initial)}
            title (str "Import " label " · batch " (inc index))]
        (git/change! host actor command live!
          (fn [child]
            {:title title
             :reply (files/publish-batch! child actor command (constantly [values]) :message title)}))))))

(defn- import! [{:keys [fence external-accounts] :as host} actor live? {:keys [selection] :as item}
                {:keys [id revision preview batch] :as data}]
  (let [initial (locking fence (basis host actor item))
        until (+ (System/currentTimeMillis) 300000)
        allowed? #(locking fence
                    (and (live?) (< (System/currentTimeMillis) until)
                         (= initial (basis host actor item))))
        live! #(check (allowed?))]
    (check (and id revision (= revision (:revision initial))
                (if (contains? data :preview)
                  (and (string? preview) (pos-int? batch) (= #{:id :revision :preview :batch} (set (keys data))))
                  (= #{:id :revision} (set (keys data))))))
    (live!)
    (let [scan ((:transport external-accounts) (:target initial) revision allowed?)
          plan (scan selection)
          version (str (hasch/uuid [id initial (:revision plan)]))]
      (live!)
      (if preview
        (do (check (= version preview))
            (copy! host actor item initial live! plan (dec batch)))
        {:preview version :files (:files plan) :batches (count (:batches plan))
         :skipped (count (:skipped plan)) :max-bytes (:max-bytes plan)}))))

(defn service [{:keys [file-imports account-offers external-accounts] :as host}]
  (when (seq file-imports)
    (let [items (mapv (partial mapping account-offers) file-imports)
          busy (atom false)]
      (check (apply distinct? (map :id items)))
      {:settings (fn [actor]
                   (not-empty
                    (vec (for [{:keys [id label target] :as item} items
                               :let [dest (destination host actor item)]
                               :when dest
                               :let [grant ((:current external-accounts) target)]
                               :when grant]
                           (merge (select-keys target [:address :provider])
                                  {:id id :label label :destination (:title dest) :revision (:revision grant)})))))
       :change! (fn [actor live? data]
                  (if-let [item (some #(when (and (= actor (get-in % [:target :person]))
                                                  (= (:id %) (:id data))) %) items)]
                    (if (compare-and-set! busy false true)
                      (try (import! host actor live? item data)
                           (catch Exception e
                             {:error (if (::hidden (ex-data e)) :hidden :unavailable)})
                           (finally (reset! busy false)))
                      {:error :busy})
                    {:error :denied}))})))
