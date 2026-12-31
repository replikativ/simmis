(ns is.simm.desktop.acceptance-test
  "Accepting a proposal, against the model of it in formal/."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.schema.managed :as managed]
            [simmis.model :as model]))

(defn- save! [conn path text]
  (files/save! conn "owner" {:command (c/id) :basis (files/head conn) :path path :text text}))
(defn- text [conn path] (:text (files/document conn {:path path})))
(defn- reason [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- with-memory
  "Call `f` with a Memory, a service for its proposals and a function that
   proposes a text for a path, also as the next version of a proposal."
  [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "acceptance" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [live]
          (branches/with-service (constantly live) []
            (fn [service]
              (f live service
                 (fn [path text & [{:keys [id tip]}]]
                   (branches/propose! service c/memory "agent"
                                      (merge {:id (random-uuid) :files {path (files/write-bytes path text)}
                                              :title "Change" :message "Change" :branch "change"
                                              :author (files/author live "agent")}
                                             (if id
                                               {:proposal id :from {:oid tip} :onto (files/head live)}
                                               {:from {:revision (files/head live)}})))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(defn- allowed? "What the model says about opaque identities, by which of them are equal."
  [open? may? tip seen base live]
  (let [token (zipmap (distinct [tip seen base live]) (range))]
    (model/accept-cut open? may? (token tip) (token seen) (token base) (token live))))

(defn- accept!
  "Accept the version `seen`. In each attempt the model decides what the fence
   may publish. `meanwhile` changes the Memory during the first one."
  [live service {:keys [id tip]} seen may? meanwhile]
  (let [open? (= :open (:status (branches/row service c/memory id)))
        attempts (atom 0)
        before (files/head live)
        outcome (reason #(branches/accept!
                          service c/memory "owner" id seen "Accept"
                          (fn [publish!]
                            (let [base (d/commit-id @live)]
                              (when (= 1 (swap! attempts inc)) (meanwhile))
                              (let [expected (allowed? open? may? tip seen base (d/commit-id @live))]
                                (when-not may? (throw (ex-info "denied" {:reason :denied})))
                                (let [published? (boolean (publish!))]
                                  (is (= expected published?))
                                  published?))))))]
    {:outcome outcome :attempts @attempts :changed? (not= before (files/head live))}))

(deftest acceptance-conformance
  (doseq [newer? [false true] may? [true false] moved [:not :before :during]]
    (testing (pr-str {:newer-version newer? :may may? :memory-moved moved})
      (with-memory
        (fn [live service propose!]
          (save! live "A.md" "base")
          (let [{seen :tip :as proposal} (propose! "A.md" "proposed")
                proposal (if newer? (propose! "A.md" "proposed later" proposal) proposal)
                other #(save! live "B.md" "elsewhere")
                _ (when (= :before moved) (other))
                {:keys [outcome attempts changed?]} (accept! live service proposal seen may? (if (= :during moved) other (constantly nil)))
                accepted? (and may? (not newer?))]
            (is (= (cond newer? :stale (not may?) :denied) outcome))
            (is (= (cond newer? 0 (and may? (= :during moved)) 2 :else 1) attempts) "a merge that came too late is made again")
            (is (= (or accepted? (and (= :during moved) (not newer?))) changed?))
            (is (= (if accepted? "proposed" "base") (text live "A.md")))
            (is (= (if accepted? :accepted :open) (:status (branches/row service c/memory (:id proposal)))))
            (is (= accepted? (files/receipt live "owner" (str (:id proposal)))))
            (when (and (not= :not moved) (or (= :before moved) (not newer?)))
              (is (= "elsewhere" (text live "B.md")) "what changed elsewhere stays"))
            (when accepted?
              ;; The receipt, the commit, its links and search appear in one state.
              (is (= #{[(parse-uuid (files/head live)) "A.md"]}
                     (d/q '[:find ?commit ?path :in $ ?command
                            :where [?r :file-save/id ?command]
                                   [?r :file-save/published ?commit ?tx]
                                   [?page :kg/content _ ?tx]
                                   [?page :kg/page ?path]]
                          @live (parse-uuid (str (:id proposal))))))
              (testing "a second time it changes nothing"
                (is (= {:outcome nil :attempts 0 :changed? false}
                       (accept! live service proposal seen may? (constantly nil))))
                (is (= :decided (reason #(branches/accept! service c/memory "other" (:id proposal) seen "Accept" (fn [f] (f)))))))
              (testing "and it cannot be rejected any more"
                (is (= :decided (reason #(branches/close! service c/memory "owner" (:id proposal) seen :rejected (fn [f] (f))))))))))))))

(deftest a-commit-its-records-links-and-search-appear-together
  (with-memory
    (fn [live service propose!]
      (coll/write! live "owner" {:op :install-crm :memory c/memory :command (c/id) :basis (files/head live) :path managed/path})
      (let [{:keys [ids] :as definition} (managed/read-definition live (files/head live))
            names #(mapv :title (get-in (coll/browse live {:path managed/path :as-type "person"}) [:document :domain :table :rows]))
            page (managed/page-text definition "Staff/Olga.md" nil (random-uuid)
                                    {:roles #{(ids :person)} :values {(ids :party/name) "Olga"} :body "See [[Plan]]"})
            {:keys [tip] :as proposal} (propose! "Staff/Olga.md" page)
            before (d/commit-id @live)
            accept! #(:outcome (accept! live service proposal tip true (constantly nil)))]
        ;; It fails after the commit was made aside, and before it is published.
        (with-redefs [kg/changes (fn [& _] (throw (ex-info "Fault" {:reason :fault})))]
          (is (= :fault (accept!))))
        (is (= before (d/commit-id @live)))
        (is (not (files/receipt live "owner" (str (:id proposal)))))
        (is (empty? (names)))
        (is (nil? (accept!)))
        (is (= ["Olga"] (names)))
        ;; A name of hexadecimal digits would sometimes match the ids in the schema.
        (is (= ["Staff/Olga.md"] (mapv :path (:files (files/search live ["olga"] nil)))))))))

(deftest a-run-that-started-empty-needs-independent-additions
  (with-memory
    (fn [live service _]
      (save! live "Lane.md" "human")
      (save! live "Stops/West.md" "human")
      (let [head (files/head live)
            addition (files/write-bytes "Bus.md" "bus")
            change {:basis "empty" :before (atom @live)}
            submit (fn [basis files]
                     (branches/propose! service c/memory "agent"
                                        {:run (c/id) :from {:revision basis} :files files
                                         :message "Plan" :branch "plan" :author (files/author live "agent")}))
            propose (fn [writes]
                      (submit (memory-fs/first-proposal-basis change writes) writes))]
        (doseq [edits [{"Lane.md" addition}
                       {"Lane.md/Plan.md" addition}
                       {"Stops" addition}
                       {"Absent.md" nil}]]
          (is (= :stale (reason #(propose (assoc edits "Bus.md" addition))))))
        (testing "a Run ID alone cannot advance a stale proposal"
          (is (= :stale (reason #(submit "empty" {"Bus.md" addition})))))
        (testing "a missing tree is not evidence that the paths are free"
          (with-redefs [repo/tree-at (constantly nil)]
            (is (= :stale (reason #(propose {"Bus.md" addition}))))))
        (is (empty? (branches/listing service c/memory)))
        (is (= head (files/head live)))
        (is (= "human" (text live "Lane.md")))
        (is (= "human" (text live "Stops/West.md")))
        (testing "the model still governs publication when the Memory moves again"
          (save! live "Lane.md" "before review")
          (let [{:keys [tip] :as proposal} (propose {"Bus.md" addition
                                                     "Stops/East.md" (files/write-bytes "Stops/East.md" "east")})]
            (is (= head (:base proposal)) "the proposal names the exact tree checked")
            (is (= {:outcome :denied :attempts 1 :changed? false}
                   (accept! live service proposal tip false (constantly nil))))
            (is (= {:outcome nil :attempts 2 :changed? true}
                   (accept! live service proposal tip true #(save! live "Lane.md" "changed again"))))
            (is (= ["bus" "east" "human" "changed again"]
                   (mapv #(text live %) ["Bus.md" "Stops/East.md" "Stops/West.md" "Lane.md"])))))))))
