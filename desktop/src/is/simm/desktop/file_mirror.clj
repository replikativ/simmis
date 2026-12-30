(ns is.simm.desktop.file-mirror
  "Fixed and personally selected file mirrors. Only the connected person can
   approve one refresh or open a current file. No scheduled access."
  (:require [clojure.string :as str]
            [is.simm.desktop.file-sources :as sources]
            [is.simm.desktop.mirror-store :as store]
            [is.simm.desktop.trusted-review :as review]))

(defn- check [ok]
  (when-not ok (throw (ex-info "File mirror unavailable" {}))))

(defn- change! [{:keys [fence external-accounts] :as host} actor live?
                {:keys [target selection label personal?]} {:keys [id revision head file] :as data}]
  (let [current #((:current external-accounts) target)
        grant (current)
        _ (when personal?
            (check (some #(and (= id (:id %)) (= revision (:revision %)))
                         ((:selections external-accounts) actor))))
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
        (let [source ((:transport external-accounts) (assoc target :subject (:subject grant)) revision allowed?)
              scan (partial (:mirror! source) selection)]
          (if head
            (store/preview host binding scan live! head file)
            (store/refresh! host binding scan live!)))))))

(defn- navigate [{:keys [path choices more]} step]
  (cond
    (= step :back) (do (check (seq path)) [(pop path) nil])
    (= step :more) (do (check more) [path more])
    :else (let [choice (when (nat-int? step) (get choices step))]
            (check (and choice (< (count path) 100)))
            [(conj path choice) nil])))

(defn- choose! [{:keys [external-accounts fence file-mirrors]} pages actor live?
                {:keys [id revision action page step label] :as data}]
  (let [now #(System/currentTimeMillis)
        account #((:picker external-accounts) actor id revision)
        target (account)
        grant (when target ((:current external-accounts) target))
        until (+ (now) 60000)
        allowed? #(and (< (now) until) (live?) (= target (account)))
        view (when page (some #(when (= page (:page %)) %) @pages))
        owner [actor id revision]
        fields #{:action :id :revision}]
    (check (and target grant (= revision (:revision grant)) (allowed?)
                (or (= fields (set (keys data)))
                    (and view (= owner (:owner view)) (< (now) (:until view))))))
    (case action
      :browse
      (let [_ (check (= (set (keys data)) (if page (conj fields :page :step) fields)))
            [path token] (if page (navigate view step) [[] nil])
            source ((:transport external-accounts) (assoc target :subject (:subject grant)) revision allowed?)
            {:keys [choices more]} ((:browse! source) (:selection (peek path)) token)
            handle (str (random-uuid))]
        (locking fence
          (check (allowed?))
          ;; Browser navigation names a short-lived page and a row. No
          ;; caller-supplied provider query, path or continuation token.
          (swap! pages #(vec (take 16 (cons {:page handle :owner owner :until (+ (now) 300000)
                                       :path path :choices choices :more more}
                                      (filter (fn [v] (< (now) (:until v))) %)))))
          {:page handle :path (mapv :name path) :folders (mapv :name choices) :more? (boolean more)}))
      :save
      (let [selection (:selection (peek (:path view)))]
        (check (and (= (conj fields :page :label) (set (keys data))) selection
                    (string? label) (not (str/blank? label)) (<= (count label) 80)
                    (not (some #(and (= selection (:selection %))
                                     (= (:connection %) (dissoc target :permission))) file-mirrors))))
        (locking fence
          (check (allowed?))
          ((:edit-selections! external-accounts) actor id revision
           (fn [items]
             (check (and (< (count items) 64) (not-any? #(= selection (:selection %)) items)))
             (conj items {:id (str (random-uuid)) :label (str/trim label) :selection selection}))))))))

(defn- forget! [{:keys [fence external-accounts]} actor live? item {:keys [id revision] :as data}]
  (locking fence
    (check (and (live?) (:personal? item) (= revision (:revision item))
                (= #{:action :id :revision} (set (keys data)))))
    ((:edit-selections! external-accounts) actor (:account item) revision
     (fn [items] (filterv #(not= id (:id %)) items)))))

(defn service [{:keys [external-accounts] :as host}]
  (when (or (seq (:file-mirrors host)) (:picker external-accounts))
    (let [heads (atom {})
          pages (atom [])
          action (fn [host actor live? item data]
                   ;; Serialize changes to the observed head with the final
                   ;; delivery check, even if another tab starts a refresh.
                   (let [id (:id item)]
                     (locking (:fence host) (swap! heads dissoc id))
                     (let [reply (if (= :forget (:action data))
                                   (forget! host actor live? item data)
                                   (change! host actor live? item data))]
                       (when-let [head (:head reply)]
                         (locking (:fence host) (swap! heads assoc id head)))
                       reply)))
          describe (fn [_ _ item] (select-keys item [:personal?]))
          service (sources/service host (:file-mirrors host) :accepts-mirror? describe action)]
      (assoc service
             :change! (fn [actor live? data]
                        (if (#{:browse :save} (:action data))
                          (try (choose! host pages actor live? data)
                               (catch Exception _ {:error :unavailable}))
                          ((:change! service) actor live? data)))
             :current? (fn [actor {:keys [id revision]} {:keys [page head]}]
                         (if page
                           ((:picker external-accounts) actor id revision)
                           (and (= head (get @heads id))
                                (some #(and (= id (:id %)) (= revision (:revision %)))
                                      ((:settings service) actor)))))))))
