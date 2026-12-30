(ns is.simm.desktop.mirror-proposal
  "A short-lived proposal for a private text file. Download and merge
   are separate decisions. Only merge allows one conditional upload."
  (:require [clojure.string :as str]
            [is.simm.desktop.mirror-store :as store]
            [is.simm.desktop.trusted-review :as review]
            [jsonista.core :as json])
  (:import [java.util.concurrent CompletableFuture TimeUnit]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Proposal unavailable" {}))))

(defn- replacement? [text]
  (and (string? text) (<= 1 (count text) 8192)
       (not (str/includes? text "\u0000"))
       (.canEncode (.newEncoder java.nio.charset.StandardCharsets/UTF_8) ^String text)))

(defn writer [accounts target grant]
  (let [write-target (assoc target :permission :drive-write)
        current ((:current accounts) write-target)]
    (when (and (:subject grant) (= (:subject grant) (:subject current)))
      (merge write-target current))))

(defn- publish! [{:keys [external-accounts] :as host} actor live? current? connected?
                 {:keys [item request display grant writer]} invalidate! refresh!]
  (let [binding [(:id item) grant]
        source ((:transport external-accounts) writer (:revision writer) connected?)
        _ (check (:replace! source))
        commit (store/accept! host binding display #(check (current?)) #(invalidate! item))
        ;; From here on the decision is durable. Any interruption, including
        ;; an acknowledgement lost in transit, leaves a read-only recovery.
        result (try
                 (check (connected?))
                 ((:replace! source) (:selection item) display)
                 (catch Exception _ :unverified))
        fallback (if (= result :conflict) :conflict :unverified)]
    (try
      (when (= result :conflict) (store/conflict! host binding (:file display) commit))
      (let [reply (refresh! actor live? item (select-keys request [:id :revision]))
            status (some #(when (= (:file display) (:id %)) (:publication %)) (:files reply))]
        (assoc reply :publication (or status :conflict)))
      (catch Exception _ {:publication fallback}))))

(defn service [{:keys [fence external-accounts] :as host} heads preview! invalidate! refresh!]
  (let [pending (atom {})
        now #(System/currentTimeMillis)]
    (letfn [(connected? [actor live? {:keys [item until grant] write-target :writer}]
              (and (live?) (< (now) until)
                   (= grant ((:current external-accounts) (:target item)))
                   (or (nil? write-target) (= write-target (writer external-accounts (:target item) grant)))
                   (some #{item} ((:selections external-accounts) actor))))
            (valid? [actor live? plan]
              (and (connected? actor live? plan) (= (:head plan) (get @heads (get-in plan [:item :id])))))
            (clear! [actor change-id]
              (locking fence
                (when (= change-id (get-in @pending [actor :change-id]))
                  (swap! pending dissoc actor))))
            (propose! [actor live? {:keys [target revision] :as item} {:keys [text head file publish?] :as data}]
              (check (and (= #{:id :revision :head :file :action :text} (set (keys (dissoc data :publish?))))
                          (or (nil? publish?) (true? publish?))
                          (replacement? text) (string? file) (string? head)
                          (= revision (:revision data)) (= head (get @heads (:id item)))))
              (let [request (select-keys data [:id :revision :head :file])
                    grant ((:current external-accounts) target)
                    write-target (when publish? (writer external-accounts target grant))
                    _ (check (or (not publish?) write-target))
                    {:keys [editable] before :text} (preview! actor live? item request)
                    ;; A browser textarea represents CRLF as LF. Restore
                    ;; the source convention before comparison and approval.
                    normalized (str/replace text "\r\n" "\n")
                    replacement (if (and before (str/includes? before "\r\n"))
                                  (str/replace normalized "\n" "\r\n")
                                  normalized)
                    _ (check (and editable (not (str/includes? normalized "\r"))
                                  (replacement? replacement) (not= before replacement)))
                    change-id (str (random-uuid))
                    until (+ (now) 60000)
                    display (merge (select-keys target [:provider :address])
                                   {:action (if publish? "file-merge-v1" "file-proposal-v1") :valid-until until
                                    :head head :mirror (:id item)
                                    :location (:selection item)
                                    :file file :version (:version editable) :path (:path editable)
                                    :before before :after replacement})
                    plan {:writer write-target :display display :request request :item item :head head
                          :change-id change-id :until until :grant grant}]
                (locking fence
                  (check (valid? actor live? plan))
                  (swap! pending assoc actor plan)
                  (.execute (CompletableFuture/delayedExecutor 60 TimeUnit/SECONDS)
                            ^Runnable #(clear! actor change-id))
                  {:head head :proposal display :change-id change-id})))
            (decide! [actor live? item {:keys [change-id confirm revision] :as data}]
              (check (and (string? change-id) (= revision (:revision item))
                          (= #{:action :id :revision :change-id} (set (keys (dissoc data :confirm))))))
              (let [{:keys [request display head] :as plan}
                    (locking fence
                      (let [plan (get @pending actor)]
                        (check (and (= change-id (:change-id plan)) (= item (:item plan))
                                    (= (:action data) (if (:writer plan) :merge-proposal :export-proposal))))
                        (clear! actor change-id)
                        plan))
                    current? #(valid? actor live? plan)
                    decision (review/personal! host actor confirm #(when (current?) plan) identity)]
                (if (:error decision)
                  decision
                  ;; Ask the source again after the human decision, outside
                  ;; the writer fence. Recheck the exact revision and text.
                  (let [{:keys [editable text]} (preview! actor current? item request)]
                    (locking fence
                      (check (and (current?) editable (= (:version display) (:version editable))
                                  (= (:before display) text) (= (:path display) (:path editable)))))
                    (if (:writer plan)
                      (publish! host actor live? current? #(connected? actor live? plan) plan invalidate! refresh!)
                      {:head head :exported (json/write-value-as-string (dissoc display :before :valid-until))})))))]
      {:propose! propose! :decide! decide!})))
