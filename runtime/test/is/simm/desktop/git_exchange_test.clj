(ns is.simm.desktop.git-exchange-test
  (:require [clojure.java.io :as io]
            [is.simm.desktop.company :as c]
            [clojure.string :as str]
            [clojure.test :refer [is deftest testing]]
            [datahike.api :as d]
            [geschichte.git.http :as http]
            [geschichte.git.http-backend :as backend]
            [geschichte.git.store :as store]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as git]
            [is.simm.desktop.git-sync :as sync]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.model-turn-test :as turns])
  (:import [java.io ByteArrayInputStream]
           [java.net URI]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- lower [headers]
  (into {} (map (fn [[k v]] [(str/lower-case k) v])) headers))

(defn- endpoint [objects]
  (let [handler (backend/handler objects {:authorize-push (constantly true)})]
    {:ref repo/default-branch :url "https://example.test/team.git"
     :send (fn [{:keys [method url headers body]}]
             (let [uri (URI. url)]
               (update (handler {:request-method method :uri (.getPath uri)
                                 :query-string (.getQuery uri) :headers (lower headers)
                                 :body (when body (ByteArrayInputStream. body))}) :headers lower)))}))

(defn- stores [f]
  (let [root (.toFile (Files/createTempDirectory "exchange-" (make-array FileAttribute 0)))]
    (try (files/with-stores root
           (fn [lookup]
             (let [remote (lookup (c/id))]
               (with-open [objects (store/open remote)]
                 (f (lookup (c/id)) remote (endpoint objects))))))
         (finally (run! io/delete-file (reverse (file-seq root)))))))

(defn- save! [conn path text]
  (files/save! conn "owner" {:command (str (random-uuid)) :basis (files/head conn)
                             :path path :text text}))

(defn- exchange [live remote direction & [expected]]
  (git/exchange! live remote {:actor "owner" :command (str (random-uuid))
                              :direction direction :expected expected}
                 (fn [checkpoint f] (is (= checkpoint (d/commit-id @live))) (f))))

(deftest authenticated-round-trip
  (stores
    (fn [live other endpoint]
      (let [credential (atom nil)
            remote (sync/destination (fn [k] (when (= k "SIMMIS_GIT_AUTH_TEST") @credential))
                                     {:url (:url endpoint) :branch (str/replace-first (:ref endpoint) "refs/heads/" "")
                                      :authorization-env "SIMMIS_GIT_AUTH_TEST" :push? true})]
        (with-redefs [http/send-http
                      (fn [request]
                        (is (some? @credential))
                        (is (= @credential (get-in request [:headers "Authorization"])))
                        ((:send endpoint) request))]
          (is (thrown? Exception ((:send remote) {})))
          (reset! credential "Basic synthetic-read")
          (save! other "Readme.md" "one")
          (let [preview (exchange live remote :pull)]
            (is (= :review (:status preview)))
            (is (= ["Readme.md"] (mapv :path (:changes preview))))
            (is (= "empty" (files/head live)))
            (is (= :adopted (:status (exchange live remote :pull preview)))))
          (is (= "one" (files/source live "Readme.md" (files/head live))))
          (is (= :current (:status (exchange live remote :pull))))
          (reset! credential "Basic synthetic-write")
          (save! live "Local.md" "two")
          (let [preview (exchange live remote :push)]
            (is (= :review (:status preview)))
            (is (= ["Local.md"] (mapv :path (:changes preview))))
            (is (nil? (repo/read other "Local.md")))
            (is (= :pushed (:status (exchange live remote :push preview)))))
          (is (= "two" (files/source other "Local.md" (files/head other))))
          (is (= :current (:status (exchange live remote :push)))))))))

