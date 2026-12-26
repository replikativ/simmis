(ns is.simm.desktop.chat.sampling
  "When a shared screen is worth a picture: when it changed, and not more often
   than every 20 seconds.")

(def minimum-interval-ms 20000)
(def ^:private cursor "Pixels that a blinking text cursor changes." 48)

(defn changed?
  "Whether two frames, as arrays of brightness from 0 to 255, differ by more
   than a blinking cursor. They are compared pixel by pixel: an average, or a
   smaller copy, misses one changed digit, and whoever looks at the picture
   must not see an old amount."
  [before after]
  (or (nil? before)
      (let [#?@(:clj [^ints before before ^ints after after])
            n (alength after)]
        (or (not= (alength before) n)
            (loop [i 0 different 0]
              (cond (< cursor different) true
                    (= i n) false
                    :else (recur (inc i) (if (< 48 (abs (- (aget before i) (aget after i)))) (inc different) different))))))))

(defn due? [{:keys [pending last-attempt]} now]
  (and (not pending) (or (nil? last-attempt) (>= (- now last-attempt) minimum-interval-ms))))

(defn request
  "Reserve one picture if it is due. Nothing is due while one is on its way."
  [{:keys [accepted] :as state} now frame]
  (if (and (due? state now) (changed? accepted frame))
    (assoc state :last-attempt now :pending frame)
    state))

(defn answer
  "Only a picture that arrived is what the next one is compared with."
  [state arrived?]
  (cond-> (dissoc state :pending) arrived? (assoc :accepted (:pending state))))
