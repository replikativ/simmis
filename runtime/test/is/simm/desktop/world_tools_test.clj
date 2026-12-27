(ns is.simm.desktop.world-tools-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.media.vision :as vision]
            [dvergr.model.registry :as registry]
            [dvergr.tools :as tools]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.desktop.worlds :as worlds]
            [muschel.fs.virtual :as virtual])
  (:import [java.awt.image BufferedImage]
           [java.io ByteArrayOutputStream]
           [javax.imageio ImageIO]))

(def guide (:content ((:execute world-tools/tool) {} {})))
(defn- example [language] (second (re-find (re-pattern (str "(?s)```" language "\n(.*?)```")) guide)))

(defn- rules [& body] (str "(ns a)\n(defn init [_] {:n 1})\n" (str/join "\n" body)))

(deftest the-example-of-the-guide-works
  (let [{:keys [frames metrics seconds] :as ran}
        (worlds/trial (example "clojure") {:seconds 20 :inputs [{:at 5 :value {:type "bread" :x 3 :z 3}}]})]
    (is (not (:failure ran)))
    (is (:repeatable? ran))
    (is (= 20.0 seconds))
    (is (= [0 1] (map #(get % "Eaten") ((juxt first last) metrics))) "somebody threw bread")
    (is (= 3 (count frames)))
    (is (= ran (assoc (worlds/trial (example "clojure") {:seconds 20 :inputs [{:at 5 :value {:type "bread" :x 3 :z 3}}]})
                      :step-ms (:step-ms ran)))
        "and the same happens again")))

(deftest a-trial-says-what-is-wrong-and-where
  (let [failure #(:failure (worlds/trial % {:seconds 5}))]
    (is (= [:load 4] ((juxt :in :line) (failure (rules "(defn step [s i c]" "  (foo s))")))))
    (is (= [:load 3] ((juxt :in :line) (failure (rules "(defn step [s i c]")))))
    (is (= {:in :step :message "Divide by zero" :line 4 :second 0.5}
           (select-keys (failure (rules "(defn step [s i {:keys [tick]}]" " (update s :n / (- 6 tick)))")) [:in :message :line :second])))
    (is (= "The rules define no function step" (:message (failure (rules)))))
    (is (re-find #"rand" (:message (failure (rules "(defn step [s i c] (assoc s :n (rand)))")))) "a run could not be repeated")
    (is (re-find #"longer than" (:message (failure (rules "(defn step [s i c] (loop [] (recur)))")))))
    (is (= "StackOverflowError" (:message (failure (rules "(defn f [x] (inc (f x)))" "(defn step [s i c] (f 1))")))))
    (doseq [view ["{:f inc}" "{:x (/ 1.0 0.0)}" "{:x (atom 1)}"]]
      (is (= :view (:in (failure (rules "(defn step [s i c] s)" (str "(defn view [s] " view ")"))))) view))
    (is (= [:save true] (let [{:keys [in message]} (failure (rules "(defn step [s i c] (assoc s :f inc))"))]
                          [in (boolean (re-find #"Use only plain data" message))])))
    (is (false? (:repeatable? (worlds/trial (rules "(def n (atom 0))" "(defn step [s i c] (assoc s :n (swap! n inc)))") {:seconds 5}))))))

(defn- png ^bytes [draw?]
  (let [image (BufferedImage. 200 100 BufferedImage/TYPE_INT_RGB) out (ByteArrayOutputStream.)]
    (when draw? (doto (.createGraphics image) (.fillRect 20 20 60 60)))
    (ImageIO/write image "png" out)
    (.toByteArray out)))

(defn- with-tool
  "Call `f` with a function that tries a world as a Run would, and what the
   camera got."
  [camera f & {:keys [rules] :or {rules (example "clojure")}}]
  (world-tools/register!)
  (let [filesystem (virtual/make {"/memories/m/pond.model.clj" rules "/memories/m/pond.scene.js" (example "js")})
        previous @world-tools/camera
        jobs (atom [])
        ctx {:filesystem filesystem :cwd "/memories/m" :actor :ada :model-policy {:model "claude-code-sonnet-5-6"}
             :tools (tools/normalize-tools #{world-tools/tool-key})}]
    (reset! world-tools/camera (when camera (fn [job] (swap! jobs conj job) (camera job))))
    (try (f (fn [input]
              (let [{:keys [type content error]} (tools/execute "simmis_world" input ctx)]
                (if (= :success type) (edn/read-string {:default (fn [_ v] v)} content) error)))
            jobs)
         (finally (reset! world-tools/camera previous)))))

(deftest an-agent-tries-its-draft
  (with-tool (fn [_] {:png (png true) :problems ["A warning"]})
    (fn [attempt! jobs]
      (let [{:keys [rules scene]} (attempt! {"path" "pond.scene.js" "seconds" 3 "from" "[1, 2, 3]" "inputs" "[{\"at\": 1, \"value\": {\"type\": \"bread\", \"x\": 40, \"z\": 0}}]"})]
        (is (= 3.0 (:seconds rules)))
        (is (= [[40 0]] (:bread (:shows rules))) "thrown where no duck gets in time")
        (is (nil? (:frames rules)) "they are for the camera")
        (is (= {:drawn? true :problems ["A warning"]} scene))
        (is (= [(example "js") 3 [1 2 3]] ((juxt :code (comp count :frames) :from) (first @jobs)))))
      (is (= 3.0 (get-in (attempt! {:path "/memories/m/pond.model.clj" :seconds 3}) [:rules :seconds])))
      (testing "mistakes in the call are answered, not thrown"
        (is (re-find #"no file" (attempt! {:path "lake.model.clj"})))
        (is (re-find #"must end in" (attempt! {:path "pond.md"})))
        (is (re-find #"seconds" (attempt! {:path "pond.model.clj" :seconds 100000})))
        (is (re-find #"inputs" (attempt! {:path "pond.model.clj" :inputs "[{\"value\": {}}]"})))
        (is (re-find #"inputs" (attempt! {:path "pond.model.clj" :inputs "at 5 bread"})))
        (is (re-find #"from" (attempt! {:path "pond.model.clj" :from "[1, 2]"})))
        (is (string? (attempt! {:path "/../../etc/passwd.model.clj"})))))))

(deftest an-agent-tries-something-in-a-simulation-of-the-room
  (let [service (worlds/service nil) run (random-uuid)
        text (atom (example "clojure")) asked (atom [])
        token (world-tools/bind! (fn [{:keys [actor]} memory path]
                                   (swap! asked conj [actor memory path])
                                   (if (= memory "secret") (throw (ex-info "denied" {:reason :denied}))
                                       {:service service :key [(str run) memory 1 path] :text @text :name "mira" :actor "m1" :run run})))
        call {:path "pond.scene.js" :title "More bread" :seconds 20
              :inputs "[{\"at\": 0, \"value\": {\"type\": \"bread\", \"x\": 3, \"z\": 3}}]"}]
    (try
      (with-tool nil
        (fn [_ _]
          (let [ctx {:filesystem (virtual/make {"/memories/m/pond.model.clj" (example "clojure") "/memories/m/pond.scene.js" ""})
                     :cwd "/memories/m" :actor :ada :tools (tools/normalize-tools world-tools/tool-keys)}
                attempt! (fn [& [changes]]
                           (let [{:keys [type content error]} (tools/execute "simmis_simulation" (merge call changes) ctx)]
                             (if (= :success type) (edn/read-string content) error)))
                {:keys [id with without]} (attempt!)]
            (is (= 1 id))
            (is (= [1 0] (map #(get (peek %) "Eaten") [with without])))
            (is (= [:ada "m" "pond.model.clj"] (first @asked)))
            (is (= [{:title "More bread" :memory "m" :generation 1 :path "pond.scene.js" :copy 1 :from 0.0 :seconds 20.0
                     :with {"Eaten" 1} :without {"Eaten" 0}}]
                   (world-tools/tried run)))
            (testing "mistakes are answered"
              (doseq [[pattern changes] [[#"title" {:title " "}] [#"nothing is different" {:inputs "[]"}] [#"before seconds" {:seconds 1 :inputs "[{\"at\": 5, \"value\": {}}]"}]
                                         [#"no copy 7" {:copy 7}] [#"of a Memory" {:path "/tmp/pond.model.clj"}]
                                         [#"Refused: denied" {:path "/memories/secret/pond.model.clj"}]]]
                (is (re-find pattern (str (attempt! changes))))))
            (testing "a draft of the rules is not what people have"
              (reset! text (str (example "clojure") "\n"))
              (is (re-find #"other rules" (attempt!)))
              (reset! text nil)
              (is (re-find #"once your proposal is accepted" (attempt!))))
            (is (= 1 (count (world-tools/tried run))))
            (world-tools/forget! run)
            (is (nil? (world-tools/tried run))))))
      (finally (world-tools/unbind! token) (worlds/close! service)))))

(deftest a-model-sees-its-earlier-calls-as-they-were
  (let [input {:path "a.model.clj" :seconds 3.0 :question "?" :from "[0, 9, 0]"
               :inputs "[{\"at\": 5, \"value\": {\"type\": \"bread\"}}]"}]
    (is (= input (tool-schema/input-entity->args (tool-schema/tool-input->entity world-tools/tool input))))))

(deftest a-picture-is-looked-at-only-when-asked
  (let [asked (atom [])]
    (with-redefs [vision/describe (fn [_ mime opts] (swap! asked conj [mime (:model opts) (:prompt opts)]) "Twelve ducks.")
                  registry/supports? (fn [_ capability] (= :vision capability))]
      (with-tool (fn [_] {:png (png true) :html-text "Feed ducks"})
        (fn [attempt! _]
          (let [scene (:scene (attempt! {:path "pond.model.clj" :seconds 2}))]
            (is (= "Feed ducks" (:html-text scene)))
            (is (nil? (:seen scene))))
          (is (empty? @asked))
          (is (= "Twelve ducks." (:seen (:scene (attempt! {:path "pond.model.clj" :seconds 2 :question "How many ducks?"})))))
          (let [[[mime model prompt]] @asked]
            (is (= ["image/png" "claude-code-sonnet-5-6"] [mime model]))
            (is (str/ends-with? prompt "How many ducks?"))))))
    (with-redefs [registry/supports? (constantly false)]
      (with-tool (fn [_] {:png (png true)})
        (fn [attempt! _]
          (is (:unseen (:scene (attempt! {:path "pond.model.clj" :seconds 2 :question "How many ducks?"})))))))))

(deftest it-works-without-a-picture
  (with-tool nil
    (fn [attempt! _]
      (is (re-find #"no browser" (first (get-in (attempt! {:path "pond.model.clj" :seconds 2}) [:scene :problems]))))))
  (with-tool (fn [_] (throw (AssertionError. "nothing to draw")))
    (fn [attempt! _] (is (get-in (attempt! {:path "pond.model.clj"}) [:rules :failure])))
    :rules "(ns pond)")
  (with-tool (fn [_] {:png (png false)})
    (fn [attempt! _] (is (false? (get-in (attempt! {:path "pond.model.clj" :seconds 2}) [:scene :drawn?])) "an empty picture"))))
