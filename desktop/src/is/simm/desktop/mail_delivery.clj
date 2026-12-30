(ns is.simm.desktop.mail-delivery
  "One explicit recipient and one independently reviewed attempt. A claim
   survives losing the provider acknowledgement or the entire process."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.controlled-mail :as controlled]
            [is.simm.desktop.google-connection :as google]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.mail-format :refer [check]]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review]))

(defn- account [host actor address]
  (try
    (let [{:keys [read! write!]} (private/mail-store host "delivery" (hasch/uuid [actor address]))]
      {:state (atom (or (read!) {})) :write! write! :busy (atom false)})
    (catch Exception _ {:state (atom {:outcome :locked})})))

(defn- grants [host actor {:keys [sync delivery] :as offer}]
  (into {}
        (for [[key permission] (cond-> {}
                                (= sync {:connection true}) (assoc :reader :mail-read)
                                (= delivery {:via :gmail :connection true}) (assoc :send-gmail! :mail-send))
              :let [target (google/mail-target actor offer permission)]]
          [key [target (when-let [revision (get-in host [:external-accounts :revision])]
                         (revision target))]])))

(defn service [{:keys [mail reviewers] :as host}]
  (let [open (memoize #(account host %1 %2))]
    (into {}
          (for [[actor offers] (:sources mail)
                {:keys [id sync provider address delivery] :as offer} offers
                :let [{:keys [via credential-file]} delivery]
                :when (and delivery (contains? reviewers actor) sync
                           (get-in host [:mail-sync :tasks [actor (str id)] :prepare])
                           (mail/reply-fields? address "ok")
                           (or (and (= via :gmail) (= provider "gmail")
                                    (or (= delivery {:via :gmail :connection true})
                                        (and (string? credential-file) (not= credential-file (:credential-file sync))
                                             (= #{:via :credential-file} (set (keys delivery))))))
                               (and (= via :smtp) (string? credential-file) (= #{:via :credential-file :host :port} (set (keys delivery))))))]
            [[actor (str id)] (assoc (open actor address) :via via :offer offer
                                     :ready? #(every? second (vals (grants host actor offer))))]))))

(defn- save! [host actor {:keys [state write!]} result]
  (try
    (write! result)
    (reset! state result)
    ((:wake! (:mail host)) actor)
    (catch Exception e
      (reset! state {:outcome :locked})
      ((:wake! (:mail host)) actor)
      (throw e))))

(defn- private-plan [host actor {:keys [request message] :as data}]
  (when (and (= #{:request :message :action :basis} (set (keys data)))
             (= #{:memory :generation :thread :revision :conversations?} (set (keys request))))
    (let [{:keys [messages replies observed]} (mail/observe host actor request nil)]
      {:target (some #(when (= message (:id %)) %) messages)
       :reply (get replies message) :origin {:observed observed}})))

(defn- plan [host actor active? {:keys [action basis] :as data}
             {:keys [state busy via offer]}]
  (when (and busy (not @busy) (active?) (not (#{:unknown :locked} (:outcome @state)))
             (not= basis (:attempt @state)))
    (let [connections (grants host actor offer)
          {:keys [target reply origin]} (if (= action :send-shared)
                                          (controlled/sender-plan host actor data)
                                          (private-plan host actor data))]
      (when (and (every? second (vals connections)) target (= :review (:state reply)) (= basis (:version reply)))
        {:version basis :target target :prior @state :connections connections
         :display (merge origin (select-keys reply [:to :text])
                         {:action (if (= action :send-shared) "mail-send-shared-v1" "mail-send-v1")
                          :via via :from (:address offer) :subject (:subject target)
                          :target (select-keys target [:from :date :text])
                          :destination (if (= :gmail via) "Gmail" (select-keys (:delivery offer) [:host :port]))})}))))

(defn- send! [{:keys [fence] :as host} actor active? data {:keys [offer busy] :as account}]
  (let [prepare #(plan host actor active? data account)
        reviewed (review/decide! host actor prepare identity)]
    (if (:error reviewed)
      reviewed
      (let [until (+ (System/nanoTime) 120000000000)
            allowed? #(locking fence (and (< (System/nanoTime) until) (= reviewed (prepare))))
            adapter (or (:prepare-send! host) (requiring-resolve 'is.simm.desktop.mail-send/prepare!))
            offer (reduce-kv (fn [offer key [target rev]]
                               (assoc offer key ((get-in host [:external-accounts :transport]) target rev allowed?)))
                             offer (:connections reviewed))
            dispatch! (adapter offer (:target reviewed) (:display reviewed) allowed?)
            claim {:outcome :unknown :attempt (:version reviewed) :at (System/currentTimeMillis)
                   :transport (get-in reviewed [:display :via])}]
        (locking fence
          (check (and (fn? dispatch!) (allowed?)))
          (save! host actor account claim)
          (check (:changed (if (= :send-shared (:action data))
                             (controlled/suggest! host actor (assoc (dissoc data :to) :action :discard-suggestion))
                             (mail/rehearse-reply! host actor (assoc data :action :discard)))))
          (reset! busy true))
        (let [accepted? (try (true? (dispatch!)) (catch Exception _ false))]
          (locking fence
            (reset! busy false)
            (if accepted?
              (do (save! host actor account (assoc claim :outcome :accepted))
                  {:accepted true})
              (do ((:wake! (:mail host)) actor) {:error :unknown}))))))))

(defn change! [{:keys [delivery] :as host} actor active? {:keys [request action attempt] :as data}]
  (try
    (if-let [{:keys [state busy offer] :as account}
             (get delivery [actor (case action
                                    :resolve (:selection data)
                                    :send-shared (locking (:fence host)
                                                   (when (active?) (:memory (controlled/sender-plan host actor data))))
                                    (:memory request))])]
      (case action
        (:send :send-shared) (send! host actor active? data account)
        :resolve
        (review/decide! host actor
          #(when (and (active?) busy (not @busy) (= :unknown (:outcome @state))
                      (= attempt (:attempt @state))
                      (some (fn [item] (and (= (:selection data) (:selection item)) (:connected? item)))
                            (mail/settings host actor)))
             {:display {:action "mail-resolve-v1" :from (:address offer) :claim @state}})
          (fn [_]
            (save! host actor account (assoc @state :outcome :acknowledged))
            {:changed true}))
        {:error :denied})
      {:error :denied})
    (catch clojure.lang.ExceptionInfo e
      (if (= :thread-changed (:reason (ex-data e))) {:error :thread-changed} {:error :unavailable}))
    (catch Exception _ {:error :unavailable})))
