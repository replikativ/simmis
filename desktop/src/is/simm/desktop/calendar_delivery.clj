(ns is.simm.desktop.calendar-delivery
  "Copy a decided room entry once. Destination, guests and outcome belong
   to the person doing the copying, never to the room or the assistant."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.connector-activity :as activity]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.trusted-review :as review]))

(defn- receipt [{:keys [private-root credential-key organization-id]} actor room request]
  (let [id (hasch/uuid [organization-id actor room request])]
    (private/snapshot private-root credential-key (str "calendar-copy-" id ".sealed")
                      (str "calendar-copy/v1/" id))))

(defn- prior [store]
  (try ((:read! store)) (catch Exception _ {:outcome :locked})))

(defn copies
  "Only look up the signed-in person's own cards in the visible pages."
  [host actor workspaces]
  (when (:credential-key host)
    (not-empty
      (into {} (for [[room workspace] workspaces
                     message (:chat workspace)
                     {:keys [id event mine? status]} (:requests message)
                     :when (and event mine? (#{:done :undone} status))
                     :let [result (prior (receipt host actor room id))]
                     :when result]
                 [id (select-keys result [:outcome :address :guests])])))))

(defn- plan [{:keys [organization lookup external-accounts]} actor active? store
             {:keys [room request event guests account revision]}]
  (let [db @organization person (parse-uuid actor) source (parse-uuid room)]
    (when (and (active?) (org/can? db person :contribute [:room source]))
      (let [row (some-> (lookup room) :state deref (get-in [:requests request]))
            target ((:calendar-writer external-accounts) actor account revision)
            previous (prior store)]
        (when (and target (= actor (:by row)) (= :done (:status row)) (:event row)
                   (= event (select-keys (:event row) [:title :from :until]))
                   (or (nil? previous) (= :rejected (:outcome previous))))
          {:target target :revision revision :previous previous
           :membership (org/room-version db person source)
           :display (assoc event :action "calendar-copy-v1" :room room
                           :provider (:provider target) :address (:address target) :guests guests)})))))

(defn- valid? [{:keys [action room request guests account revision] :as data}]
  (and (= action :copy-event)
       (= #{:action :room :request :account :revision :event :guests} (set (keys (dissoc data :confirm))))
       (every? #(and (string? %) (= % (str (parse-uuid %)))) [room request account revision])
       (vector? guests) (<= (count guests) 10)
       (every? #(mail/reply-fields? % "invite") guests)
       (= (count guests) (count (set (map str/lower-case guests))))))

(defn- copy! [{:keys [external-accounts fence wake!] :as host} actor active?
              {:keys [room request guests event confirm] :as data}]
  (try
    (if-not (and (:calendar-writer external-accounts) (valid? data))
      {:error :invalid}
      (let [store (receipt host actor room request)
            prepare #(plan host actor active? store data)
            approved (review/personal! host actor confirm prepare identity)]
        (if (:error approved)
          approved
          (let [{:keys [target revision]} approved
                until (+ (System/nanoTime) 120000000000)
                allowed? #(locking fence (and (< (System/nanoTime) until) (= approved (prepare))))
                submit! ((:transport external-accounts) target revision allowed?)
                claim {:outcome :unknown :attempt (str (random-uuid)) :address (:address target)
                       :guests (count guests)}
                entry (assoc event :guests guests :id (str (hasch/uuid [::copy (:organization-id host) room request])))]
            ;; Persist before dispatch. Concurrent approvals, reconnects and
            ;; crashes must not turn a missing acknowledgement into a resend.
            (if-not (locking fence
                      (when (and (fn? submit!) (allowed?))
                        ((:write! store) claim)
                        true))
              {:error :changed}
              (try
                (let [result (try (submit! entry) (catch Exception _ :unknown))
                      outcome (if (#{:created :rejected} result) result :unknown)]
                  (locking fence
                    (when-not (= :unknown outcome)
                      ((:write! store) (assoc claim :outcome outcome))))
                  {:outcome outcome})
                (finally (wake! actor))))))))
    (catch Exception _ {:error :unavailable})))

(defn change! [host actor active? data]
  (activity/measure! :calendar-copy #(copy! host actor active? data)))
