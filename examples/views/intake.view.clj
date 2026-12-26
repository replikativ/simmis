(ns intake
  "Takes requests from customers and shows what is open. Each request is a note
   in the folder Requests, so it can be linked, searched and discussed."
  (:require [clojure.string :as str]))

(def title "Customer requests")
(def sources {:requests "Requests"})

(def kinds ["Quote" "Repair" "Complaint" "Other"])
(def states ["New" "In progress" "Waiting" "Done"])
(def blank {:kind "Quote" :state "New"})

(def draft (atom blank))
(def opened (atom nil))
(def only (atom "Open"))

(defn missing [{:keys [customer title email]}]
  (cond (str/blank? customer) "Who is asking?"
        (str/blank? title) "What is it about?"
        (and (not (str/blank? email)) (not (str/includes? email "@"))) "This email address has no @."))

(defn field [key label options]
  (ui/field (merge {:key key :label label :value (key @draft) :on-change #(swap! draft assoc key %)} options)))

(defn form []
  (let [problem (missing @draft)]
    (ui/card {:title "New request"}
      (ui/row (field :customer "Customer" {}) (field :email "Email" {:type "email"}))
      (field :title "Subject" {})
      (ui/row
        (ui/choice {:label "Kind" :value (:kind @draft) :options kinds :on-change #(swap! draft assoc :kind %)})
        (field :value "Expected value" {:type "number" :help "CAD, if known"})
        (field :due "Needed by" {:type "date"}))
      (field :body "Details" {:type "long"})
      (when (and problem (not= @draft blank)) (ui/note problem))
      (ui/button {:kind "main" :disabled (some? problem)
                  :on-click (fn [_] (app/save! :requests @draft) (reset! draft blank))}
        "Save request"))))

(defn details [{:keys [title customer email body state] :as request}]
  (ui/card {:key (:file request) :title title}
    (el/p customer (when email (str " · " email)))
    (when-not (str/blank? body) (el/p body))
    (ui/row
      (ui/choice {:label "State" :value state :options states :on-change #(app/save! :requests (assoc request :state %))})
      (ui/button {:on-click (fn [_] (app/open! (:file request)))} "Open note")
      (ui/button {:on-click (fn [_] (reset! opened nil))} "Close"))))

(defn view [{:keys [requests]}]
  (let [open (remove #(= "Done" (:state %)) requests)
        rows (vec (sort-by #(or (:due %) "9999") (if (= @only "Open") open requests)))
        chosen (first (filter #(= @opened (:file %)) requests))]
    (ui/column
      (ui/figures {:items [{:label "Open requests" :value (count open)}
                           {:label "Waiting" :value (count (filter #(= "Waiting" (:state %)) open))}
                           {:label "Expected value" :unit "CAD" :value (reduce + 0 (keep :value open))}]})
      (when chosen (details chosen))
      (ui/card
        (ui/choice {:label "Show" :value @only :options ["Open" "All"] :on-change #(reset! only %)})
        (ui/records {:columns [["title" "Subject"] ["customer" "Customer"] ["kind" "Kind"] ["state" "State"] ["due" "Needed by"] ["value" "CAD"]]
                     :rows rows :empty "No requests." :on-open #(reset! opened (:file (nth rows %)))}))
      (ui/row
        (form)
        (ui/card (ui/chart {:kind "bars" :title "Open requests by kind" :x kinds
                            :series [{:label "Requests" :values (for [k kinds] (count (filter #(= k (:kind %)) open)))}]}))))))
