(ns is.simm.desktop.speaker
  "One local, explicitly addressed room program. The desktop serializes posts
   under its membership fence. The canonical reply doubles as the receipt."
  (:require [clojure.java.io :as io]
            [dvergr.discourse :as d]
            [dvergr.room.resident :as resident]
            [dvergr.room.continuation :as continuation]
            [hasch.core :as hasch]))

(def label "Guide · local")

(def ^:private prefix #"(?i)^\s*@guide(?:[\s,:]+|$)")

(defn address
  "Only an initial, standalone handle selects the Guide. Mentions in prose,
   email addresses and unknown handles remain ordinary team messages."
  [text]
  (if (re-find prefix text) :guide :team))

(def source (slurp (io/resource "is/simm/desktop/guide.sci") :encoding "UTF-8"))

(defn open! [control]
  ;; This trusted, bundled source has no model, route, wallet or tool grants.
  ;; Activation is lazy. Listing a room does not evaluate the source.
  (resident/open!
   {:source source
    :timeout-ms 5000
    :grant {:room (:id control) :actor :guide :operations {}}
    :validate-result! (fn [text]
                        (when-not (and (string? text) (<= 1 (count text) 1000))
                          (throw (ex-info "Invalid Guide output" {}))))}))

(defn snapshot [guide]
  ;; Position belongs to this incarnation. Durable replies carry their own source.
  (let [{:keys [source-id position]} (resident/observe guide)]
    {:source-id (str source-id) :position position}))

(defn close! [speaker] (resident/close! speaker))

(defn lookup-message
  "Look up one post on the desktop's Datahike-backed room. A thread's most
   recent reply cannot stand in for the original post on command replay."
  [control id]
  (when-let [msg (first (d/messages control {:message-ids [id] :limit 1}))]
    (when-not (= id (:id msg))
      (throw (ex-info "Room store did not honor exact message lookup" {})))
    msg))

(defn ensure-post! [room msg]
  (if-let [prior (lookup-message room (:id msg))]
    (let [fields (juxt :from :to :content :in-reply-to :thread-root-id)]
      (when-not (= (fields msg) (fields prior))
        (throw (ex-info "Message identity conflict" {:reason :conflict})))
      prior)
    (do (d/post! room msg) msg)))

(defn- reply-id [control parent]
  (hasch/uuid [::reply (:id control) parent]))

(defn activity
  "Describe a persisted local step using its actual program identity. Never
   attribute a historical post to today's bundled source by speaker name."
  [control {:keys [id from to in-reply-to metadata]}]
  (let [{kind :kind program :id} (:object metadata)]
    (when (and (= :guide from) (= :team to) in-reply-to
               (= id (reply-id control in-reply-to))
               (= ::local-guide kind) (uuid? program))
      {:source-id (str program)
       :current? (= program (continuation/source-id source))
       :model-calls 0 :tool-calls 0})))

(defn recorded-reply [control parent]
  (when-let [stored (lookup-message control (reply-id control parent))]
    (if (= [:guide :team parent] ((juxt :from :to :in-reply-to) stored))
      stored
      (throw (ex-info "Unexpected Guide receipt" {:reason :conflict})))))

(defn respond!
  "Call with the admitted human post, including on a retry. A failed write
   leaves the post readable. A retry can repeat the pure computation, but
   never republishes a committed reply. Do not use this path for paid work."
  [speaker control {:keys [from to id content] :as parent}]
  (when (and (= to :guide) (not= :guide from) (= :guide (address content)))
    (or (recorded-reply control id)
        (let [request (subs content (count (re-find prefix content)))
              answer (resident/step! speaker {:id id :content request
                                              :fields (:checklist-fields parent)})]
          (d/post! control
                   (assoc (d/reply :guide :team answer parent
                                   {:role :assistant
                                    :object {:kind ::local-guide
                                             :id (:source-id (resident/observe speaker))}})
                          :id (reply-id control id)))))))
