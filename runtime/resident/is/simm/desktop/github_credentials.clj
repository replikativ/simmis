(ns is.simm.desktop.github-credentials
  "The desktop host holds the key. Only its Git transport opens credentials."
  (:require [clojure.string :as str]
            [is.simm.desktop.sealed :as sealed]
            [is.simm.desktop.organization :as org])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file Files Path]
           [java.util Base64]
           [javax.crypto.spec SecretKeySpec]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn repository-url [repository]
  (let [[_ owner repo] (when (string? repository)
                         (re-matches #"https://github[.]com/([a-zA-Z0-9-]{1,39})/([a-zA-Z0-9_.-]{1,100}?)(?:[.]git)?/?"
                                     (str/trim repository)))]
    (check (and owner (not (#{"." ".."} repo))) :invalid)
    (str "https://github.com/" owner "/" repo ".git")))

(defn load-key [path]
  (when path
    (with-open [in (Files/newInputStream (Path/of ^String path (make-array String 0))
                                         (make-array java.nio.file.OpenOption 0))]
      (let [raw (.readNBytes in 33)]
        (check (= 32 (alength raw)) :invalid)
        (SecretKeySpec. raw "AES")))))

(defn- utf8 [^String value] (.getBytes value StandardCharsets/UTF_8))

(defn- scope [db actor id revision]
  (str "github/v1/" (org/id db) "/" actor "/" (org/epoch db actor) "/" id "/" revision))

(defn change!
  "Session-only credential entry, like password changes. Never pass the form
   through the command log, MCP or a Memory. Called under the host fence."
  [{:keys [organization git-sync notify!]} actor {:keys [id revision name token remove] :as form}]
  (try
    (let [key (:credential-key git-sync)
          person (parse-uuid actor)
          command (random-uuid)
          existing (when (string? id) (parse-uuid id))
          prior (when (string? revision) (parse-uuid revision))]
      (check key :unavailable)
      (check (and (if remove (and (true? remove) (= #{:id :revision :remove} (set (keys form))))
                    (= (if id #{:name :token :id :revision} #{:name :token}) (set (keys form))))
                  (or (and (not remove) (nil? id) (nil? revision)) (and existing prior))) :invalid)
      (when-not remove
        (check (and (string? name) (string? token)
                    (re-matches #"github_pat_[a-zA-Z0-9_]{20,500}" token)
                    (not (.contains ^String name "github_pat_"))) :invalid))
      (org/change! organization person
        (cond-> {:op (if remove :remove-github :save-github) :command command
                 :connection existing :revision prior}
          (not remove) (assoc :name name :sealed (sealed/seal key (scope @organization person (or existing command) command) token))))
      (notify!)
      {:changed true})
    (catch Exception e {:error (or (org/reason e) :unavailable)})))

(defn authorize
  "Called for each request under the admission lock. The header exists only
   on the transport request to the selected repository's upload-pack."
  [{:keys [organization credential-key]} actor id revision url {:keys [method] :as request}]
  (check (= url (repository-url url)) :denied)
  (check (case method
           :get (= (:url request) (str url "/info/refs?service=git-upload-pack"))
           :post (= (:url request) (str url "/git-upload-pack"))
           false) :denied)
  (let [db @organization
        person (parse-uuid actor)
        row (org/github-connection db person (parse-uuid id))]
    (check (and credential-key row (= revision (str (:simmis.github/revision row)))) :denied)
    (let [token (sealed/open-bytes credential-key (scope db person id revision) (:simmis.github/sealed row))
          auth (.encodeToString (Base64/getEncoder) (byte-array (concat (utf8 "x-access-token:") token)))]
      (assoc-in request [:headers "Authorization"] (str "Basic " auth)))))
