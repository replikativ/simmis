(ns is.simm.desktop.telegram-store
  "Only completed pairings are durable. Each room replaces its own encrypted snapshot."
  (:require [clojure.java.io :as io]
            [is.simm.desktop.private-store :as private]))

(defn- store [root key organization-id room]
  (let [file (if room (str "telegram-" room ".sealed") "telegram.sealed")
        purpose (str "telegram/v1/" organization-id (when room (str "/" room)))
        {:keys [read! write!]} (private/snapshot root key file purpose)]
    {:managed? true :live? true :provider "Telegram"
     :now #(System/currentTimeMillis)
     :state (atom {:phase :empty})
     :read! read!
     :write! #(write! (some-> % (dissoc :active? :lease :draft :working? :online?)))}))

(defn stores [root key organization-id]
  (when key
    (let [open #(store root key organization-id %)
          files (or (.list (io/file root)) (throw (ex-info "Cannot list room connections" {})))]
      {:create open
       :saved (for [name files
                    :let [[_ id] (re-matches #"telegram(?:-([a-f0-9-]{36}))?\.sealed" name)]
                    :when (or (= name "telegram.sealed") id)]
                (let [room (some-> id parse-uuid)
                      slot (open room)]
                  (try
                    (let [s ((:read! slot))
                          saved (get-in s [:audience :room])]
                      (when-not (and (uuid? saved) (or (nil? id) (= room saved)))
                        (throw (ex-info "Wrong room" {})))
                      (assoc slot :room saved :resume s))
                    (catch Exception _ {:locked? true}))))})))
