(ns is.simm.desktop.world-tools-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.chat.tool-schema :as tool-schema]
            [dvergr.media.vision :as vision]
            [dvergr.model.registry :as registry]
            [dvergr.sandbox :as sandbox]
            [dvergr.tools :as tools]
            [is.simm.desktop.library :as library]
            [is.simm.presentation :as ui]
            [is.simm.desktop.scene-assets :as assets]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.desktop.worlds :as worlds]
            [jsonista.core :as json]
            [muschel.fs.virtual :as virtual]
            [sci.core :as sci])
  (:import [java.awt.image BufferedImage]
           [java.io ByteArrayInputStream ByteArrayOutputStream]
           [javax.imageio ImageIO]))

(def guide (:content ((:execute world-tools/tool) {} {})))
(defn- example [language] (second (re-find (re-pattern (str "(?s)```" language "\n(.*?)```")) guide)))

(defn- rules [& body] (str "(ns a)\n(defn init [_] {:n 1})\n" (str/join "\n" body)))

(deftest the-example-of-the-guide-works
  (let [{:keys [frames metrics seconds] :as ran}
        (worlds/trial (example "clojure") {:seconds 20 :inputs [{:at 5 :value {:type "bread" :x 3 :z 3}}]})]
    (is (not (:failure ran)))
    (is (not (contains? ran :repeatable?)))
    (is (= 8 (:checked-steps ran)))
    (is (nil? (:step-mismatch ran)))
    (is (= 7 (:seed ran)))
    (is (every? string? ((juxt :model-id :input-id) ran)))
    (is (= 20.0 seconds))
    (is (= [0 1] (map #(get % "Eaten") ((juxt first last) metrics))) "somebody threw bread")
    (is (= 3 (count frames)))
    (is (= ran (assoc (worlds/trial (example "clojure") {:seconds 20 :inputs [{:at 5 :value {:type "bread" :x 3 :z 3}}]})
                      :step-ms (:step-ms ran)))
        "and the same happens again")))

(deftest results-describe-the-frame-without-rounding-the-model
  (let [program (rules "(defn step [s _ _] s)"
                       "(defn view [_] {:metrics {:wait 11.799999999999997 \"open\" 0}})")
        declare! #(str program "\n(def simmis-interface " (pr-str %) ")")
        spec {:metrics {:wait {:label "Bus wait" :unit "s" :decimals 1}
                        "open" {:format :boolean :group "Traffic"}}
              :summary [:wait "open"]}
        decorated (declare! spec)
        trial #(worlds/trial % {:seconds 1})
        frame #(json/read-value (peek (:frames %)))
        with (trial decorated)
        without (trial program)]
    (is (= ["wait" "open"] (get-in (frame with) ["interface" "summary"])))
    (is (= (frame without) (dissoc (frame with) "interface")))
    (is (= (:metrics without) (:metrics with)))
    (is (= {"wait" 11.799999999999997 "open" 0.0}
           (worlds/sample program 7 1 nil)
           (:metrics (worlds/verified-sample decorated 7 1 nil))))
    (doseq [invalid [(assoc spec :script "no")
                     (assoc spec :summary [:wait "wait"])
                     (assoc spec :summary [:missing])
                     (assoc spec :compare [:wait :open])
                     (assoc-in spec [:metrics "wait"] {})
                     (assoc-in spec [:metrics :wait :decimals] 9)
                     (assoc-in spec [:metrics :wait :format] :boolean)
                     (assoc-in spec [:metrics "open" :label] (apply str (repeat 81 "a")))]]
      (let [failure (:failure (trial (declare! invalid)))]
        (is (= :load (:in failure)))
        (is (str/includes? (:message failure) "simmis-interface"))))))

(deftest one-report-in-a-run-and-a-public-frame
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
        guide (:value (sandbox/eval-code ctx "(require '[simmis.ui :as ui]) (ui/guide)"))
        reading (second (re-find #"(?s)```clojure\n(\(defn reading .*?)\n```" guide))
        preview (:value (sandbox/eval-code ctx (str reading "(ui/compose (reading 12))")))
        run #(worlds/trial (rules reading "(defn step [s _ _] s)"
                                  (str "(defn view [s] (assoc s :simmis-report " % "))")) {:seconds 1})
        frame (json/read-value (peek (:frames (run "(reading 12)"))))]
    (is (str/includes? guide "simmis.ui/show"))
    (is (= (ui/compose [[:card "Dock" [["Waiting" "12 pallets"]]]
                        [:table ["Stage" "Pallets"] [["Waiting" 12] ["Shipped" nil]]]
                        [:bars ["Stage" "Pallets"] [["Waiting" 12]]]]) preview))
    (is (= (json/read-value (json/write-value-as-string preview)) (get frame "report")))
    (is (= {"n" 1} (get frame "state")))
    (is (nil? (get frame "interface")))
    (doseq [bad ["nil" "[[:button inc []]]" "[[:table [\"A\"] [[inc]]]]" "(vec (repeat 7 (first (reading 12))))"]]
      (is (= :view (get-in (run bad) [:failure :in])) bad))))

(deftest preview-the-opening-frame-before-any-step
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
        text (rules "(defn step [s _ _] (update s :n inc))"
                    "(defn view [s] {:simmis-report [[:table [\"Count\"] [[(:n s)]]]]})")
        preview (:value (sandbox/eval-code ctx (str "(require '[simmis.simulation :as sim])"
                                                    "(sim/trial " (pr-str text) " {:seconds 0})")))
        frame (json/read-value (first (:frames preview)))]
    (is (= [0 1 0 [[1]]]
           [(:checked-steps preview) (count (:frames preview)) (get frame "tick")
            (get-in frame ["report" "items" 0 "rows"])]))
    (is (thrown-with-msg? Exception #"precedes all inputs"
                          (world-tools/trial text {:seconds 0 :inputs "[{\"at\":0,\"value\":{}}]"})))
    (doseq [seconds [-1 0.5 601]]
      (is (thrown? Exception (world-tools/trial text {:seconds seconds}))))))

