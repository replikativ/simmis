(ns is.simm.desktop.speaker
  "One local, explicitly addressed room program. The desktop serializes posts
   under its membership fence. The canonical reply doubles as the receipt."
  (:require [clojure.java.io :as io]
            [dvergr.discourse :as d]
            [dvergr.room.resident :as resident]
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

(defn close! [speaker] (resident/close! speaker))

(defn lookup-message
  "Look up one post on the desktop's Datahike-backed room. A thread's most
   recent reply cannot stand in for the original post on command replay."
  [control id]
  (when-let [msg (first (d/messages control {:message-ids [id] :limit 1}))]
    (when-not (= id (:id msg))
      (throw (ex-info "Room store did not honor exact message lookup" {})))
    msg))

(defn- reply-id [control parent]
  (hasch/uuid [::reply (:id control) parent]))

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
              answer (resident/step! speaker {:id id :content request})]
          (d/post! control
                   (assoc (d/reply :guide :team answer parent {:role :assistant})
                          :id (reply-id control id)))))))
