(ns is.simm.memory
  "What a person or an agent may do with the Memories attached to a room.
   `organization/view` supplies the catalog of attachments and the current
   grants of one principal at each boundary. The catalog holds no document
   bytes, mutable branch heads or credentials."
  (:require [clojure.set :as set]))

(def actions #{:read :propose :decide})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- visible-path [catalog {:keys [organization actor grants]} room target]
  (when-let [{:keys [ceiling generation]} (get-in catalog [:rooms room :links target])]
    ;; The host intersects membership, target policy, installation and delegation
    ;; at one cut. A grant revision must change on withdrawal and regrant.
    (when-let [{:keys [rights epoch revision]} (get grants [room target])]
      (when (and organization (= organization (:organization catalog)) actor epoch revision (set? rights))
        (let [allowed (set/intersection rights ceiling)]
          (when (:read allowed)
            {:organization organization :actor actor :room room :target target
             :generation generation :epoch epoch :revision revision :rights allowed
             :default? (= target (get-in catalog [:rooms room :default]))}))))))

(defn paths
  "Both navigation directions use the same visibility test. Supply either
   a room, a Memory, or both. An inaccessible default has no fallback."
  [catalog scope {:keys [room memory]}]
  (require! (or room memory) :invalid)
  (vec (for [[r target] (keys (:grants scope))
             :when (or (nil? room) (= r room))
             :when (or (nil? memory) (= memory (first target)))
             :let [path (visible-path catalog scope r target)]
             :when path]
         path)))

(defn file-target? [[_ interface]]
  (= :main interface))

(defn file-paths
  "Only file targets can enter a filesystem or an agent's file catalog."
  [catalog scope room]
  (filterv (comp file-target? :target) (paths catalog scope {:room room})))

(defn admit
  "Resolve once. Keep the returned basis with the proposal or command receipt."
  [catalog scope room target action]
  (let [target (if (nil? target) (get-in catalog [:rooms room :default]) target)
        path (visible-path catalog scope room target)]
    (require! (contains? (:rights path) action) :denied)
    (assoc (dissoc path :default? :rights) :action action)))

(defn recheck!
  "Recheck a host-retained basis against a fresh scope inside the host fence.
   A changed default alone cannot redirect or invalidate an explicit target."
  [catalog scope {:keys [room target action] :as basis}]
  (require! (= basis (admit catalog scope room target action)) :stale)
  basis)
