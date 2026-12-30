(ns is.simm.desktop.file-sources
  "Common routing for file selections from personal connections. A mirror
   and an independent import have different approval and retention rules.")

(defn service [{:keys [external-accounts] :as host} items describe change!]
  (let [busy (atom false)
        exclusive! (fn [f]
                     (if (compare-and-set! busy false true)
                       (try (f)
                            (catch Exception e
                              {:error (if (::hidden (ex-data e)) :hidden :unavailable)})
                            (finally (reset! busy false)))
                       {:error :busy}))]
    {:settings (fn [actor]
                 (not-empty
                   (vec (for [{:keys [id label target] :as item} (items actor)
                              :when (= actor (:person target))
                              :let [grant ((:current external-accounts) target)
                                    details (when grant (describe host actor item))]
                              :when details]
                          (merge (select-keys target [:address :provider])
                                 {:id id :label label :revision (:revision grant)} details)))))
     :change! (fn [actor live? data]
                (if-let [item (some #(when (and (= actor (get-in % [:target :person]))
                                                (= (:id %) (:id data))) %) (items actor))]
                  (exclusive! #(change! host actor live? item data))
                  {:error :denied}))
     :exclusive! exclusive!}))
