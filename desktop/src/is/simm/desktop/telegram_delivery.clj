(ns is.simm.desktop.telegram-delivery
  "Only an owner in Mirror may review and send. A claim survives a crash.
   An uncertain result requires reconciliation, never an automatic retry."
  (:require [clojure.string :as str]
            [dvergr.channels.telegram :as bot]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.trusted-review :as review]))

(defn- admitted [{:keys [external] :as host} actor path active?]
  (when (and (:managed? external) (active?))
    (let [person (parse-uuid actor)
          s (source/admitted host person)]
      (when (and (= :mirror (:mode s)) (source/receiving? host) (= person (get-in s [:audience :owner]))
                 (= path (assoc (:path s) :version (:version s))))
        s))))

(defn- target [s id] (when id (some #(when (and (= id (:id %)) (not (:moved? %))) %) (:rows s))))

(defn- valid? [text]
  (and (string? text) (not (str/blank? text)) (<= (count text) 4096)))

(defn- draft! [{:keys [external notify!]} text row suggested?]
  (if-not (valid? text)
    {:error :invalid}
    (let [draft {:id (str (random-uuid)) :text text :reply (:id row) :basis (:update row)
                 :suggested? suggested? :until (+ ((:now external)) 300000)}]
      (swap! (:state external) assoc :draft draft)
      (notify!)
      {:changed true})))

(defn- prepare [{:keys [external] :as host} actor {:keys [path draft]} active?]
  (when-let [s (admitted host actor path active?)]
    (let [{:keys [id text reply basis]} (:draft s)
          row (target s reply)]
      (when (and id (not (get-in s [:draft :editing?])) (= id draft) (not= :unknown (:outcome s)) (not (:working? s))
                 (or (nil? reply) (and row (= basis (:update row)))))
        {:draft id :params (cond-> {:chat_id (:chat s) :text text
                                    :link_preview_options {:is_disabled true}}
                            row (assoc :reply_parameters {:message_id (:remote row)
                                                         :allow_sending_without_reply false})
                            (:forum-topic? row) (assoc :message_thread_id (:thread row)))
         :display {:action "telegram-send-v1" :group (:title s) :chat-id (:chat s)
                   :bot (:handle s) :reply (:text row) :text text}
         :lease (:lease @(:state external))}))))

(defn- claim! [{:keys [external notify!]} plan]
  (if plan
    (let [s @(:state external)]
      (source/publish! external (-> s (dissoc :draft) (assoc :outcome :unknown :attempt (:draft plan) :working? true)))
      (notify!)
      (assoc plan :token (:token s)))
    {:error :denied}))

(defn- send! [{:keys [fence external notify! reviewers] :as host} actor data active?]
  (let [prepare! #(prepare host actor data active?)
        {:keys [params lease token error]}
        (if (or (get reviewers actor) (some-> external :state deref :terminal?))
          (review/decide! host actor prepare! (partial claim! host))
          (locking fence (claim! host (prepare!))))]
    (if error
      {:error error}
      (let [result (try (bot/api-call token "sendMessage" params)
                        (catch Exception _ nil))]
        (locking fence
          (let [s @(:state external)
                confirmed? (and (= (:chat s) (get-in result [:chat :id])) (pos-int? (:message_id result)))]
            (when (= lease (:lease s))
              (let [now ((:now external))
                    row {:id (str (random-uuid)) :remote (:message_id result)
                         :author (:handle s) :text (:text params) :sent? true
                         :time now :received now :thread (:message_thread_id params)
                         :parent (get-in params [:reply_parameters :message_id])
                         :reply (let [to (get-in params [:reply_parameters :message_id])]
                                  (some #(when (and to (= to (:remote %))) (:id %)) (:rows s)))}]
                (source/publish! external
                  (if confirmed?
                    (source/retain external (-> (dissoc s :working? :attempt) (assoc :outcome :sent) (update :rows conj row)))
                    (dissoc s :working?)))
                (notify!)))
            (if confirmed? {:sent true} {:error :unknown})))))))

(defn change! [{:keys [fence external notify! telegram-agent] :as host} actor
               {:keys [action path text reply draft attempt]} active?]
  (let [current #(admitted host actor path active?)]
    (case action
      :send (send! host actor {:path path :draft draft} active?)
      :suggest
      (let [row (locking fence (target (current) reply))]
        (if-not (and (:suggest? row) telegram-agent)
          {:error :denied}
          (let [answer (try (telegram-agent (:text row)) (catch Exception _ nil))]
            (locking fence
              (let [s (current)]
                (if (and (= row (target s reply)) (nil? (:draft s)) (not= :unknown (:outcome s)))
                  (draft! host answer row true)
                  {:error :changed}))))))
      (locking fence
        (if-let [s (current)]
          (case action
            :resolve (if (and attempt (= attempt (:attempt s)) (= :unknown (:outcome s)) (not (:working? s)))
                       (do (source/publish! external (dissoc s :outcome :attempt)) (notify!) {:changed true})
                       {:error :denied})
            :edit (if (and draft (= draft (get-in s [:draft :id])))
                    (do (swap! (:state external) update :draft assoc :id (str (random-uuid)) :editing? true)
                        (notify!)
                        {:changed true})
                    {:error :changed})
            :discard (if (and draft (= draft (get-in s [:draft :id])))
                       (do (swap! (:state external) dissoc :draft) (notify!) {:changed true})
                       {:error :changed})
            :review (let [row (target s reply)]
                      (if (and (or (nil? reply) row) (not= :unknown (:outcome s))
                               (= draft (get-in s [:draft :id])))
                        (draft! host text row false)
                        {:error :changed}))
            {:error :invalid})
          {:error :denied})))))