(deftest an-input-is-the-same-event-in-a-run-and-a-batch
  (let [ctx (sandbox/create-base-ctx)
        program (rules "(defn step [s inputs _]
                          (reduce (fn [s {:keys [type value]}]
                                    (if (and (= type \"n\") (integer? value) (<= 0 value 10))
                                      (assoc s :n value) s)) s inputs))"
                       "(defn view [s] (assoc s :metrics s))")
        field {:id :n :type :integer :label "Number" :min 0 :max 10}
        model #(str program "\n(def simmis-interface {:inputs " (pr-str %) "})")
        text (model [field {:id :bay :label "Stop" :type :choice :choices [0 1]}
                     {:id :ratio :label "Share" :type :decimal :min 0.0 :max 1}
                     {:id :open :label "Open" :type :boolean}])
        event {:at 0 :value {:type "n" :value 0}}
        _ (library/inject! ctx nil)
        {:keys [value error]} (sandbox/eval-code ctx
                                (str "(require '[simmis.simulation :as sim])"
                                     "(sim/trial " (pr-str text) " {:seconds 1 :inputs "
                                     (pr-str (json/write-value-as-string [event])) "})"))
        frame (json/read-value (peek (:frames value)))]
    (is (nil? error))
    (is (= ["n" "bay" "ratio" "open"] (mapv :id (get-in value [:interface :inputs]))
           (mapv #(get % "id") (get-in frame ["interface" "inputs"]))))
    (is (= {:id "n" :kind "integer" :label "Number" :required true :min 0 :max 10}
           (first (get-in value [:interface :inputs]))))
    (is (= (:model-id value) (get frame "modelId")))
    (is (= 0 (get-in frame ["state" "n"])))
    (is (= {"n" 0.0} (:metrics (worlds/verified-sample text 7 1 [event]))
           (worlds/sample program 7 1 [event])))
    (is (= {"n" 1.0} (worlds/sample text 7 1 [(assoc-in event [:value :value] 11)])))
    (doseq [bad [[] [field (assoc field :id "n")] (vec (repeat 17 field))
                 [(assoc field :max 0)] [(assoc field :max 9007199254740992)]
                 [(assoc field :type :decimal :max ##Inf)] [(assoc field :on-click "no")]
                 [{:id :n :label "N" :type :choice :choices [1 "1"]}]
                 [{:id :n :label "N" :type :choice :choices ["a" "a"]}]]]
      (is (= :load (get-in (worlds/trial (model bad) {:seconds 1}) [:failure :in]))))))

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
    (is (empty? (select-keys (worlds/trial (rules) {:seconds 5}) [:repeatable? :step-mismatch])))
    (is (= 1 (:step-mismatch (worlds/trial (rules "(def n (atom 0))" "(defn step [s i c] (assoc s :n (swap! n inc)))") {:seconds 5}))))))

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

(deftest a-scene-declares-bounded-local-media
  (let [asked (atom [])
        read! (fn [path] (swap! asked conj path) (.getBytes "ab"))
        load! #(assets/bundle "a/park" % read!)]
    (is (nil? (load! "export default function(){}")))
    (doseq [bad ["../photo.png" "/photo.png" "sub//a.glb" "note.md" "https://host/x.jpg" "dir\\file.wav"]]
      (is (:problem (load! (str "// @asset " bad)))))
    (is (empty? @asked))
    (is (= {:items [["bus/a.glb" "model/gltf-binary" "YWI="]]}
           (load! "// @asset bus/a.glb\n// @asset bus/a.glb")))
    (is (= ["a/park.assets/bus/a.glb"] @asked))
    (is (:problem (load! (str/join "\n" (map #(str "// @asset " % ".ogg") (range 33))))))
    (with-redefs [assets/max-size 1]
      (is (:problem (load! "// @asset a.glb"))))
    (with-redefs [assets/max-total 3]
      (let [r (load! "// @asset a.glb\n// @asset b.glb")]
        (is (:problem r))
        (is (nil? (:items r)))))))

(deftest a-camera-reads-the-runs-own-media
  (let [path "/memories/m/pond.scene.js"
        ctx {:filesystem (virtual/make {path "// @asset s.ogg" "/memories/m/pond.assets/s.ogg" "test"
                                        "/memories/m/pond.model.clj" (example "clojure")})
             :cwd "/memories/m"}
        seen (atom nil)]
    (with-redefs [world-tools/camera (atom (fn [job] (reset! seen (:assets job)) {:png (png true)}))]
      (#'world-tools/attempt! {:path "pond.scene.js" :seconds 1} ctx)
      (is (= [["s.ogg" "audio/ogg" "dGVzdA=="]] (:items @seen))))))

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
                                       {:service service :key [(str run) memory 1 path] :text @text :name "mira" :actor "m1" :run run
                                        :revision "published" :present? #{"pond.scene.js" "feed.action.clj"}})))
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
                                         [#"batch requires a pinned playtest" {:seed 7}]
                                         [#"no copy 7" {:copy 7}] [#"of a Memory" {:path "/tmp/pond.model.clj"}]
                                         [#"Refused: denied" {:path "/memories/secret/pond.model.clj"}]]]
                (is (re-find pattern (str (attempt! changes))))))
            (testing "only one initial action from the published Memory can start a draft"
              (let [feed {:at 0 :value {:action "feed.action.clj" :inputs {:amount 1}}}]
                (doseq [[from inputs] [["now" [feed]]
                                       ["start" [(assoc feed :at 1)]]
                                       ["start" [feed feed]]
                                       ["start" [(assoc-in feed [:value :action] "missing.action.clj")]]
                                       ["start" [(assoc-in feed [:value :inputs :amount] [1])]]]]
                  (let [result (attempt! {:from from :inputs (json/write-value-as-string inputs)})]
                    (is (:id result) (pr-str result))
                    (is (nil? (:decision (peek (world-tools/tried run)))))))))
            (testing "a draft of the rules is not what people have"
              (reset! text (str (example "clojure") "\n"))
              (is (re-find #"other rules" (attempt!)))
              (reset! text nil)
              (is (re-find #"once your proposal is accepted" (attempt!))))
            (is (= 5 (count (world-tools/tried run))))
            (world-tools/forget! run)
            (is (nil? (world-tools/tried run))))))
      (finally (world-tools/unbind! token) (worlds/close! service)))))

(deftest observing-a-copy-reads-only-its-public-view
  (world-tools/register!)
  (let [service (worlds/service nil) run (random-uuid)
        code (rules "(defn step [s inputs _] (update s :n + (count inputs)))"
                    "(defn view [s] {:flags [(:n s)] :on false :empty nil :large (vec (range 2000))
                                     :simmis-report [[:table [\"Count\"] [[(:n s)]]]]})")
        published (atom code)
        pin {:proposal (str (random-uuid)) :version 2 :tip (apply str (repeat 40 "a"))}
        token (world-tools/bind!
               (fn [{:keys [playtest]} memory path]
                 (when-not (= "m" memory) (throw (ex-info "denied" {:reason :denied})))
                 (let [key [(str run) memory 1 path]]
                   (merge {:service service :name "mira" :actor "m1" :run run}
                          (if (= pin playtest)
                            {:key (into key [:playtest (:proposal pin) (:version pin) (:tip pin)])
                             :text (str/replace code "{:n 1}" "{:n 8}") :code "version two"
                             :load-assets (fn [] {:items [["p.png" "image/png" "YQ=="]]})}
                            {:key key :text @published})))))
        ctx {:filesystem (virtual/make {"/memories/m/lab.model.clj" code "/memories/m/lab.scene.js" "draft scene"})
             :cwd "/memories/m" :actor :ada :tools (tools/normalize-tools world-tools/tool-keys)}
        input {:path "lab.scene.js" :observe "[\"flags\",\"on\",\"empty\",\"n\"]"}
        call (fn [m]
               (let [{:keys [type content error]} (tools/execute "simmis_simulation" m ctx)]
                 (if (= :success type) (edn/read-string content) error)))
        observe #(call (merge input %))]
    (try
      (is (= {:copy 0 :tick 0 :hz worlds/hz :view {"flags" [1] "on" false "empty" nil} :missing ["n"]}
             (observe {})))
      (is (= [[1]] (get-in (observe {:observe "[\"simmis-report\"]"})
                           [:view "simmis-report" "items" 0 "rows"])))
      (is (nil? (world-tools/tried run)))
      (is (= 1 (:id (call {:path "lab.model.clj" :title "Add one" :seconds 1
                           :inputs "[{\"at\":0,\"value\":{}}]"}))))
      (testing "the camera sees the same tick through the workspace scene, without other viewers"
        (let [jobs (atom [])]
          (with-redefs [world-tools/camera (atom (fn [job] (swap! jobs conj job) {:png (png true) :html-text "Hello"}))]
            (is (= [2] (get-in (observe {:copy 1}) [:view "flags"])))
            (is (empty? @jobs))
            (let [result (observe {:copy 1 :picture true})
                  [{:keys [code frames]}] @jobs
                  frame (json/read-value (first frames) json/keyword-keys-object-mapper)]
              (is (= "draft scene" code))
              (is (= "Hello" (get-in result [:scene :html-text])))
              (is (= 1 (:branch frame) (:copy result)))
              (is (= worlds/hz (:tick frame) (:tick result)))
              (is (= [2] (get-in frame [:state :flags])))
              (is (= [1] (mapv :id (:branches frame))))
              (is (= [{} [] false] ((juxt :seen :viewers :live) frame)))))))
      (testing "a playtest uses its own rules, camera and copies, even with a different workspace"
        (let [seen (atom nil)]
          (with-redefs [world-tools/camera (atom (fn [job] (reset! seen job) {:png (png true)}))]
            (let [result (observe (assoc pin :picture true))]
              (is (= pin (:playtest result)))
              (is (= [8] (get-in result [:view "flags"])))
              (is (= "version two" (:code @seen)))
              (is (= [["p.png" "image/png" "YQ=="]] (get-in @seen [:assets :items]))))
            (is (re-find #"no copy" (observe (assoc pin :copy 1))))
            (is (re-find #"cannot inspect" (observe (assoc pin :version 3))))
            (is (re-find #"requires observe" (observe (dissoc pin :tip))))
            (is (re-find #"requires observe" (call (assoc pin :path "lab.model.clj" :seconds 2))))
            (is (re-find #"separately" (observe (assoc pin :inputs "[]")))))))
      (is (= :reads ((:effect world-tools/room-tool) {:picture true})))
      (is (= :model/call (:effect ((:effect world-tools/room-tool) {"question" "Which shop?"}))))
      (testing "only recorded counts survive when the earlier frames have gone"
        (is (= [] (:recent (observe {:recent 2}))))
        (is (= [] (:recent (observe (assoc pin :recent 2)))))
        (is (= [{:tick 1 :recorded 1 :before nil :after nil}]
               (:recent (observe {:copy 1 :recent 2}))))
        (is (re-find #"only with observe" (call {:path "lab.model.clj" :recent 1 :seconds 1 :title "X"}))))
      (is (= 0 (:tick (observe {}))))
      (is (= 1 (count (world-tools/tried run))))
      (is (= input (tool-schema/input-entity->args (tool-schema/tool-input->entity world-tools/room-tool input))))
      (doseq [[pattern changes] [[#"4096" {:observe "[\"large\"]"}]
                                 [#"recent" {:recent 0}] [#"recent" {:recent 9}]
                                 [#"observe" {:observe "[]"}] [#"observe" {:observe "bad"}]
                                 [#"observe" {:inputs "[]"}] [#"observe" {:seconds 1}]
                                 [#"no copy" {:copy 5}] [#"denied" {:path "/memories/other/lab.model.clj"}]]]
        (is (re-find pattern (str (observe changes)))))
      (testing "a live observation shows just the requested public fields around the change"
        (let [key [(str run) "m" 1 "lab.model.clj"] ready (promise) changed (promise)]
          (worlds/join! service key code "watcher" {:name "Reader" :actor "private-id"}
                        (fn [_ frame]
                          (case (get-in frame [:state :flags])
                            [1] (deliver ready true)
                            [2] (deliver changed (:tick frame))
                            nil)))
          (is (deref ready 5000 false))
          (is (worlds/act! service key "watcher" {:op :input :n 1 :value {:private "secret"}}))
          (let [tick (deref changed 5000 nil)]
            (is (some? tick))
            (is (= [{:tick tick :recorded 1 :before {"flags" [1]} :after {"flags" [2]}}]
                   (:recent (observe {:recent 1 :observe "[\"flags\"]"})))))
          (worlds/leave! service key "watcher")))
      (reset! published (str code "\n"))
      (is (re-find #"other rules" (observe {})))
      (finally (world-tools/forget! run) (world-tools/unbind! token) (worlds/close! service)))))

(deftest a-model-sees-its-earlier-calls-as-they-were
  (let [input {:path "a.model.clj" :seconds 3.0 :question "?" :from "[0, 9, 0]"
               :inputs "[{\"at\": 5, \"value\": {\"type\": \"bread\"}}]"}]
    (is (= input (tool-schema/input-entity->args (tool-schema/tool-input->entity world-tools/tool input))))))

(deftest a-detailed-picture-needs-fewer-bytes-for-vision
  (let [image (BufferedImage. 400 300 BufferedImage/TYPE_INT_ARGB)
        pixels (.getData ^java.awt.image.DataBufferInt (.getDataBuffer (.getRaster image)))
        random (java.util.Random. 7)
        out (ByteArrayOutputStream.)]
    (dotimes [i (alength pixels)] (aset-int pixels i (bit-or -16777216 (.nextInt random 16777216))))
    (ImageIO/write image "png" out)
    (let [original (.toByteArray out)
          [encoded mime] (#'world-tools/for-vision original image)
          shown (ImageIO/read (ByteArrayInputStream. encoded))]
      (is (= "image/jpeg" mime))
      (is (< (alength encoded) (alength original)))
      (is (= [400 300] [(.getWidth shown) (.getHeight shown)])))))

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

(deftest several-angles-use-one-question
  (let [asked (atom [])
        input {:path "pond.scene.js" :seconds 1 :views "[[4,1,0],[-4,1,0]]" :at "[0,0,0]"}]
    (with-redefs [vision/describe (fn [_ _ opts] (swap! asked conj (:prompt opts)) "Two views.")
                  registry/supports? (constantly true)]
      (with-tool (fn [_] {:png (png true)})
        (fn [attempt! jobs]
          (doseq [bad [{:from "[0,1,2]"} {:at nil} {:views "[]"} {:views "[[0,0,0],[3,0,0]]"}
                       {:views "false"} {:views "[[4,0],[5,0]]"} {:views (vec (repeat 7 [1 2 3]))}]]
            (is (re-find #"views" (attempt! (merge input bad)))))
          (is (empty? @jobs))
          (is (get-in (attempt! input) [:scene :drawn?]))
          (is (empty? @asked))
          (is (= "Two views." (get-in (attempt! (assoc input :question "Which sides?")) [:scene :seen])))
          (is (= 2 (count @jobs)))
          (is (= [[4 1 0] [-4 1 0]] (:views (last @jobs))))
          (is (= 1 (count @asked)))
          (is (str/includes? (first @asked) "row order")))))))

(defn- render [rules code options]
  (let [ctx (sandbox/create-base-ctx)]
    (library/inject! ctx nil)
    (sci/add-namespace! ctx 'draft {'rules rules 'code code 'options options})
    (sci/eval-string* ctx "(simmis.scene/render draft/rules draft/code draft/options)")))

(deftest load-only-declared-media-in-the-run
  (let [ctx (sandbox/create-base-ctx)
        asked (atom [])
        load! (fn [path] (swap! asked conj path) (byte-array [1 2]))
        code "// @asset a.png\n// @asset signs/a.png\n// @asset a.png"]
    (library/inject! ctx nil)
    (sci/add-namespace! ctx 'babashka.fs {'read-all-bytes load!})
    (sci/add-namespace! ctx 'draft {'code code 'load! load!})
    (let [evaluate #(sci/eval-string* ctx %)]
      (is (= ["a.png" "signs/a.png"]
             (evaluate "(:names (simmis.camera/asset-plan draft/code))")))
      (is (empty? @asked))
      (is (= #{"a.png" "signs/a.png"}
             (evaluate "(set (keys (simmis.scene/assets draft/code \"Bus.assets\")))")))
      (is (= ["Bus.assets/a.png" "Bus.assets/signs/a.png"] @asked))
      (reset! asked [])
      (is (thrown-with-msg? Exception #"Invalid scene asset"
                            (evaluate "(simmis.scene/assets (str draft/code \"\\n// @asset ../x.jpg\") draft/load!)")))
      (is (empty? @asked))
      (is (thrown-with-msg? Exception #"unavailable: a.png"
                            (evaluate "(simmis.scene/assets draft/code {})")))
      (with-redefs [assets/max-size 1]
        (is (thrown-with-msg? Exception #"limit: a.png"
                              (evaluate "(simmis.scene/assets draft/code draft/load!)")))
        (is (= ["a.png"] @asked)))
      (reset! asked [])
      (with-redefs [assets/max-total 3]
        (is (thrown-with-msg? Exception #"limit: signs/a.png"
                              (evaluate "(simmis.scene/assets draft/code draft/load!)")))
        (is (= ["a.png" "signs/a.png"] @asked))))))

(deftest capture-a-draft-from-supplied-data
  (let [calls (atom [])
        pixels (png true)
        code "// @asset tex/a.png\nexport default function () {}"
        rules (example "clojure")
        options {:seconds 1 :views [[6 2 0] [0 2 6]] :at [0 1 0]
                 :assets {"tex/a.png" (byte-array [0 1 2]) "unused.png" (byte-array [3])}}
        sha (fn [^bytes raw]
              (.formatHex (java.util.HexFormat/of) (.digest (java.security.MessageDigest/getInstance "SHA-256") raw)))]
    (with-redefs [world-tools/camera (atom (fn [job] (swap! calls conj job) {:png pixels}))
                  vision/describe (fn [& _] (throw (AssertionError. "No model call")))]
      (let [result (render rules code options)
            job (first @calls)]
        (is (= [200 100 (sha pixels)] ((juxt :width :height :sha256) result)))
        (is (= (sha (.getBytes code "UTF-8")) (:scene-sha256 result)))
        (is (= {"tex/a.png" (sha (byte-array [0 1 2]))} (:asset-sha256 result)))
        (is (identical? pixels (:png result)))
        (is (= [["tex/a.png" "image/png" "AAEC"]] (get-in job [:assets :items])))
        (is (= (:views options) (:views job)))
        (is (= 1.0 (get-in result [:rules :seconds])))
        (is (seq (:frames job)))
        (is (not (contains? (:rules result) :frames))))
      (doseq [bad [{:seconds 601} {:from [1 2 3]} {:at nil} {:views [[1 2 3]]}
                   {:question "Spend"} {:inputs "invalid"} {:assets {}} {:assets {"tex/a.png" "path.png"}}]]
        (is (thrown? clojure.lang.ExceptionInfo (render rules code (merge options bad)))))
      (let [bad (render "(ns incomplete)" code options)]
        (is (get-in bad [:rules :failure]))
        (is (nil? (:png bad))))
      (is (= 1 (count @calls))))
    (with-redefs [world-tools/camera (atom nil)]
      (let [result (render rules code options)]
        (is (re-find #"no browser" (first (get-in result [:scene :problems]))))
        (is (nil? (:png result)))))))

(deftest the-sandbox-receives-bytes-without-a-file-write
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
        pixels (png true)]
    (with-redefs [world-tools/camera (atom (fn [_] {:png pixels}))]
      (let [source (str "(require '[simmis.scene :as scene])"
                        "(let [r (scene/render " (pr-str (example "clojure")) " \"export default function(){}\" {:seconds 1})]"
                        "  [(:width r) (:height r) (count (:png r))])")
            {:keys [value error]} (sandbox/eval-code ctx source)]
        (is (nil? error))
        (is (= [200 100 (alength pixels)] value))))))

(deftest a-run-can-read-the-composition-and-reuse-public-frames
  (let [ctx (sandbox/create-base-ctx)
        jobs (atom [])
        calls (atom 0)
        run worlds/trial]
    (library/inject! ctx nil)
    (with-redefs [worlds/trial (fn [rules opts] (swap! calls inc) (run rules opts))
                  world-tools/camera (atom (fn [job] (swap! jobs conj job) {:png (png true)}))]
      (let [program (str "(require '[simmis.library :as lib] '[simmis.simulation :as sim] '[simmis.camera :as cam])
                          (let [t (sim/trial " (pr-str (example "clojure")) " {:seconds 1})]
                            [(lib/source 'simmis.scene) (get (lib/source) 'simmis.scene)
                             (lib/source 'other.project)
                             (mapv #(dissoc (cam/draw % (:frames t) {}) :png) [\"front\" \"side\"])])")
            {:keys [value error]} (sandbox/eval-code ctx program)
            [source version unknown [a b]] value]
        (is (nil? error))
        (is (str/includes? source "(defn render"))
        (is (= version (assets/sha256 (.getBytes ^String source "UTF-8"))))
        (is (nil? unknown))
        (is (= 1 @calls))
        (is (= ["front" "side"] (mapv :code @jobs)))
        (is (= (:frames (first @jobs)) (:frames (last @jobs))))
        (is (= 3 (count (:frame-sha256 a))))
        (is (= (:frame-sha256 a) (:frame-sha256 b)
               (mapv #(assets/sha256 (.getBytes ^String % "UTF-8")) (:frames (first @jobs)))))
        (is (not= (:scene-sha256 a) (:scene-sha256 b)))
        (is (not (contains? a :rules)))))))

(deftest a-supplied-frame-is-data-for-the-camera
  (let [frame "{\"tick\":0,\"state\":{}}"
        jobs (atom [])]
    (with-redefs [worlds/trial (fn [& _] (throw (AssertionError. "No simulation")))
                  world-tools/camera (atom (fn [job] (swap! jobs conj job) {:png (png true)}))]
      (doseq [bad [nil [] [1] [nil] [frame frame frame frame] ["[]"] ["{}"]
                   ["{\"tick\":0}"] ["{\"tick\":-1,\"state\":{}}"]
                   ["{\"tick\":0,\"tick\":1,\"state\":{}}"]
                   [(str frame " false")] [(str frame (.repeat " " 1048576))]]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"frame" (world-tools/draw-frames "code" bad {}))))
      (is (thrown? clojure.lang.ExceptionInfo (world-tools/draw-frames "code" [frame] {:seconds 1})))
      (is (thrown? clojure.lang.ExceptionInfo (world-tools/trial "rules" {:at [0 0 0]})))
      (is (empty? @jobs))
      (is (bytes? (:png (world-tools/draw-frames "code" [frame] {}))))
      (is (= [[frame]] (mapv :frames @jobs))))))

(deftest scene-actions-are-bounded-and-composable
  (let [actions [{:click "#send"} {:wait-ms 100}]
        calls (atom [])
        sent ["{\"type\":\"send\"}"]]
    (with-redefs [world-tools/camera (atom (fn [job] (swap! calls conj job) {:console ["loaded"] :sent sent}))]
      (doseq [bad [nil {:click "#go"} [{:click ""}] [{:press :enter}] [{:wait-ms -1}]
                   [{:click "#go" :press "x"}] [{:fill "input"}] [{:eval "alert()"}]
                   [{:wait-ms 1000} {:wait-ms 1001}] (vec (repeat 17 {:click "#go"}))]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (world-tools/draw-frames "code" ["{\"state\":{},\"tick\":0}"] {:actions bad}))))
      (is (empty? @calls))
      (let [result (render (example "clojure") "code" {:seconds 1 :actions actions})]
        (is (= [actions] (mapv :actions @calls)))
        (is (= sent (get-in result [:scene :sent])))
        (is (= ["loaded"] (get-in result [:scene :console])))))))

(deftest the-short-docs-show-how-to-draw-without-a-model
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
        ;; sandbox/doc shows only the first line of a function's docstring.
        text (sandbox/ns-doc-md ctx 'simmis.scene)
        sample (re-find #"\(simmis.camera/draw code \[.*?\] \{\}\)" text)
        click (re-find #"\(simmis.camera/draw code \[.*?\] \{:actions .*?\}\)"
                       (sandbox/ns-doc-md ctx 'simmis.camera))]
    (is (str/includes? text "simmis.library/source"))
    (is (some? sample))
    (is (some? click))
    (with-redefs [world-tools/camera (atom (fn [_] {:png (png true)}))]
      (is (= 200 (:value (sandbox/eval-code ctx (str "(def code \"scene\") (:width " sample ")")))))
      (is (= [{:click "#go"}] (:value (sandbox/eval-code ctx (str "(:actions " click ")"))))))))
