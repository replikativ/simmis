(ns is.simm.desktop.meeting
  "Desktop-only Jitsi admission. Never put an invitation in the room log."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [kabel.auth.jwt :as jwt]))

(defn issuer [env owner]
  (let [url (env "SIMMIS_JITSI_URL")
        app (or (env "SIMMIS_JITSI_APP_ID") "simmis")
        secret (env "SIMMIS_JITSI_JWT_SECRET")]
    (when (or url secret)
      (let [uri (try (java.net.URI. url) (catch Exception _ nil))]
        (when-not (and uri (.getHost uri)
                       (or (= "https" (.getScheme uri))
                           (and (= "http" (.getScheme uri))
                                (#{"localhost" "127.0.0.1"} (.getHost uri))))
                       (not (.getUserInfo uri)) (not (.getQuery uri)) (not (.getFragment uri))
                       (#{"" "/"} (.getPath uri))
                       (not (str/blank? app)) (not (str/blank? secret)) (<= 32 (count secret)))
          (throw (ex-info "Set a Jitsi origin, app ID and dedicated JWT secret (32+ characters)." {})))
        (fn [room actor display]
          (let [now (quot (System/currentTimeMillis) 1000)
                conference (str (hasch/uuid [::conference owner room]))
                token (jwt/sign-hs256 secret
                        {:iss app :aud app :sub "*" :room conference :nbf (- now 10) :exp (+ now 300)
                         :context {:user {:id actor :name display}}})]
            {:src (str (.resolve uri (str "/" conference)) "?jwt=" token
                       "#config.disableDeepLinking=true")}))))))

(defn join [issue rooms actor display {:keys [room] :as request}]
  (if (and issue (= request {:room room}) (string? room) (some #{room} rooms))
    (issue room actor display)
    {:error :denied}))
