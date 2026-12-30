(ns is.simm.desktop.mirror-proposal
  "A short-lived proposal for a private file. Export, manual upload and
   conditional publishing each require their own approval."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.incident :as incident]
            [is.simm.desktop.mirror-draft :as draft]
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
                 {:keys [item request display grant writer content]} invalidate! refresh!]
  (let [binding [(:id item) grant]
        source (when writer ((:transport external-accounts) writer (:revision writer) connected?))
        _ (check (if writer (:replace! source) (= "file-manual-v1" (:action display))))
        replacement (cond-> display content (assoc :content content))
        commit (store/accept! host binding replacement #(check (current?)) #(invalidate! item))
        ;; From here on the decision is durable. Any interruption, including
        ;; an acknowledgement lost in transit, leaves a read-only recovery.
        result (if source
                 (try
                   (check (connected?))
                   ((:replace! source) (:selection item) replacement)
                   (catch Exception e (incident/report! :mirror-upload nil e) :unverified))
                 :awaiting-upload)
        fallback (case result :conflict :conflict :awaiting-upload :awaiting-upload :unverified)]
    (try
      (when (= result :conflict) (store/conflict! host binding (:file display) commit))
      (let [reply (refresh! actor live? item (select-keys request [:id :revision]))
            status (some #(when (= (:file display) (:id %)) (:publication %)) (:files reply))]
        (assoc reply :publication (or status :conflict)))
      (catch Exception e (incident/report! :mirror-verify nil e) {:publication fallback}))))

(defn service [{:keys [fence external-accounts] :as host} heads preview! invalidate! refresh!]
  (let [pending (atom {})
        now #(System/currentTimeMillis)]
    (letfn [(connected? [actor live? {:keys [item until grant origin] write-target :writer}]
              (and (live?) (< (now) until)
                   (or (nil? origin) (= origin (draft/basis host actor (:memory origin) (:path origin))))
                   (= grant ((:current external-accounts) (:target item)))
                   (or (nil? write-target) (= write-target (writer external-accounts (:target item) grant)))
                   (some #{item} ((:selections external-accounts) actor))))
            (valid? [actor live? plan]
              (and (connected? actor live? plan) (= (:head plan) (get @heads (get-in plan [:item :id])))))
            (clear! [actor change-id]
              (locking fence
                (when (= change-id (get-in @pending [actor :change-id]))
                  (swap! pending dissoc actor))))
            (propose! [actor live? {:keys [target revision] :as item}
                       {:keys [text head file publish? manual? base64 filename attempt memory path] :as data}]
              (let [raw? (or (some? base64) (some? attempt) (some? memory))
                    fields (cond memory #{:memory :path} attempt #{:attempt} base64 #{:base64 :filename} :else #{:text})]
                (check (and (= (into #{:id :revision :head :file :action} fields)
                               (set (keys (dissoc data :publish? :manual?))))
                            (contains? #{{} {:publish? true} {:manual? true}} (select-keys data [:publish? :manual?]))
                            (if raw? (or publish? manual?) (replacement? text))
                            (string? file) (string? head) (= revision (:revision data)) (= head (get @heads (:id item))))))
              (let [request (select-keys data [:id :revision :head :file])
                    grant ((:current external-accounts) target)
                    write-target (when publish? (writer external-accounts target grant))
                    _ (check (or (not publish?) write-target))
                    preview (preview! actor live? item request)
                    origin (when memory (draft/basis host actor memory path))
                    content (cond
                              origin (draft/read-main host origin)
                              attempt (do (check (and (= attempt (:attempt preview)) (:local (meta preview))))
                                          (:local (meta preview)))
                              base64 (do (check (and (string? filename) (<= 1 (count filename) 255) (string? base64)))
                                         (.decode (java.util.Base64/getDecoder) ^String base64)))
                    editable (if content (:original preview) (:editable preview))
                    before (if content (store/fingerprint (:provider (meta preview))) (:text preview))
                    normalized (when text (str/replace text "\r\n" "\n"))
                    replacement (cond content (store/fingerprint content)
                                      (and before (str/includes? before "\r\n"))
                                      (str/replace normalized "\n" "\r\n")
                                      :else normalized)
                    _ (check (and editable (not= before replacement)
                                  (if content (<= (alength ^bytes content) files/max-bytes)
                                      (and (not (str/includes? normalized "\r")) (replacement? replacement)))))
                    change-id (str (random-uuid))
                    until (+ (now) 60000)
                    display (merge (select-keys target [:provider :address])
                                   {:action (cond publish? "file-merge-v1" manual? "file-manual-v1"
                                                   :else "file-proposal-v1") :valid-until until
                                    :head head :mirror (:id item)
                                    :location (:selection item)
                                    :file file :version (:version editable) :path (:path editable)
                                    :before before :after replacement}
                                   (when content {:filename (or filename path (last (:path editable)))})
                                   (when origin {:source {:memory memory :path path :revision (:basis origin)
                                                          :title (get-in origin [:destination :title])}}))
                    plan {:decision (cond publish? :merge-proposal manual? :merge-manual :else :export-proposal)
                          :origin origin :attempt (:attempt preview) :content content :writer write-target :display display :request request :item item :head head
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
                                    (= (:action data) (:decision plan))))
                        (clear! actor change-id)
                        plan))
                    current? #(valid? actor live? plan)
                    decision (review/personal! host actor confirm #(when (current?) plan) identity)]
                (if (:error decision)
                  decision
                  ;; Ask the source again after the human decision, outside
                  ;; the writer fence. Recheck the exact revision and text.
                  (let [preview (preview! actor current? item request)
                        editable (if (:content plan) (:original preview) (:editable preview))
                        text (if (:content plan) (store/fingerprint (:provider (meta preview))) (:text preview))]
                    (locking fence
                      (check (and (current?) (= (:attempt plan) (:attempt preview)) editable (= (:version display) (:version editable))
                                  (= (:before display) text) (= (:path display) (:path editable)))))
                    (if (not= :export-proposal (:decision plan))
                      (publish! host actor live? current? #(connected? actor live? plan) plan invalidate! refresh!)
                      {:head head :exported (json/write-value-as-string (dissoc display :before :valid-until))})))))]
      {:propose! propose! :decide! decide!})))