(deftest divergent-and-stale
  (stores
    (fn [live other remote]
      (save! other "Shared.md" "base")
      (exchange live remote :pull (exchange live remote :pull))
      (save! live "Local.md" "mine")
      (save! other "Other.md" "theirs")
      (is (thrown? Exception (exchange live remote :push)))
      (let [review (exchange live remote :pull)]
        (is (= ["Other.md"] (mapv :path (:changes review))))
        (save! other "Other.md" "newer")
        (is (thrown-with-msg? Exception #"Review changed" (exchange live remote :pull review)))
        (is (nil? (repo/read live "Other.md"))))
      (exchange live remote :pull (exchange live remote :pull))
      (is (= 2 (count (:geschichte.commit/parents (repo/head-commit live)))))
      (is (= "newer" (files/source live "Other.md" (files/head live))))
      (let [review (exchange live remote :push)]
        (is (= ["Local.md"] (mapv :path (:changes review))))
        (is (= :pushed (:status (exchange live remote :push review)))))
      (save! live "Shared.md" "ours")
      (repo/commit-files! other {"Shared.md" (.getBytes "theirs" "UTF-8")} {:message "External edit"})
      (is (thrown-with-msg? Exception #"conflict" (exchange live remote :pull)))
      (is (= "ours" (files/source live "Shared.md" (files/head live)))))))

(deftest publish-to-empty-remote
  (stores
    (fn [live other remote]
      (save! live "Shared.md" "one")
      (let [review (exchange live remote :push)
            lost (update remote :send
                         (fn [send]
                           (fn [req]
                             (let [reply (send req)]
                               (if (= :post (:method req))
                                 (do (.close (:body reply)) (throw (ex-info "lost" {})))
                                 reply)))))]
        (is (= :unconfirmed (:status (exchange live lost :push review))))
        (is (= :current (:status (exchange live remote :push))))
        (is (= "one" (files/source other "Shared.md" (files/head other))))
        (save! live "Shared.md" "two")
        (is (= :pushed (:status (exchange live remote :push (exchange live remote :push)))))))))

(deftest operator-configuration
  (let [config {:url "https://example.test/vault.git" :branch "notes"
                :authorization-env "SIMMIS_GIT_AUTH_TEAM"}
        remote (sync/destination (constantly "Basic example") config)]
    (is (false? (:push? remote)))
    (is (= "refs/heads/notes" (:ref remote)))
    (is (not (str/includes? (pr-str remote) "Basic example")))
    (doseq [override [{:branch "bad..ref"} {:url "file:///tmp/vault"}
                      {:url "https://actor@example.test/repo"}
                      {:url "https://example.test/vault?token=example"}
                      {:authorization-env "OTHER"} {:push? "false"}]]
      (is (thrown? Exception (sync/destination identity (merge config override)))))))

(defn- github-client [live service]
  (let [lock (Object.)
        owner {:actor "owner" :generation 1}
        view #(sync/view service "team" owner nil live)
        submit (fn [args]
                 (locking lock
                   (try
                     (sync/submit! service (merge {:memory "team" :actor "owner" :command (c/id)} args)
                                   {:lock lock :authorize! (constantly owner)
                                    :lookup (constantly live) :notify! (fn [])})
                     (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
        run (fn [args]
              (is (:receipt (submit args)))
              (.get (.submit (:executor service) ^Runnable (fn [])) 45 java.util.concurrent.TimeUnit/SECONDS)
              (view))]
    {:owner owner :view view :submit submit :run run}))

(deftest public-github-import
  (stores
    (fn [live other endpoint]
      (save! other "Readme.md" "one")
      (sync/with-service nil
        (fn [service]
          (let [{:keys [owner view submit run]} (github-client live service)
                preview {:mode "github" :repository "https://github.com/example/project/"}
                calls (atom [])]
            (with-redefs [http/send-http
                          (fn [req]
                            (swap! calls conj (select-keys req [:url :headers]))
                            ((:send endpoint) req))]
              (doseq [url ["http://github.com/a/b" "https://github.com.example.org/a/b"
                           "https://name@github.com/a/b" "https://github.com/a/.."
                           "https://github.com/a/b?token=x" "https://github.com/a/b/tree/main"]]
                (is (= :invalid (submit (assoc preview :repository url)))))
              (is (= :invalid (submit (assoc preview :branch "bad..ref"))))
              (is (= :denied (submit {:mode "push"})))
              (is (empty? @calls))
              (let [p (run preview)]
                (is (= [:review "refs/heads/main" false] ((juxt :status :ref :push?) p)))
                (is (= "empty" (files/head live)))
                (is (= "one" (get-in (sync/view service "team" owner "Readme.md" live) [:detail :after])))
                (is (nil? (sync/view service "team" (assoc owner :generation 2) nil live)))
                (is (= :invalid (submit (assoc preview :mode "apply" :review (:review p)))))
                (is (nil? (run {:mode "discard" :review (:review p)}))))
              ;; Switching the default branch invalidates approval even if the tip did not move.
              (let [p (run preview)
                    fetch http/fetch!]
                (with-redefs [http/fetch! (fn [& args]
                                           (assoc-in (apply fetch args) [:refs 0 :attributes :symref-target] "refs/heads/other"))]
                  (is (= :stale (:reason (run {:mode "apply" :review (:review p)}))))
                  (is (= "empty" (files/head live)))))
              (let [p (run (assoc preview :branch "main"))]
                (save! other "Readme.md" "two")
                (is (= :stale (:reason (run {:mode "apply" :review (:review p)}))))
                (is (= "empty" (files/head live))))
              (let [p (run preview)
                    apply-cmd {:command (c/id) :mode "apply" :review (:review p)}]
                (is (= :adopted (:status (run apply-cmd))))
                (is (= "two" (files/source live "Readme.md" (files/head live))))
                (is (nil? (git/connection live)))
                (let [before (count @calls)]
                  (is (:receipt (submit apply-cmd)))
                  (is (= :stale (submit preview)))
                  (is (= :denied (submit {:mode "push"})))
                  (is (= before (count @calls)))))
              (is (seq @calls))
              (is (every? #(and (str/starts-with? (:url %) "https://github.com/example/project.git/")
                                (not (contains? (lower (:headers %)) "authorization"))) @calls)))))))))

(deftest connected-github-pulls
  (stores
    (fn [live other endpoint]
      (save! other "Readme.md" "one")
      (let [url "https://github.com/example/project.git"
            preview {:mode "github" :repository url :keep true}
            configured {"team" (assoc endpoint :push? true :send (fn [_] (throw (Exception. "Wrong remote"))))}]
        (with-redefs [http/send-http (fn [req]
                                       (is (str/starts-with? (:url req) (str url "/")))
                                       (is (nil? (get (lower (:headers req)) "authorization")))
                                       ((:send endpoint) req))]
          (sync/with-service nil
            (fn [service]
              (let [{:keys [submit run]} (github-client live service)
                    p (run preview)]
                (is (:keep p))
                (is (= :invalid (submit {:mode "apply" :review (:review p) :keep false})))
                (is (nil? (run {:mode "discard" :review (:review p)})))
                (is (nil? (git/connection live)))
                (let [p (run preview)
                      adopted (run {:mode "apply" :review (:review p)})]
                  (is (= :adopted (:status adopted)))
                  (is (= (:tip p) (:last-tip adopted)))
                  (is (uuid? (parse-uuid (:connection adopted))))))))
          ;; Recreate the worker with a writable operator remote. The saved public
          ;; branch still wins and the owner cannot use the operator's transport.
          (sync/with-service configured
            (fn [service]
              (let [{:keys [submit run view]} (github-client live service)
                    saved (view)]
                (is (= [:idle url "refs/heads/main" false] ((juxt :status :url :ref :push?) saved)))
                (is (= :denied (submit {:mode "push"})))
                (with-redefs [http/fetch! (fn [& _] (throw (Exception. "Unexpected pack")))]
                  (is (= :current (:status (run {:mode "pull"})))))
                (save! live "Local.md" "mine")
                (save! other "Readme.md" "two")
                (let [p (run {:mode "pull"})]
                  (is (= :review (:status p)))
                  (is (= (:last-tip saved) (:last-tip p)))
                  (is (= "one" (files/source live "Readme.md" (files/head live))))
                  (let [adopted (run {:mode "apply" :review (:review p)})]
                    (is (= :adopted (:status adopted)))
                    (is (= (:tip p) (:last-tip adopted)))
                    (is (not= (:connection saved) (:connection adopted)))
                    (is (= "two" (files/source live "Readme.md" (files/head live))))
                    (is (= "mine" (files/source live "Local.md" (files/head live))))
                    (is (= :stale (submit {:mode "disconnect" :connection (:connection saved)}))))))))
          (sync/with-service nil
            (fn [service]
              (let [{:keys [submit run view]} (github-client live service)
                    head (files/head live)
                    disconnect {:mode "disconnect" :connection (:connection (view)) :command (c/id)}]
                (stores
                  (fn [_ replacement remote]
                    (save! replacement "New.md" "unrelated history")
                    (with-redefs [http/send-http (:send remote)]
                      (is (= :rewritten (:reason (run {:mode "pull"})))))))
                (save! other "Readme.md" "three")
                (let [p (run {:mode "pull"})]
                  (is (= :review (:status p)))
                  (is (nil? (run disconnect)))
                  (is (:receipt (submit disconnect)))
                  (is (= :stale (submit {:mode "apply" :review (:review p)})))
                  (is (= :denied (submit {:mode "pull"})))
                  (is (= head (files/head live)))
                  (is (= "two" (files/source live "Readme.md" head))))))))))))

(deftest admitted-review
  (turns/with-composite
    (fn [open _]
      (open
        (fn [desk ask]
          (let [lookup (:file-conn desk)
                other (lookup c/other-memory)
                owner (-> (ask :rooms {}) :settings :personal :id)
                started (promise)
                resume (promise)]
            (save! other "Note.md" "source")
            (with-open [objects (store/open other)]
              (sync/with-service
                {c/memory (update (endpoint objects) :send
                          (fn [send] (fn [req] (deliver started true) (deref resume 5000 false) (send req))))}
                (fn [service]
                  (let [host (assoc desk :git-sync service)
                        call (partial ops/invoke! host owner)
                        gen (->> (:directory (call :rooms {})) (filter #(= c/room (:id %))) first :memories first :generation)
                        args {:room c/room :memory c/memory :generation gen}
                        status #(get (call :git-status args) :git)
                        request #(assoc args :mode % :command (str (random-uuid)))
                        submit #(call :git-sync %)
                        join! #(.get (.submit (:executor service) ^Runnable (fn [])) 45 java.util.concurrent.TimeUnit/SECONDS)]
                    (is (= :idle (:status (status))))
                    (is (= :denied (:error (ops/invoke! host (str (random-uuid)) :git-status args))))
                    (is (= :denied (:error (call :git-status (assoc args :room c/other-room)))))
                    (is (= :stale (:error (submit (assoc (request "pull") :generation (inc gen))))))
                    (is (= :invalid (:error (submit (assoc (request "github") :repository "https://github.com/example/project")))))
                    (is (= :denied (:error (submit (request "push")))))
                    (is (:receipt (submit (request "pull"))))
                    (is (deref started 5000 false))
                    (is (= :working (:status (status))))
                    (is (= :busy (:error (submit (request "pull")))))
                    (deliver resume true)
                    (join!)
                    (let [row (status)
                          review (:review row)
                          approve (assoc (request "apply") :review review)]
                      (is (= :review (:status row)))
                      (is (not (contains? (first (:changes row)) :after)))
                      (is (= "source" (get-in (call :git-status (assoc args :path "Note.md")) [:git :detail :after])))
                      (is (= :stale (:error (submit (assoc approve :review (str (random-uuid)))))))
                      (is (:receipt (submit (assoc (request "discard") :review review))))
                      (is (= :stale (:error (submit approve))))
                      (is (= "empty" (files/head (lookup c/memory)))))
                    (is (:receipt (submit (request "pull"))))
                    (join!)
                    (let [apply-cmd (assoc (request "apply") :review (:review (status)))]
                      (is (:receipt (submit apply-cmd)))
                      (is (= :conflict (:error (submit (assoc apply-cmd :mode "discard")))))
                      (join!)
                      (is (= :adopted (:status (status))))
                      (is (files/receipt (lookup c/memory) owner (:command apply-cmd)))
                      (is (:receipt (submit apply-cmd)))
                      (is (= :adopted (:status (status)))))))))))))))

(deftest revoked-during-approval
  (stores
    (fn [live other remote]
      (save! other "Note.md" "original")
      (let [grant (atom {:actor "owner" :generation 1})
            lock (Object.)
            callbacks {:lock lock :authorize! #(deref grant) :lookup (constantly live)
                       :notify! (fn [])}
            stop? (atom false)
            entered (promise)
            resume (promise)
            pause (fn [send]
                    (fn [req]
                      (when @stop?
                        (deliver entered true)
                        (deref resume 10000 false))
                      (send req)))]
        (sync/with-service {"team" (update remote :send pause)}
          (fn [service]
            (let [join! #(.get (.submit (:executor service) ^Runnable (fn [])) 45 java.util.concurrent.TimeUnit/SECONDS)
                  view #(sync/view service "team" % nil live)
                  submit #(locking lock
                            (sync/submit! service (merge {:memory "team" :actor "owner"
                                                          :command (str (random-uuid))} %) callbacks))
                  original @grant]
              (submit {:mode "pull"})
              (join!)
              (is (nil? (:review (view (assoc original :actor "other")))))
              (reset! stop? true)
              (submit {:mode "apply" :review (:review (view original))})
              (is (deref entered 10000 false))
              (locking lock (swap! grant update :generation inc))
              (deliver resume true)
              (join!)
              (is (= :denied (:reason (view original))))
              (is (= :idle (:status (view @grant))))
              (is (= "empty" (files/head live))))))))))

(deftest protected-records
  (stores
    (fn [live other remote]
      (doseq [[path body reason] [["Entities/00000000-0000-0000-0000-000000000001.md" "Just text" #"Unfit record"]
                                  ["Collections/People.edn" "{}" #"managed"]]]
        (repo/commit-files! other (assoc {"Note.md" (.getBytes "ordinary" "UTF-8")} path (.getBytes body "UTF-8"))
                            {:message "Typed edit"})
        (is (thrown-with-msg? Exception reason (exchange live remote :pull)))
        (is (= "empty" (files/head live)))))))

(deftest ordinary-code-repository
  (stores
    (fn [live other remote]
      (let [utf8 #(.getBytes ^String % "UTF-8")
            blob (byte-array [1 0 -1 2])
            code {"Cargo.toml" "[package]" "src/main.rs" "fn main() {}" "Makefile" "all:\n"
                  ".github/workflows/ci.yml" "on: push" "bin/run" "#!/bin/sh\n"
                  ;; Frontmatter for other programs, which is no YAML map.
                  "skills/slack.md" "---\nprovides: [:chat, :slack]\n---\n\n# Slack\n"
                  "site/list.md" "---\n- one\n---\nText\n" "site/rule.md" "---\nNo end\n"}]
        (repo/commit-files! other (assoc (update-vals code utf8)
                                         "fixtures/latin1.txt" (.getBytes "gr\u00fcn" "ISO-8859-1")
                                         "fixtures/trace" blob
                                         "data/long.csv" (byte-array (inc files/max-text-bytes) (byte 97)))
                            {:message "Import"})
        (let [review (exchange live remote :pull)
              row (into {} (map (juxt :path identity)) (:changes review))]
          (is (= 11 (count row)))
          (is (= "fn main() {}" (:after (row "src/main.rs"))))
          (doseq [path ["fixtures/latin1.txt" "fixtures/trace" "data/long.csv"]]
            (is (not (contains? (row path) :after)) path))
          (is (= :adopted (:status (exchange live remote :pull review)))))
        (let [head (files/head live)]
          (is (= code (into {} (map (fn [path] [path (files/source live path head)])) (keys code))))
          (is (nil? (files/source live "fixtures/trace" head)))
          (is (java.util.Arrays/equals blob ^bytes (repo/read live "fixtures/trace"))))
        (testing "text that stops being text is no deletion"
          (repo/commit-files! other {"src/main.rs" blob} {:message "Bytes"})
          (exchange live remote :pull (exchange live remote :pull))
          (is (java.util.Arrays/equals blob ^bytes (repo/read live "src/main.rs"))))
        (testing "a page that names itself has to say so readably"
          (repo/commit-files! other {"Page.md" (utf8 "---\nsimmis-id: [\n---\nText\n")} {:message "Broken"})
          (is (= :invalid (try (exchange live remote :pull) nil
                               (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))))))
