(ns is.simm.examples.invoice.review-ui
  "Host-mounted Ring view of one reviewed file. The host resolves the company
   and proposal from its authenticated route, supplies a session CSRF token,
   and parses form parameters. Agents only receive the MCP proposal tool."
  (:require [hiccup2.core :as html]
            [is.simm.examples.invoice :as invoice]))

(defn- page [company proposal csrf error]
  (let [{:keys [diff checks status base id scorecard passed?]} proposal
        current? (= base (:revision (invoice/active-policy company)))]
    (str (html/html
          [:main
           [:h1 "Review invoice policy"] [:p (:path diff)]
           [:p "Scorecard " [:code (str scorecard)]]
           [:section [:h2 "Reviewed base"] [:code (str base)] [:pre (:before diff)]]
           [:section [:h2 "Proposed change"] [:pre (:after diff)]]
           [:ul (for [[check passed] (sort checks)]
                  [:li (str (name check) " — " (if passed "passed" "failed"))])]
           (when error [:p {:role "alert"} error])
           (if (= :pending status)
             [:form {:method "post"}
              [:input {:type "hidden" :name "csrf" :value csrf}]
              [:input {:type "hidden" :name "proposal" :value (str id)}]
              (when-not current? [:p "The active policy has changed since this review."])
              [:button {:name "decision" :value "adopt" :disabled (not (and passed? current?))} "Adopt"]
              [:button {:name "decision" :value "discard"} "Discard"]]
             [:p (case status :adopt "Adopted" :discard "Discarded")])]))))

(defn review
  [company id csrf {:keys [request-method form-params]}]
  (let [response (fn [status body] {:status status :headers {"Content-Type" "text/html; charset=utf-8"
                                                              "Cache-Control" "no-store"} :body body})
        p (invoice/proposal company id)]
    (cond
      (nil? p) (response 404 "Unknown proposal")
      (not (and (string? csrf) (seq csrf))) (throw (ex-info "Host must supply a session CSRF token" {}))
      (= :get request-method) (response 200 (page company p csrf nil))
      (not= :post request-method) (assoc-in (response 405 "Method not allowed") [:headers "Allow"] "GET, POST")
      (not= csrf (get form-params "csrf")) (response 403 "Invalid form token")
      (not= (str id) (get form-params "proposal")) (response 400 "Proposal does not match this review")
      :else
      (if-let [decision ({"adopt" :adopt "discard" :discard} (get form-params "decision"))]
        (try
          (invoice/decide! company id decision)
          (response 200 (page company (invoice/proposal company id) csrf nil))
          (catch clojure.lang.ExceptionInfo e
            (response 409 (page company (invoice/proposal company id) csrf (.getMessage e)))))
        (response 400 "Unknown decision")))))
