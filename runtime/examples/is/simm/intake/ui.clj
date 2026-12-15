(ns is.simm.intake.ui
  "Disposable, single-user intake demonstration. No public route or provider."
  (:require [clojure.string :as str]
            [hiccup2.core :as html]
            [is.simm.intake.host :as host]
            [org.httpkit.server :as http]
            [org.replikativ.spindel.core :as sp])
  (:import [java.net URLDecoder]))

(def example {:name "Alex Example" :contact "" :summary "I received a letter about my apartment and would like a callback."})
(def form-fields [[:name "Contact name" 80] [:contact "Email or phone" 120] [:summary "What happened?" 1200]])

(defn assess [fields]
  (let [world (sp/world)]
    (try
      (host/bind-world! world host/simulation)
      (host/once world (assoc fields :id (random-uuid)))
      (finally (host/close! world)))))

(def css "
*{box-sizing:border-box}body{margin:0;background:#f5f3ed;color:#183b36;font:16px/1.5 system-ui}
main{max-width:1030px;margin:0 auto;padding:34px 24px}
header,footer,.row{display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap}
header,footer{border-bottom:1px solid #bacac2;padding:0 0 18px}footer{margin-top:30px;border:0;font-size:14px}
h1,h2{font:normal 44px/1.1 Georgia,serif;letter-spacing:-.025em;margin:28px 0 12px}
h2{font-size:28px;margin:0 0 18px}p{margin:0 0 18px}small{font-size:13px}
.grid{display:grid;grid-template-columns:1.25fr 1fr;gap:22px;margin-top:28px;align-items:start}
section,aside{background:#fff;border:1px solid #d7dfd8;border-radius:14px;padding:25px}
aside{background:#e2efe9}label,strong{display:block;font-weight:600}
input,textarea,button{font:inherit;border:1px solid #9eb4ab;border-radius:7px;padding:10px 12px}
input,textarea{width:100%;display:block;margin:5px 0 17px;color:inherit}textarea{resize:vertical}
button{background:#165546;color:white;border-color:transparent;cursor:pointer;font-weight:600}
button.secondary{background:transparent;color:#165546;border-color:#9eb4ab}
.tag{font-size:12px;letter-spacing:.1em;text-transform:uppercase;font-weight:700}
.pill{display:inline-block;background:#fff7d7;border-radius:5px;padding:4px 10px;margin-bottom:15px}
dl{border-top:1px solid #b5c9bf;padding-top:16px}dt{font-size:13px}dd{margin:0 0 14px;overflow-wrap:anywhere;white-space:pre-wrap}
@media(max-width:740px){.grid{grid-template-columns:1fr}main{padding:22px 14px}h1{font-size:36px}}")

(defn- page [{:keys [token fields draft queued?]}]
  (str "<!doctype html>"
       (html/html
        [:html {:lang "en"}
         [:head [:meta {:charset "utf-8"}]
          [:meta {:name "viewport" :content "width=device-width,initial-scale=1"}]
          [:title "Intake desk · Simmis"] [:style (html/raw css)]]
         [:body
          [:main
           [:header [:strong "Simmis / Intake desk"] [:span.tag "Local demo · Offline"]]
           [:h1 "New enquiry"]
           [:p "Use fictional information only. Nothing is sent to a lawyer or model provider."]
           [:div.grid
            [:section
             [:h2 "Enquiry details"]
             [:form {:method "post" :action "/"}
              [:input {:type "hidden" :name "token" :value token}]
              (for [[k label limit] form-fields]
                [:label label
                 (let [attrs {:name (name k) :maxlength limit :autocomplete "off"}]
                   (if (= k :summary)
                     [:textarea (assoc attrs :rows 4) (get fields k)]
                     [:input (assoc attrs :value (get fields k))]))])
              [:div.row
               [:button {:name "action" :value "assess"} (if draft "Check changes" "Check enquiry")]
               [:button.secondary {:name "action" :value "reset"} "Reset"]]]]
            [:aside
             [:h2 "Review desk"]
             (if draft
               (let [missing (set (:missing draft))]
                 [:div
                  [:strong.pill (cond queued? "Queued locally" (seq missing) "Needs details" :else "Ready for review")]
                  (when-not queued? [:p (get-in draft [:suggestion :content])])
                  [:dl (for [[k label] form-fields]
                         [:div [:dt label] [:dd (if (missing k) [:strong "Missing"] (get fields k))]])]
                  (when (and (= :review (:route draft)) (not queued?))
                    [:form {:method "post" :action "/"}
                     [:input {:type "hidden" :name "token" :value token}]
                     [:button {:name "action" :value "queue"} "Queue this snapshot"]])
                  (when queued? [:p "This simulated referral lasts until you change or reset the enquiry."])])
               [:p "Check the enquiry to see which details are missing. A person decides whether to queue the reviewed snapshot."])]]
           [:footer [:span "One case in memory · No external delivery"]
            [:span "No legal advice or representation"]]]]])))

(defn- form [body]
  (into {} (for [pair (str/split (slurp body :encoding "UTF-8") #"&")
                 :let [[k v] (str/split pair #"=" 2)]]
             [(URLDecoder/decode k "UTF-8") (URLDecoder/decode (or v "") "UTF-8")])))

(defn handler [port]
  (let [state (atom {:fields example :token (str (random-uuid))})
        reply (fn [status body]
                {:status status :headers {"Content-Type" "text/html; charset=utf-8"
                                          "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'"
                                          "Cache-Control" "no-store"} :body body})]
    (fn [{:keys [uri request-method headers body]}]
      (cond
        (not= (str "127.0.0.1:" port) (get headers "host")) (reply 403 "Local demo only")
        (not= "/" uri) (reply 404 "Unknown page")
        (= :get request-method) (reply 200 (page @state))
        (not= :post request-method) (reply 405 "Use GET or POST")
        (not= "application/x-www-form-urlencoded" (get headers "content-type")) (reply 415 "Expected form")
        :else
        (locking state
          (let [params (try (form body) (catch IllegalArgumentException _ nil))
                values (into {} (for [[k] form-fields] [k (str/trim (get params (name k) ""))]))
                current @state
                update-page (fn [next]
                              (reset! state (assoc next :token (str (random-uuid))))
                              (assoc-in (reply 303 "") [:headers "Location"] "/"))]
            (cond
              (not= (:token current) (get params "token")) (reply 409 "Stale form. Reload the intake desk.")
              (some (fn [[k _ limit]] (> (count (values k)) limit)) form-fields) (reply 400 "Field too long")
              :else
              (case (get params "action")
                "reset" (update-page {:fields example})
                "assess" (update-page {:fields values :draft (assess values)})
                "queue" (if (and (= :review (get-in current [:draft :route])) (not (:queued? current)))
                          (update-page (assoc current :queued? true))
                          (reply 409 "Complete the enquiry first."))
                (reply 400 "Unknown action")))))))))

(defn -main [& _]
  (let [port 8789]
    (http/run-server (handler port) {:ip "127.0.0.1" :port port :max-body 16384})
    (println "Synthetic intake demo at http://127.0.0.1:8789/  ·  Ctrl-C to stop")
    @(promise)))
