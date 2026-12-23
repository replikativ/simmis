(ns is.simm.desktop.accounts
  "Passwords, sign-in and the first admin. The organization stores only hashes.
   Hashing is slow on purpose, so never call these while holding the fence."
  (:require [clojure.string :as str]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization])
  (:import [java.security MessageDigest SecureRandom]
           [java.util HexFormat]
           [java.util.concurrent Semaphore]
           [javax.crypto SecretKeyFactory]
           [javax.crypto.spec PBEKeySpec]))

(def ^:private iterations 600000)

;; Unauthenticated requests can ask for a hash. Bound the cores they may use.
(def ^:private hashing (Semaphore. 2))

(defn- derive-key ^bytes [^String password ^bytes salt rounds]
  (.acquire ^Semaphore hashing)
  (try
    (let [spec (PBEKeySpec. (.toCharArray password) salt (int rounds) 256)]
      (try (.getEncoded (.generateSecret (SecretKeyFactory/getInstance "PBKDF2WithHmacSHA256") spec))
           (finally (.clearPassword spec))))
    (finally (.release ^Semaphore hashing))))

(defn password?
  "Long enough to resist guessing, short enough to hash."
  [s]
  (and (string? s) (<= 10 (count s) 200) (not (str/blank? s))))

(defn hash-password [password]
  (let [salt (byte-array 16) hex (HexFormat/of)]
    (.nextBytes (SecureRandom.) salt)
    (str "pbkdf2-sha256$" iterations "$" (.formatHex hex salt) "$" (.formatHex hex (derive-key password salt iterations)))))

(def ^:private absent
  "Checked when there is no such account, so that a reply does not reveal by its
   timing who has one."
  (delay (hash-password (str (random-uuid)))))

(defn matches? [password stored]
  (let [[scheme rounds salt expected] (str/split (or stored @absent) #"\$")
        hex (HexFormat/of)]
    (boolean
     (and (string? password) (<= (count password) 200) (= "pbkdf2-sha256" scheme)
          (MessageDigest/isEqual (derive-key password (.parseHex hex salt) (parse-long rounds)) (.parseHex hex expected))
          (some? stored)))))

;; Guessing. Counted per address, whether or not it has an account.

(def ^:private window-ms 900000)
(def ^:private tries 10)
(def ^:private remembered 10000)

(defn limiter [] (atom {}))

(defn- recent [failures now] (filterv #(< (- now window-ms) %) failures))

(defn- limited? [limiter key]
  (<= tries (count (recent (get @limiter key) (System/currentTimeMillis)))))

(defn- failed! [limiter key]
  (let [now (System/currentTimeMillis)]
    (swap! limiter (fn [m]
                     (let [m (if (< (count m) remembered) m
                                 (into {} (filter #(seq (recent (val %) now))) m))]
                       (assoc m key (conj (recent (get m key) now) now)))))))

(defn sign-in
  "The person with this email and password as {:id :name}, or {:error reason}."
  [organization limiter {:keys [email password]}]
  (if-not (and (string? email) (string? password) (<= (count email) 254))
    {:error :login}
    (let [key (str/lower-case (str/trim email))]
      (if (limited? limiter key)
        {:error :limit}
        (let [{:keys [password-hash] :as account} (organization/account @organization key)]
          (if (matches? password password-hash)
            (do (swap! limiter dissoc key) (dissoc account :password-hash))
            (do (failed! limiter key) {:error :login})))))))

(defn join!
  "Turn a one-time invitation into an account that can sign in."
  [organization {:keys [invitation password]}]
  (cond
    (not (password? password)) {:error :password}
    (not (organization/invited? @organization (ops/digest invitation))) {:error :invitation}
    :else
    (try
      (let [id (organization/join! organization (ops/digest invitation) (hash-password password))]
        {:id id :name (get (organization/names @organization) id)})
      (catch Exception e {:error (if (= :denied (organization/reason e)) :invitation :unavailable)}))))

(defn change-password! [organization id {:keys [current password]}]
  (let [stored (organization/password-hash @organization id)]
    (cond
      (not (password? password)) {:error :password}
      (not (matches? current stored)) {:error :login}
      :else (do (organization/set-password! organization id stored (hash-password password)) {:changed true}))))

(defn ensure-admin!
  "Create the first admin of a new instance from {:email :name :password}.
   Without a password, return the one-time invitation to set one."
  [organization {:keys [email name password]}]
  (when-not (organization/people? @organization)
    (when-not (and email name) (throw (ex-info "A new instance needs an admin email and name" {})))
    (let [secret (when-not password (ops/secret))]
      (organization/bootstrap! organization
        (cond-> {:id (random-uuid) :home (random-uuid) :memory (random-uuid) :email email :name name}
          password (assoc :password-hash (hash-password password))
          secret (assoc :invite (ops/invitation secret))))
      secret)))
