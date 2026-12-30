(ns is.simm.desktop.file-mirror
  "Host offers a fixed private selection. Only the connected person can
   approve one refresh or open a current file. No scheduled access."
  (:require [is.simm.desktop.file-sources :as sources]
            [is.simm.desktop.mirror-store :as store]
            [is.simm.desktop.trusted-review :as review]))

(defn- check [ok]
  (when-not ok (throw (ex-info "File mirror unavailable" {}))))

(defn- change! [{:keys [fence external-accounts] :as host} actor live?
                {:keys [target selection label]} {:keys [id revision head file] :as data}]
  (let [current #((:current external-accounts) target)
        grant (current)
        until (+ (System/currentTimeMillis) 300000)
        allowed? #(locking fence (and (< (System/currentTimeMillis) until)
                                     (live?) (= grant (current))))
        live! #(check (allowed?))
        binding [id grant]
        prepare #(do (live!)
                     {:display (merge (select-keys target [:provider :address])
                                      {:action "file-mirror-v1" :label label :selection selection})})]
    (check (and revision (= revision (:revision grant))
                (if (contains? data :head)
                  (and (string? head) (string? file) (= #{:id :revision :head :file} (set (keys data))))
                  (= #{:id :revision} (set (keys data))))))
    (live!)
    (let [decision (when-not head (review/decide! host actor prepare identity))]
      (if (:error decision)
        decision
        (let [scan ((:transport external-accounts) (assoc target :subject (:subject grant)) revision allowed?)]
          (if head
            (store/preview host binding (partial scan selection) live! head file)
            (store/refresh! host binding (partial scan selection) live!)))))))

(defn service [host]
  (when (seq (:file-mirrors host))
    (let [heads (atom {})
          action (fn [host actor live? item data]
                   ;; Serialize changes to the observed head with the final
                   ;; delivery check, even if another tab starts a refresh.
                   (let [id (:id item)]
                     (locking (:fence host) (swap! heads dissoc id))
                     (let [reply (change! host actor live? item data)]
                       (when-let [head (:head reply)]
                         (locking (:fence host) (swap! heads assoc id head)))
                       reply)))
          service (sources/service host (:file-mirrors host) :accepts-mirror? (constantly {}) action)]
      (assoc service :current?
             (fn [actor {:keys [id revision]} head]
               (and (= head (get @heads id))
                    (some #(and (= id (:id %)) (= revision (:revision %))) ((:settings service) actor))))))))
