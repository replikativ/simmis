(ns is.simm.desktop.telegram-store
  "Only a completed pairing is durable."
  (:require [is.simm.desktop.private-store :as private]))

(defn store [root key organization-id]
  (when key
    (let [{:keys [read! write!]} (private/snapshot root key "telegram.sealed" (str "telegram/v1/" organization-id))]
      {:managed? true :live? true :provider "Telegram"
       :now #(System/currentTimeMillis)
       :state (atom {:phase :empty})
       :read! read!
       :write! #(write! (some-> % (dissoc :active? :lease :draft :working? :online?)))})))
