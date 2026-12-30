(ns is.simm.desktop.file-sources
  "Common routing for fixed selections from personal connections. A mirror
   and an independent import have different approval and retention rules."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]))

(defn- mapping [offers capability {:keys [connection memory selection label] :as config}]
  (let [copy? (= :accepts-import? capability)
        offer (some #(when (and (capability %)
                                (= connection (select-keys % [:person :provider :address]))) %) offers)]
    (when-not (and (= (set (keys config)) (cond-> #{:connection :selection :label} copy? (conj :memory)))
                   (string? label) (not (str/blank? label)) (<= (count label) 80)
                   (or (not copy?) (and (string? memory) (= memory (str (parse-uuid memory)))))
                   offer ((capability offer) selection))
      (throw (ex-info "Invalid file selection" {})))
    ;; A display label can change without retiring a mirror's history.
    (assoc config :id (str (hasch/uuid (if copy? config (dissoc config :label))))
                  :target (assoc connection :permission (:permission offer)))))

(defn service [{:keys [account-offers external-accounts] :as host} configs capability describe change!]
  (when (seq configs)
    (let [items (mapv (partial mapping account-offers capability) configs)
          busy (atom false)]
      (when-not (apply distinct? (map :id items))
        (throw (ex-info "Duplicate file selection" {})))
      {:settings (fn [actor]
                   (not-empty
                     (vec (for [{:keys [id label target] :as item} items
                                :when (= actor (:person target))
                                :let [grant ((:current external-accounts) target)
                                      details (when grant (describe host actor item))]
                                :when details]
                            (merge (select-keys target [:address :provider])
                                   {:id id :label label :revision (:revision grant)} details)))))
       :change! (fn [actor live? data]
                  (if-let [item (some #(when (and (= actor (get-in % [:target :person]))
                                                  (= (:id %) (:id data))) %) items)]
                    (if (compare-and-set! busy false true)
                      (try (change! host actor live? item data)
                           (catch Exception e
                             {:error (if (::hidden (ex-data e)) :hidden :unavailable)})
                           (finally (reset! busy false)))
                      {:error :busy})
                    {:error :denied}))})))
