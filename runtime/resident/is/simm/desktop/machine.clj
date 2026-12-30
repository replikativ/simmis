(ns is.simm.desktop.machine
  "Data available to a Run about its current program machine."
  (:require [dvergr.intake.jail :as jail]
            [dvergr.room.capacity :as capacity]
            [dvergr.runtime.host :as host]
            [is.simm.desktop.scene-assets :as assets]
            [org.replikativ.spindel.core :as sp]))

(defn fingerprint
  "Byte count and SHA-256 of raw bytes. Use babashka.fs/read-all-bytes for a file in this Run."
  [raw]
  (when-not (bytes? raw) (throw (ex-info "Expected file bytes" {})))
  {:bytes (alength ^bytes raw) :sha256 (assets/sha256 raw)})

(defn snapshot [world keeper names image network settings]
  ;; Current capacity is shared with the room. Owner usage history stays with M7.
  (let [limits (capacity/status {:ctx world})
        capacity-of (fn [id default]
                      (if-let [sample (get limits id)]
                        (select-keys sample [:held :limit :level])
                        (when default {:limit default})))]
    {:image (select-keys image [:id :digest :commands])
     :programs (vec names)
     :commands (:commands settings)
     :network (select-keys (network) [:packages? :hosts])
     :timeout-ms (or (:timeout-ms settings) jail/default-timeout-ms)
     :room {:memory (capacity-of :programs (:memory keeper))
            :disk (capacity-of :program-files (:disk keeper))}}))

(defn- report [operation]
  (host/refuse-in-body! operation {})
  ;; Ask the same provider as the shell on every call, including in a fork.
  ;; Neither a host nor an authorization decision lives in the interpreter.
  (when-let [world (sp/current-world)]
    (::report (jail/settings {:world world} nil))))

(defn status
  "Current program settings or nil if unavailable. :commands are shell entries, :image :commands are hints for machine. :room shows shared memory and disk in bytes when measured."
  []
  (when-let [snapshot! (report "simmis.machine/status")]
    (snapshot!)))

(defn monotonic-ms
  "Subtract two readings in the same process to measure elapsed milliseconds. Nil when programs are unavailable."
  []
  (when (report "simmis.machine/monotonic-ms")
    (quot (System/nanoTime) 1000000)))
