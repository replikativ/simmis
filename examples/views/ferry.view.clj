(ns ferry-view
  "Shows the ferry and lets people change the fleet while it runs."
  (:require [clojure.math :as math]))

(def title "Ferry to the island")
(def sources {:ferry "ferry.world.clj"})

(def shown (atom "Average wait (min)"))

(defn control [settings key label unit min max step]
  (ui/stepper {:key key :label label :unit unit :min min :max max :step step :value (key settings)
               :on-change #(app/send! {:type (name key) :value %})}))

(defn view [{:keys [ferry past]}]
  (if-not ferry
    (ui/note "Waiting for the ferry …")
    (let [{:keys [set metrics day clock history]} ferry]
      (ui/column
        (ui/row
          (ui/card {:title (str "Day " day ", " clock)}
            (ui/figures {:items (for [[label value] metrics] {:label label :value value})})
            (when (> (get metrics "Boats waiting for a berth (min)") 20)
              (ui/note {:kind "warning"} "Boats wait for each other. A further berth would help more than a further boat.")))
          (ui/card {:title "Fleet"}
            (ui/row
              (control set :boats "Boats" nil 1 5 1)
              (control set :size "Cars per boat" nil 10 80 5)
              (control set :berths "Berths per dock" nil 1 3 1)
              (control set :crossing "Crossing" "min" 5 40 1))
            (ui/slider {:label "Demand" :unit "%" :min 20 :max 200 :step 10 :value (math/round (* 100 (:demand set)))
                        :help "100 % is an assumed summer day" :on-change #(app/send! {:type "demand" :value (/ % 100)})})
            (ui/row
              (ui/choice {:label "Speed" :value (:pace set) :options [[1 "Slow"] [2 "Normal"] [6 "Fast"]]
                          :on-change #(app/send! {:type "pace" :value (parse-long %)})})
              (ui/button {:on-click (fn [_] (app/send! {:type "restart"}))} "Restart the day"))))
        (ui/timeline {})
        (ui/scene {:file "ferry.scene.js"})
        (ui/card
          (ui/choice {:label "Over time" :value @shown :options (keys metrics) :on-change #(reset! shown %)})
          (ui/chart {:title @shown :x (map #(str (:second %) " s") past)
                     :series [{:label @shown :values (map #(get-in % [:metrics @shown]) past)}]}))
        (ui/card {:title "Finished days"}
          (ui/records {:columns [["day" "Day"] ["fleet" "Fleet"] ["mean" "Average wait (min)"] ["over30" "Over 30 min (%)"] ["longest" "Longest (min)"]]
                       :rows history :empty "The first day is still running."}))))))
