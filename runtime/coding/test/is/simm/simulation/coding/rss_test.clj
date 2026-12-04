(ns is.simm.simulation.coding.rss-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [datahike.api :as db]
            [datahike.versioning :as versioning]
            [dvergr.agent.roster :as roster]
            [dvergr.benchmarks.rss :as benchmark]
            [dvergr.catalog.workspace :as workspace]
            [dvergr.chat.agent :as chat-agent]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.discourse :as discourse]
            [dvergr.model.chat :as model-chat]
            [dvergr.model.providers :as providers]
            [dvergr.room.store.datahike :as store]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.simulation.coding.rss :as rss])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-room [config id f]
  (let [conn (db/connect config)]
    (try
      (let [room (discourse/make-room {:id id :ctx (ctx/world) :store (store/make conn)})]
        (try (f room) (finally (discourse/close-room! room))))
      (finally (db/release conn)))))

(defn- review-scripted-edit [source expected-reward]
  (let [dir (Files/createTempDirectory "simmis-rss-" (make-array FileAttribute 0))
        cfg {:store {:backend :file :id (random-uuid) :path (str (.resolve dir "store"))}
             :schema-flexibility :write :keep-history? false :max-string-length 0}
        team (roster/make-agent
              (roster/make-roster)
              {:id :control :tools #{:clojure-eval}
               :model-policy {:provider :test :model "scripted-rss"}
               :program {:kind :llm :auto-compact? false :max-model-steps 3}})
        code (str "(spit " (pr-str benchmark/source-path) " " (pr-str source) ")")
        calls (atom 0)
        chat (fn [_ _]
               (case (swap! calls inc)
                 1 {:content "" :tool-calls [{:id "edit-rss" :name "clojure_eval"
                                               :input {:code code}}]
                    :stop-reason :tool-use :usage {:input-tokens 5 :output-tokens 5}}
                 2 {:content "Saved the edit." :stop-reason :end-turn
                    :usage {:input-tokens 5 :output-tokens 5}}))]
    (db/create-database cfg)
    (try
      (let [repo (atom nil)
            id (try
                 (with-room cfg :owner
                   (fn [room]
                     (reset! repo (workspace/open-memory-workspace! room))
                     (workspace/seed! room {"/README" "Coding fixture"})
                     (with-redefs [providers/ensure-initialized! (constantly nil)
                                   chat-agent/messages->api-format (fn [messages _ _] messages)
                                   model-chat/chat chat]
                       (let [id (rss/evaluate! room team :control)]
                         (is (= #{:db} (versioning/branches @repo))
                             "the attempt discarded its workspace branch before returning the scorecard")
                         id))))
                 (finally
                   (when-let [conn @repo]
                     (let [repo-cfg (:config @conn)]
                       (try (db/release conn) (finally (db/delete-database repo-cfg)))))))]
        (is (= 2 @calls))
        (is (uuid? id))
        (is (nil? (with-room cfg :another #(rss/review % id))))
        (with-room cfg :owner
          (fn [room]
            (is (nil? (rss/review room (random-uuid))))
            (let [{:keys [entry trajectory diff]} (rss/review room id)
                  calls (mapcat :tool-uses (:messages trajectory))]
              (is (= [["edit-rss" "clojure_eval" code]]
                     (mapv (juxt :tool-use/id :tool-use/name
                                 (comp :code tool-schema/input-entity->args :tool-use/input))
                           calls)))
              (is (some #(= "edit-rss" (:tool-use-id %)) (:messages trajectory)))
              (is (some #(= "Saved the edit." (:content %)) (:messages trajectory)))
              (is (true? (:verdict? trajectory)))
              (is (= "complete" (:effects-status trajectory)))
              (is (= expected-reward (:reward entry) (:reward trajectory)))
              (if (pos? expected-reward)
                (do (is (seq (:checks trajectory)))
                    (is (every? true? (vals (:checks trajectory)))))
                (is (false? (get-in trajectory [:checks :evaluated?]))))
              (is (= :ok (:status diff)))
              (is (= source (:after diff)))
              (is (re-find #"defn discover-feeds" (:before diff)))))))
      (finally
        (db/delete-database cfg)
        (Files/deleteIfExists dir)))))

(deftest scripted-edits-can-be-reviewed-by-id-after-reopen
  (review-scripted-edit "nil" 0.0)
  (let [repaired (str/replace benchmark/original-source
                              #"(?s)\(if \(str/starts-with\? feed-url \"http\"\).*?feed-url\)\)\)"
                              "(str (.resolve (java.net.URI. url) feed-url))")]
    (is (not= benchmark/original-source repaired))
    (review-scripted-edit repaired 1.0)))
