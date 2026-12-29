(ns is.simm.desktop.telegram-store
  "Only a completed pairing is durable. A history that is kept lies in pages beside the
   snapshot, so that a message does not write all of it again."
  (:require [clojure.java.io :as io]
            [is.simm.desktop.telegram-ask :as ask]
            [is.simm.desktop.private-store :as private])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(defn- pages
  "Messages that no longer fit into the snapshot, a hundred at a time. Each page is sealed for its place.
   What was read or found is remembered only for as long as nothing changed since the reading began."
  [root key organization-id room]
  (let [folder (io/file root (str "telegram-history-" room))
        memo (atom {:revision 0})
        page #(private/snapshot folder key (format "%06d.sealed" %) (str "telegram-history/v1/" organization-id "/" room "/" %))
        remember! (fn [revision kind k v limit]
                    (swap! memo (fn [m]
                                  (if (= revision (:revision m))
                                    (assoc m kind (assoc (if (< (count (kind m)) limit) (kind m) {}) k v))
                                    m))))
        read-page (fn [n]
                    (let [{:keys [revision rows]} @memo]
                      (or (get rows n)
                          (let [read (or ((:read! (page n))) [])]
                            ;; Twenty thousand messages. Beyond that the files are read again.
                            (remember! revision :rows n read 200)
                            read))))]
    {:read-page read-page
     :write-page! (fn [n rows]
                    (when-not (.isDirectory folder)
                      (Files/createDirectory (.toPath folder)
                                             (into-array FileAttribute [(PosixFilePermissions/asFileAttribute
                                                                         (PosixFilePermissions/fromString "rwx------"))])))
                    ((:write! (page n)) rows)
                    (swap! memo #(-> % (update :revision inc) (dissoc :found) (update :rows dissoc n))))
     :found (fn [query] (get-in @memo [:found query]))
     :find! (fn [query search]
              (let [{:keys [revision found]} @memo]
                (when-not (get found query)
                  (remember! revision :found query (search read-page) 16))))
     :erase-pages! (fn []
                     (when (.isDirectory folder)
                       (run! io/delete-file (.listFiles folder))
                       (io/delete-file folder))
                     (swap! memo #(hash-map :revision (inc (:revision %)))))}))

(defn- store [root key organization-id room]
  (let [file (str "telegram-" room ".sealed")
        purpose (str "telegram/v1/" organization-id "/" room)
        {:keys [read! write!]} (private/snapshot root key file purpose)
        {:keys [erase-pages!] :as history} (pages root key organization-id room)]
    (merge (dissoc history :erase-pages!)
           {:managed? true :live? true :provider "Telegram" :asking ask/view
            :now #(System/currentTimeMillis)
            :state (atom {:phase :empty})
            :read! #(some-> (read!) ask/restored)
            :write! (fn [state]
                      (when-not (:keep? state) (erase-pages!))
                      (write! (some-> state (dissoc :active? :lease :draft :working? :online?))))})))

(defn stores [root key organization-id]
  (when key
    (let [open #(store root key organization-id %)
          files (or (.list (io/file root)) (throw (ex-info "Cannot list room connections" {})))]
      {:create open
       :saved (for [name files
                    :let [[_ id] (re-matches #"telegram-([a-f0-9-]{36})\.sealed" name)
                          room (some-> id parse-uuid)]
                    :when (and room (= id (str room)))]
                (let [slot (open room)]
                  (try
                    (let [s ((:read! slot))
                          saved (get-in s [:audience :room])]
                      (when-not (= room saved)
                        (throw (ex-info "Wrong room" {})))
                      (assoc slot :room saved :resume s))
                    (catch Exception _ {:locked? true :room room}))))})))
