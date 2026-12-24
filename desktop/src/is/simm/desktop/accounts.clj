(ns is.simm.desktop.accounts
  "Passwords, sign-in and the first admin. The organization stores only hashes.
   Hashing is slow on purpose, so never call these while holding the fence.
   They answer {:error :busy} when too many are waiting for a hash."
  (:require [clojure.string :as str]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization])
  (:import [java.security MessageDigest SecureRandom]
           [java.util HexFormat]
           [java.util.concurrent Semaphore TimeUnit]
           [javax.crypto SecretKeyFactory]
           [javax.crypto.spec PBEKeySpec]))

(def ^:private iterations 600000)

;; Unauthenticated requests can ask for a hash. Bound the cores they may use
;; and how long anyone queues behind them.
(def ^:private hashing (Semaphore. 2 true))
(def ^:private patience-ms 5000)

(defn- derive-key ^bytes [^String password ^bytes salt rounds]
  (when-not (.tryAcquire ^Semaphore hashing patience-ms TimeUnit/MILLISECONDS)
    (throw (ex-info "Too many sign-ins at once" {:reason :busy})))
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

;; Guessing. An attempt counts before its password is checked, so attempts made
;; at the same time cannot outrun the limit. They are counted per account and
;; address together, so a stranger cannot lock someone else out, and per address
;; over all accounts. Without a proxy every request has the same address, nil,
;; and only the first count applies.

(def ^:private window-ms 900000)
(def ^:private tries 10)
(def ^:private tries-per-address 50)
(def ^:private remembered 10000)

(defn limiter [] (atom {}))

(defn- recent [attempts now] (filterv #(< (- now window-ms) %) attempts))

(defn- attempt!
  "Count an attempt and answer whether it is still within the limits."
  [limiter address account]
  (let [now (System/currentTimeMillis)
        limits (cond-> {[address account] tries} address (assoc [address] tries-per-address))
        free? (fn [m] (every? (fn [[k n]] (< (count (recent (get m k) now)) n)) limits))
        [before _] (swap-vals! limiter
                     (fn [m]
                       (if-not (free? m) m
                         (let [m (if (< (count m) remembered) m
                                     (into {} (filter #(seq (recent (val %) now))) m))]
                           (reduce #(update %1 %2 (fn [v] (conj (recent v now) now))) m (keys limits))))))]
    (free? before)))

(defn- succeeded!
  "Forget the failures of this account here. An office that shares an address
   may sign in as often as it likes, so this attempt does not count either."
  [limiter address account]
  (swap! limiter (fn [m] (cond-> (dissoc m [address account])
                           (seq (get m [address])) (update [address] pop)))))

(defmacro ^:private or-busy [& body]
  `(try ~@body
        (catch clojure.lang.ExceptionInfo e#
          (if (= :busy (:reason (ex-data e#))) {:error :busy} (throw e#)))))

(defn sign-in
  "The person with this email and password as {:id :name :password-hash}, or
   {:error reason}. `address` is where the request came from, if known."
  [organization limiter address {:keys [email password]}]
  (if-not (and (string? email) (string? password) (<= (count email) 254))
    {:error :login}
    (let [key (str/lower-case (str/trim email))]
      (if-not (attempt! limiter address key)
        {:error :limit}
        (or-busy
          (let [{:keys [password-hash] :as account} (organization/account @organization key)]
            (if (matches? password password-hash)
              (do (succeeded! limiter address key) account)
              {:error :login})))))))

(defn join!
  "Turn a one-time invitation into an account that can sign in."
  [organization {:keys [invitation password]}]
  (cond
    (not (password? password)) {:error :password}
    (not (organization/invited? @organization (organization/digest invitation))) {:error :invitation}
    :else
    (or-busy
      (let [hash (hash-password password)]
        (try
          (let [id (organization/join! organization (organization/digest invitation) hash)]
            {:id id :name (get (organization/names @organization) id) :password-hash hash})
          (catch Exception e {:error (if (= :denied (organization/reason e)) :invitation :unavailable)}))))))

(defn change-password! [organization limiter address id {:keys [current password]}]
  (let [stored (organization/password-hash @organization id)]
    (cond
      (not (password? password)) {:error :password}
      ;; Whoever finds an open session must not get to guess here either.
      (not (attempt! limiter address id)) {:error :limit}
      :else
      (or-busy
        (if (matches? current stored)
          (let [hash (hash-password password)]
            (succeeded! limiter address id)
            (organization/set-password! organization id stored hash)
            {:changed true})
          {:error :login})))))

(defn ensure-admin!
  "Create the first admin of a new instance from {:email :name :password}.
   Without a password, return the one-time invitation to set one."
  [organization {:keys [email name password]}]
  (when-not (organization/people? @organization)
    (when-not (and email name) (throw (ex-info "A new instance needs an admin email and name" {})))
    (let [secret (when-not password (organization/secret))]
      (organization/bootstrap! organization
        (cond-> {:id (random-uuid) :home (random-uuid) :memory (random-uuid) :email email :name name}
          password (assoc :password-hash (hash-password password))
          secret (assoc :invite (ops/invitation secret))))
      secret)))
