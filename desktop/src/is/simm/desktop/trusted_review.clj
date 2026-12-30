(ns is.simm.desktop.trusted-review
  "One local, independent review per person. Only the waiting writer has the
   result. No approval endpoint, reusable token or second store of requests."
  (:require [clojure.java.io :as io]
            [is.simm.desktop.accounts :as accounts]
            [is.simm.desktop.organization :as org]
            [jsonista.core :as json])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute PosixFilePermissions]
           [jdk.net ExtendedSocketOptions UnixDomainPrincipal]))

(def ^:private lifetime-ms 120000)

(defn- private-socket? [path]
  ;; Linux local desktop only. The paired OS user must also own the host.
  (let [no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])
        dir (.getParent path)
        owner (Files/getOwner (.toPath (io/file "/proc/self")) (make-array LinkOption 0))]
    (and (Files/isDirectory dir no-links)
         (= "rwx------" (PosixFilePermissions/toString (Files/getPosixFilePermissions dir no-links)))
         (= owner (Files/getOwner dir no-links) (Files/getOwner path no-links))
         (not (Files/isSymbolicLink path))
         owner)))

(defn- ask! [path prompt]
  (when-let [owner (private-socket? path)]
    (with-open [socket (SocketChannel/open StandardProtocolFamily/UNIX)]
      ;; Close also interrupts a blocked write if the reviewer stops reading.
      (let [timer (Thread/startVirtualThread
                   (fn []
                     (try (Thread/sleep lifetime-ms) (.close socket)
                          (catch InterruptedException _ nil))))]
        (try
          (.connect socket (UnixDomainSocketAddress/of ^java.nio.file.Path path))
          (when (= owner (.user ^UnixDomainPrincipal (.getOption socket ExtendedSocketOptions/SO_PEERCRED)))
            (.write (Channels/newOutputStream socket) ^bytes (json/write-value-as-bytes prompt))
            (.shutdownOutput socket)
            ;; UUID or cancellation, then EOF. Never deserialize a device reply.
            (String. (.readNBytes (Channels/newInputStream socket) 37) "US-ASCII"))
          (finally (.interrupt timer)))))))

(defn reviewers
  "One trusted OS identity can review for one local person. An explicit
   but invalid configuration must not silently enable account-only grants."
  [organization config]
  (let [[actor file] (when (and (map? config) (= 1 (count config))) (first config))]
    (when-not (and (string? actor) (seq actor) (= actor (str (parse-uuid actor)))
                   (org/person-name organization actor)
                   (string? file) (.isAbsolute (io/file file)))
      (throw (ex-info "SIMMIS_REVIEW_SOCKET needs one existing person ID and an absolute socket path" {})))
    {actor (partial ask! (.toPath (io/file file)))}))

(defn decide!
  "Prepare an immutable plan under the fence. Ask outside it. Rebuild the
   entire plan (including session and authority checks) at the writer. An
   answer belongs to this invocation alone, even on refusal or failure."
  [{:keys [fence reviewers reviewing]} actor prepare commit!]
  (if-let [ask (get reviewers actor)]
    (let [plan (locking fence
                 (when-not (contains? @reviewing actor)
                   (when-let [plan (prepare)]
                     (swap! reviewing conj actor)
                     plan)))]
      (if-not plan
        {:error :denied}
        (try
          (let [id (str (random-uuid))
                start (System/nanoTime)
                expires (+ (System/currentTimeMillis) lifetime-ms)
                answer (try (ask {:id id :person actor :expires expires :review (:display plan)})
                            (catch Exception _ nil))]
            (cond
              (nil? answer) {:error :unavailable}
              (not= id answer) {:error :declined}
              :else
              (locking fence
                (let [current (prepare)]
                  (if (and (= plan current)
                           (< (System/currentTimeMillis) expires)
                           (< (- (System/nanoTime) start) (* lifetime-ms 1000000)))
                    (commit! current)
                    {:error :changed})))))
          (finally (swap! reviewing disj actor)))))
    {:error :denied}))

(defn personal!
  "A private connector decision. Paired people always need their device.
   A password confirms just this request and is checked outside the fence."
  [{:keys [reviewers organization limiter] :as host} actor password prepare commit!]
  (if (contains? reviewers actor)
    (decide! host actor prepare commit!)
    (let [valid (volatile! nil)
          ask (fn [{:keys [id]}]
                (when-let [current? (accounts/confirm organization limiter (parse-uuid actor) password)]
                  (vreset! valid current?)
                  id))]
      (if-not (string? password)
        {:error :login}
        (let [answer (decide! (assoc-in host [:reviewers actor] ask) actor prepare
                              #(if (@valid) (commit! %) {:error :changed}))]
          (if (= :unavailable (:error answer)) {:error :login} answer))))))
