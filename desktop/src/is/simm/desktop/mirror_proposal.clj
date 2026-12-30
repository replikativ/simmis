(ns is.simm.desktop.mirror-proposal
  "A short-lived proposal for a private text file. Approval releases a
   document to its author. It carries no authority to edit a cloud file."
  (:require [clojure.string :as str]
            [is.simm.desktop.trusted-review :as review]
            [jsonista.core :as json])
  (:import [java.util.concurrent CompletableFuture TimeUnit]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Proposal unavailable" {}))))

(defn- replacement? [text]
  (and (string? text) (<= 1 (count text) 8192)
       (not (str/includes? text "\u0000"))
       (.canEncode (.newEncoder java.nio.charset.StandardCharsets/UTF_8) ^String text)))

(defn service [{:keys [fence external-accounts] :as host} heads preview!]
  (let [pending (atom {})
        now #(System/currentTimeMillis)]
    (letfn [(valid? [actor live? {:keys [item head until grant]}]
              (and (live?) (< (now) until) (= head (get @heads (:id item)))
                   (= grant ((:current external-accounts) (:target item)))
                   (some #{item} ((:selections external-accounts) actor))))
            (clear! [actor change-id]
              (locking fence
                (when (= change-id (get-in @pending [actor :change-id]))
                  (swap! pending dissoc actor))))
            (propose! [actor live? {:keys [target revision] :as item} {:keys [text head file] :as data}]
              (check (and (= #{:id :revision :head :file :action :text} (set (keys data)))
                          (replacement? text) (string? file) (string? head)
                          (= revision (:revision data)) (= head (get @heads (:id item)))))
              (let [request (select-keys data [:id :revision :head :file])
                    grant ((:current external-accounts) target)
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
                                   {:action "file-proposal-v1" :valid-until until
                                    :head head :mirror (:id item)
                                    :location (:selection item)
                                    :file file :version (:version editable) :path (:path editable)
                                    :before before :after replacement})
                    plan {:display display :request request :item item :head head
                          :change-id change-id :until until :grant grant}]
                (locking fence
                  (check (valid? actor live? plan))
                  (swap! pending assoc actor plan)
                  (.execute (CompletableFuture/delayedExecutor 60 TimeUnit/SECONDS)
                            ^Runnable #(clear! actor change-id))
                  {:head head :proposal display :change-id change-id})))
            (export! [actor live? item {:keys [change-id confirm revision] :as data}]
              (check (and (string? change-id) (= revision (:revision item))
                          (= #{:action :id :revision :change-id} (set (keys (dissoc data :confirm))))))
              (let [{:keys [request display head] :as plan}
                    (locking fence
                      (let [plan (get @pending actor)]
                        (check (and (= change-id (:change-id plan)) (= item (:item plan))))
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
                                  (= (:before display) text) (= (:path display) (:path editable))))
                      {:head head :exported (json/write-value-as-string (dissoc display :before :valid-until))})))))]
      {:propose! propose! :export! export!})))
