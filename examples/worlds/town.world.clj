(ns town
  "A fictional river town. People walk from home to a shop and back. They prefer
   large shops nearby, measured along the way they have to walk. Click a bridge
   to close it, or the ground to open a shop, and see who goes where."
  (:require [clojure.math :as math]))

(def shops
  {:market {:x -34 :z -6 :size 5 :name "Old market"}
   :mill   {:x 26 :z -34 :size 6 :name "Mill"}
   :harbour {:x 34 :z 24 :size 9 :name "Harbour hall"}})

(def bridges {:north {:z -30 :open true} :south {:z 28 :open true}})
(def reach "How far away a shop can be before its pull drops to a third." 45.0)
(def pace "Metres per second." 7.0)

(defn distance [[ax az] [bx bz]]
  (let [dx (- ax bx) dz (- az bz)] (math/sqrt (+ (* dx dx) (* dz dz)))))

(defn route
  "Corners and length of the shortest way, or nil if every bridge is closed."
  [bridges [ax _ :as a] [bx _ :as b]]
  (if (pos? (* ax bx))
    {:way [b] :length (distance a b)}
    (let [side (if (neg? ax) -1 1)
          ways (for [{:keys [z open]} (vals bridges) :when open
                     :let [on [(* side 8) z] off [(* side -8) z]]]
                 {:way [on off b] :length (+ (distance a on) 16 (distance off b))})]
      (when (seq ways) (apply min-key :length ways)))))

(defn choose
  "A shop by size and distance. The same draw gives the same shop in the same town."
  [{:keys [shops bridges]} from draw]
  (let [options (for [[id {:keys [x z size]}] (sort-by key shops)
                      :let [r (route bridges from [x z])] :when r]
                  (assoc r :shop id :pull (* size (math/exp (- (/ (:length r) reach))))))
        total (reduce + 0.0 (map :pull options))]
    (loop [[o & more] options left (* draw total)]
      (when o (if (or (nil? more) (<= left (:pull o))) o (recur more (- left (:pull o))))))))

(defn walk [[x z] way step]
  (loop [at [x z] [corner & more :as way] way step step]
    (if-not corner
      {:at at :way []}
      (let [d (distance at corner)]
        (if (<= d step)
          (recur corner more (- step d))
          (let [f (/ step d)]
            {:at [(+ (at 0) (* f (- (corner 0) (at 0)))) (+ (at 1) (* f (- (corner 1) (at 1))))]
             :way (vec way)}))))))

(defn init [{:keys [random]}]
  {:shops shops :bridges bridges :recent []
   :people (vec (for [i (range 140)
                      :let [west? (< (random [:side i]) 0.68)
                            x (+ 14 (* 42 (random [:x i])))
                            home [(if west? (- x) x) (- (* 104 (random [:z i])) 52)]]]
                  {:id i :home home :at home :way [] :wait (* 12 (random [:wait i])) :doing :home}))})

(defn arrive [{:keys [shop doing home length] :as p} {:keys [bridges]} random]
  (if (= doing :to-shop)
    (assoc p :doing :shopping :wait (+ 1 (* 4 (random [:stay (:id p)]))) :visited [shop length])
    (assoc p :doing :home :at home :wait (+ 2 (* 10 (random [:rest (:id p)]))))))

(defn act [{:keys [at way wait doing id home] :as p} town {:keys [dt random]}]
  (cond
    (seq way) (let [p (merge p (walk at way (* pace dt)))]
                (if (seq (:way p)) p (arrive p town random)))
    (pos? wait) (assoc p :wait (- wait dt))
    (= doing :home) (if-let [{:keys [shop way length]} (choose town at (random [:choice id]))]
                      (assoc p :doing :to-shop :shop shop :way way :length length)
                      (assoc p :wait 3))
    :else (if-let [{:keys [way]} (route (:bridges town) at home)]
            (assoc p :doing :to-home :way way)
            (assoc p :wait 3))))

(defn change [town {:keys [type id x z by]}]
  (case type
    "bridge" (if (get-in town [:bridges (keyword id)])
               (update-in town [:bridges (keyword id) :open] not) town)
    "shop" (if (and (number? x) (number? z) (< 12 (abs (double x)) 58) (< (abs (double z)) 56)
                    (< (count (:shops town)) 9))
             (assoc-in town [:shops (keyword (str "shop-" (count (:shops town))))]
                       {:x x :z z :size 5 :name (str by "'s shop")})
             town)
    town))

(defn step [town inputs clock]
  (let [town (reduce change town inputs)
        people (mapv #(act (dissoc % :visited) town clock) (:people town))
        visits (keep :visited people)]
    (assoc town :people people
           :recent (vec (take-last 150 (concat (:recent town) visits))))))

(defn round [x] (/ (math/round (* 10.0 (double x))) 10.0))

(defn view [{:keys [people shops bridges recent]}]
  (let [share (frequencies (map first recent)) n (max 1 (count recent))]
    {:people (mapv (fn [{[x z] :at doing :doing}] [(round x) (round z) (case doing :to-shop 1 :shopping 2 :to-home 3 0)]) people)
     :homes (mapv :home people)
     :shops (into {} (for [[id s] shops] [id (assoc s :share (/ (double (get share id 0)) n))]))
     :bridges bridges
     :metrics (into {"Average way" (str (math/round (/ (reduce + 0.0 (map second recent)) n)) " m")
                     "East bank" (str (math/round (/ (* 100.0 (count (filter #(pos? (get-in shops [(first %) :x])) recent))) n)) " %")})}))
