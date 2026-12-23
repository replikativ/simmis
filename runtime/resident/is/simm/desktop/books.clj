(ns is.simm.desktop.books
  "Read a host-bound business book. A room grant and a book grant are both required."
  (:require [is.simm.desktop.access :as access]
            [is.simm.desktop.period :as period]
            [is.simm.model.book-report :as report])
  (:import [java.util Date]))

(defn visible [desk actor]
  (let [{:keys [readers title]} (:business-book desk)]
    (when (and (contains? readers actor) (access/can? desk actor :read)) title)))

(defn read-report [desk actor {:keys [from through as-of-tx] :as request}]
  (when-not (visible desk actor)
    (throw (ex-info "Book access required" {:reason :denied})))
  (let [date #(Date. (long (:from (period/coordinates {:date %}))))
        snapshot @(:snapshot (:business-book desk))]
    (report/report snapshot (cond-> request
                              from (assoc :from (date from))
                              through (assoc :through (date through))
                              as-of-tx (assoc :as-of-tx (Date. (long as-of-tx)))))))
