(ns is.simm.memory
  "Pure room attachments for one organization. Only the host installs changes.
   It supplies a current, principal-bound grant lookup at each boundary.
   No document bytes, mutable branch heads or credentials live in the catalog."
  (:require [clojure.set :as set]))

(def actions #{:read :propose :decide})

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn catalog [organization]
  (require! organization :invalid)
  {:organization organization :generation 0 :rooms {}})

(defn attach
  "Install an authorized [Memory branch] pair, or replace its ceiling.
   A room's first attachment becomes its default. Persist the catalog's
   generation across removal so reattachment cannot revive old work."
  [catalog room target ceiling]
  (require! (and (:organization catalog) room (vector? target) (= 2 (count target)) (every? identity target)
                 (set? ceiling) (:read ceiling) (set/subset? ceiling actions))
            :invalid)
  (let [generation (inc (:generation catalog))
        links (get-in catalog [:rooms room :links])]
    (cond-> (-> catalog
                (assoc :generation generation)
                (assoc-in [:rooms room :links target] {:ceiling ceiling :generation generation}))
      (empty? links) (assoc-in [:rooms room :default] target))))

(defn default-to [catalog room target]
  (require! (get-in catalog [:rooms room :links target]) :unattached)
  (assoc-in catalog [:rooms room :default] target))

(defn detach
  "Removing the default leaves it unset. Never redirect a command to a sibling."
  [catalog room target]
  (let [path [:rooms room]]
    (require! (get-in catalog (conj path :links target)) :unattached)
    (cond-> (update-in catalog (conj path :links) dissoc target)
      (= target (get-in catalog (conj path :default))) (update-in path dissoc :default))))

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
