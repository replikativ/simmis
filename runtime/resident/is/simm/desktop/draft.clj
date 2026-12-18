(ns is.simm.desktop.draft
  "One operator-delegated Markdown note in a named assignment's room fork.
   Archive the reviewed bytes with the execution. No live child is needed
   for review, retry or restart."
  (:require [dvergr.discourse :as discourse]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.memory-mount :as mount]
            [is.simm.desktop.participant :as participant]
            [is.simm.memory :as memory]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- ordinary! [path text]
  (check (and (kg/markdown? path)
              (not (re-find #"^(Entities|Collections|Schema|Types|Records)/" path))
              (not (re-find #"^```simmis(?:\r?\n|$)" text))) :invalid))

(defn grants [{:keys [current room target]} agent]
  (let [{:keys [catalog scope]} (current agent)]
    (into {} (for [action [:read :propose]]
               [action (memory/admit catalog scope room target action)]))))

(defn evaluate!
  [control {:keys [lookup fence] :as config}
   {:keys [endpoint code input grants command]} opts]
  (mount/with-draft
   control lookup config
   (fn [mounted child]
     (let [world (:ctx child)
           ops (mount/operations mounted world grants)
           {:keys [path revision digest]} input
           original (sp/with-world world ((:read ops) path))
           _ (check (and (= revision (:revision original))
                         (= digest (str (hasch/uuid (:text original))))) :stale)
           _ (ordinary! path (:text original))
           buffer (atom (:text original))
           result (participant/evaluate! child endpoint code
                                         (assoc opts :draft buffer
                                                :input! #(assoc input :text (:text original))))]
       (if (and (:success result) (not= @buffer (:text original)))
         (locking fence
           (ordinary! path @buffer)
           (sp/with-world world
             ((:save! ops) {:path path :command command :basis revision :text @buffer}))
           (let [cut (get (ygg/diff (discourse/fork-handle child)) (:sid mounted))]
             (check (= {path :edit} (:changes cut)) :invalid)
             (assoc result :draft {:cut cut :original (:text original) :text @buffer :fork (str (:id child))})))
         result)))))

(defn projection
  "Only private execution history carries review bytes. Derive adoption
   from the Memory receipt, including after a lost response."
  [lookup actor {:keys [draft command input] :as row}]
  (cond-> (dissoc row :grants)
    draft (assoc :adopted (files/adopted? (lookup (:memory input)) actor command (:cut draft)))))

(defn adopt!
  "Only a host-loaded, completed execution may supply this immutable cut.
   Publish through the same graph-checked transaction as a live overlay."
  [conn actor {:keys [command input draft]}]
  (let [{:keys [cut text]} draft
        {:keys [path revision]} input]
    (check (and (= (:parent cut) (gy/workspace-id (gy/create conn)))
                (= revision (:basis cut)) (= {path :edit} (:changes cut))) :stale)
    (ordinary! path text)
    (files/publish-adoption!
     conn actor command cut
     (fn [snapshot]
       (check (nil? (forms/admit! path text revision (partial files/source snapshot))) :invalid)
       [{path text} (constantly [])]))))
