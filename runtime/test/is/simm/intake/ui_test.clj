(ns is.simm.intake.ui-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [is.simm.intake.ui :as ui])
  (:import [java.io ByteArrayInputStream]
           [java.net URLEncoder]))

(deftest intake-desk
  (let [desk (ui/handler 8789)
        base {:uri "/" :request-method :get
              :headers {"host" "127.0.0.1:8789" "content-type" "application/x-www-form-urlencoded"}}
        html #(:body (desk base))
        token #(second (re-find #"name=\"token\"[^>]*value=\"([^\"]+)\"" (html)))
        post (fn [form]
               (let [encoded (str/join "&" (for [[k v] form]
                                             (str (name k) "=" (URLEncoder/encode (str v) "UTF-8"))))]
                 (desk (assoc base :request-method :post
                              :body (ByteArrayInputStream. (.getBytes encoded "UTF-8"))))))
        submit #(post (assoc % :token (token)))
        initial (assoc ui/example :action "assess" :summary "<b>Sample & note</b>" :token (token))]
    (is (= 200 (:status (desk base))))
    (is (= 403 (:status (desk (assoc-in base [:headers "host"] "invalid")))))
    (is (= 409 (:status (post {:action "reset"}))))
    (is (= 409 (:status (submit {:action "queue"}))))
    (is (= 303 (:status (post initial))))
    (is (str/includes? (html) "Needs details"))
    (is (str/includes? (html) "&lt;b&gt;Sample &amp; note&lt;/b&gt;"))
    (is (not (str/includes? (html) "<b>Sample")))
    (is (= 409 (:status (post initial))))
    (is (= 409 (:status (submit {:action "queue"}))))
    (is (= 303 (:status (submit (assoc initial :contact "alex@example.invalid")))))
    (is (str/includes? (html) "Ready for review"))
    (is (= 303 (:status (submit {:action "queue" :name "Ignored"}))))
    (is (str/includes? (html) "Queued locally"))
    (is (not (str/includes? (html) "Ignored")))
    (is (= 409 (:status (submit {:action "queue"}))))
    (is (= 303 (:status (submit {:action "reset"}))))
    (is (not (str/includes? (html) "alex@example.invalid")))))
