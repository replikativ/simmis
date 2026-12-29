(ns is.simm.desktop.machines-test
  "The programs of rooms, on real gVisor machines. Needs the Ableger
   library, and SIMMIS_MACHINES as the server takes it. See doc/desktop.md."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.room.capacity :as capacity]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git-server]
            [is.simm.desktop.scripted :as scripted]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.programs :as programs]
            [ableger.dvergr :as ableger]))

(def ^:private server
  "import http.server, idna
n = [0]
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(s):
        n[0] += 1; b = f'visit {n[0]} {idna.encode(\"ä.de\").decode()}'.encode()
        s.send_response(200); s.send_header('Content-Length', str(len(b))); s.end_headers(); s.wfile.write(b)
    def log_message(s, *a): pass
http.server.HTTPServer(('127.0.0.1', 8000), H).serve_forever()
")

(deftest an-agent-keeps-a-server-running
  (let [{:keys [close!] :as keeper} (ableger/open! (edn/read-string (System/getenv "SIMMIS_MACHINES")))]
    (programs/keep-in! keeper)
    (try
      (scripted/with-composite
       (fn [open agent]
         (open
          (fn [{:keys [owner] :as host} call]
            (let [results (atom [])
                  project ((:file-conn host) c/memory)
                  shell #(scripted/tool-call "shell" {:command (str "cd /memories/" c/memory " && " %)} 0)
                  visit (shell "python -c \"import urllib.request as u; print(u.urlopen('http://127.0.0.1:8000').read().decode())\"")
                  ask (fn [& steps]
                        (reset! results [])
                        (scripted/with-model* (fn [{:keys [step] seen :results}]
                                           (swap! results into seen)
                                           (let [answer (nth steps step "Done")] (if (fn? answer) (answer) answer)))
                          (fn []
                            (let [run (get-in (call :ask-model {:command (c/id) :agent agent :route "rehearsal" :text "Go on"}) [:receipt :run])]
                              (scripted/join! host 300000)
                              [(get-in @(:state host) [:turns run :status]) (vec (distinct (re-seq #"visit \d+ xn--4ca.de" (pr-str @results))))]))))
                  memory #(get-in (ops/invoke! host owner :workspace {:room c/room}) [:memory-use :programs])]
              (doseq [[path text] {"server.py" server "requirements.txt" "idna==3.10\n"}]
                (is (:receipt (files/save! project "owner" {:command (c/id) :path path :text text :basis (files/head project)}))))
              (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
              (is (:receipt (call :allow-programs {:command (c/id) :enabled true})))
              (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs ["python"]})))
              (testing "with the packages of the project, for the next commands"
                (is (= [:completed ["visit 1 xn--4ca.de" "visit 2 xn--4ca.de"]]
                       (ask (shell "pip install -r requirements.txt") (shell "python server.py >/tmp/log 2>&1 & sleep 2") visit visit))
                    (pr-str @results)))
              (testing "and for the next answer"
                (is (= [:completed ["visit 3 xn--4ca.de"]] (ask visit)) (pr-str @results)))
              (testing "the agent sees its output"
                (is (= :completed (first (ask (shell "cat /tmp/log") (shell "machine sh -c 'cat /tmp/background-*.log; echo looked'")))))
                (is (str/includes? (pr-str @results) "Runs in the background as process"))
                (is (str/includes? (pr-str @results) "looked")))
              (testing "what a failed Run did to it is gone"
                (is (= :failed (first (ask visit #(throw (ex-info "Provider stopped" {}))))))
                (is (= [:completed ["visit 4 xn--4ca.de"]] (ask visit))))
              (testing "people see what it holds, and an admin limits it"
                (is (< 0 (:held (memory)) (:limit (memory))) (pr-str (memory)))
                (is (= 1024 (:limit (memory))))
                (is (:receipt (call :set-room-memory {:command (c/id) :room c/room :of "programs" :megabytes 300})))
                (is (= 300 (:limit (memory))))
                (is (= :completed (first (ask (shell "python -c \"x = bytearray(b'1') * (500 << 20)\"")))))
                (is (str/includes? (pr-str @results) "may not hold more memory"))
                (is (= [:completed ["visit 5 xn--4ca.de"]] (ask visit)) "and the server goes on"))
              (testing "programs reach what the owner chose, from the next connection on"
                (let [connect (shell "python -c \"import http.client as h\nc=h.HTTPSConnection('127.0.0.1',8899,timeout=5); c.set_tunnel('localhost',443)\ntry: c.connect()\nexcept Exception as x: print(x)\"")
                      reach! #(is (:receipt (call :set-network (merge {:command (c/id) :room c/room} %))))
                      says #(do (ask connect) (re-find #"may not connect to localhost|not on the public internet|refused" (pr-str @results)))]
                  (is (= "may not connect to localhost" (says)))
                  (reach! {:reach "sites" :sites ["example.com"]})
                  (is (= "may not connect to localhost" (says)))
                  (is (:receipt (call :allow-programs {:command (c/id) :enabled true :any_site true})))
                  (reach! {:reach "any"})
                  (is (= "not on the public internet" (says)) "never the server itself")
                  (reach! {:reach "off"})
                  (is (= "may not connect to localhost" (says)))
                  (reach! {:reach "packages"})))
              (testing "what they used is counted for the room"
                (let [{:keys [cpu-us byte-seconds disk]} (get (programs/spent) (capacity/account (get-in host [:control :ctx])))]
                  (is (< 500000 (or cpu-us 0))) (is (< (* 10 1048576) (or byte-seconds 0))) (is (pos? (or disk 0)))))
              (testing "it ends when the owner no longer wants any"
                (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs []})))
                (is (nil? (memory)))
                (is (= [] (second (ask visit))))))))))
      (finally (programs/keep-in! nil) (close!)))))

(deftest programs-go-on-after-a-restart
  (let [options (update (edn/read-string (System/getenv "SIMMIS_MACHINES")) :store str "-restart") keeper (atom nil)
        serve! #(programs/keep-in! (reset! keeper (ableger/open! options)))
        stop! #(do (programs/keep-in! nil) ((:close! @keeper)))
        count-up "python -c \"import os; p='/tmp/n'; n=int(open(p).read())+1 if os.path.exists(p) else 1; open(p,'w').write(str(n)); print('count', n)\""]
    (serve!)
    (try
      (scripted/with-composite
       (fn [open agent]
         (let [ask (fn [host call & steps]
                     (let [results (atom [])]
                       (scripted/with-model* (fn [{:keys [step] seen :results}]
                                          (swap! results into seen) (nth steps step "Done"))
                         (fn []
                           (let [run (get-in (call :ask-model {:command (c/id) :agent agent :route "rehearsal" :text "Go on"}) [:receipt :run])]
                             (scripted/join! host 300000)
                             [(get-in @(:state host) [:turns run :status]) (vec (distinct (re-seq #"count \d+|sleep 777" (pr-str @results))))])))))
               shell #(scripted/tool-call "shell" {:command (str "cd /memories/" c/memory " && " %)} 0)]
           (open (fn [host call]
                   (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
                   (is (:receipt (call :allow-programs {:command (c/id) :enabled true})))
                   (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs ["python"]})))
                   (is (= [:completed ["count 1"]] (ask host call (shell count-up) (shell "machine sh -c 'sleep 777 >/dev/null 2>&1 &'"))))))
           (stop!) (serve!)
           (open (fn [{:keys [owner] :as host} call]
                   (is (= [:completed ["count 2" "sleep 777"]] (ask host call (shell count-up) (shell "machine ps ax"))))
                   (is (< 0 (get-in (ops/invoke! host owner :workspace {:room c/room}) [:memory-use :program-files :held])))
                   (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs []})))
                   (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs ["python"]})))))
           (stop!) (serve!)
           (open (fn [host call]
                   (is (= [:completed ["count 1"]] (ask host call (shell count-up))) "what the owner ended does not come back"))))))
      (finally (stop!)))))

(deftest programs-of-an-image
  ;; Any image with Python that deploy/add-image.sh added, and that sets a variable of its own
  (let [{:keys [images] :as options} (update (edn/read-string (System/getenv "SIMMIS_MACHINES")) :store str "-image") keeper (atom nil)
        serve! #(programs/keep-in! (assoc (reset! keeper (ableger/open! (dissoc options :images))) :images images))
        stop! #(do (programs/keep-in! nil) ((:close! @keeper)))]
    (serve!)
    (try
      (if-let [{:keys [id env]} (some #(when (and (:root %) (some #{"python"} (:programs %))) %) (programs/images))]
        (scripted/with-composite
         (fn [open agent]
           (let [[variable value] (first (dissoc env "PATH" "LANG"))
                 look (str "python -c \"import os, idna; p='/home/n'; n=int(open(p).read())+1 if os.path.exists(p) else 1; open(p,'w').write(str(n)); print('count', n, os.environ.get('" variable "'), idna.encode('ä.de'))\"")
                 shell #(scripted/tool-call "shell" {:command (str "cd /memories/" c/memory " && " %)} 0)
                 ask (fn [host call & steps]
                       (let [results (atom [])]
                         (scripted/with-model* (fn [{:keys [step] seen :results}] (swap! results into seen) (nth steps step "Done"))
                           (fn []
                             (let [run (get-in (call :ask-model {:command (c/id) :agent agent :route "rehearsal" :text "Go on"}) [:receipt :run])]
                               (scripted/join! host 300000)
                               [(get-in @(:state host) [:turns run :status])
                                (for [n (range 1 5) :when (str/includes? (pr-str @results) (str "count " n " " value " b'xn--4ca.de'"))] n)
                                @results])))))
                 choose! (fn [call image] (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs ["python"] :image image}))))]
             (open (fn [{:keys [owner] :as host} call]
                     (let [project ((:file-conn host) c/memory)]
                       (is (:receipt (files/save! project owner {:command (c/id) :path "requirements.txt" :text "idna==3.10\n" :basis (files/head project)}))))
                     (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
                     (is (:receipt (call :allow-programs {:command (c/id) :enabled true})))
                     (choose! call id)
                     (let [[status counts results] (ask host call (shell "pip install -r requirements.txt") (shell look) (shell look))]
                       (is (= [:completed [1 2]] [status counts]) (pr-str results)))))
             (stop!) (serve!)
             (open (fn [host call]
                     (testing "after a restart they go on"
                       (let [[status counts results] (ask host call (shell look))] (is (= [:completed [3]] [status counts]) (pr-str results))))
                     (testing "and with another choice they start with other files"
                       (choose! call "")
                       (let [[_ counts results] (ask host call (shell "python -c \"import os; print('there', os.path.exists('/home/n'))\""))]
                         (is (= [] counts)) (is (str/includes? (pr-str results) "there False") (pr-str results)))))))))
        (println "Skipped: this server has no image with Python"))
      (finally (stop!)))))

(deftest machine-checks-on-proposals
  (let [keeper (ableger/open! (update (edn/read-string (System/getenv "SIMMIS_MACHINES")) :store str "-checks"))]
    (programs/keep-in! keeper)
    (try
      (c/with-rooms {}
        (fn [{:keys [open owner]}]
          (open
           (fn [host]
             (let [conn ((:file-conn host) c/memory)
                   save #(files/save! conn owner {:command (c/id) :basis (files/head conn) :path %1 :text %2})
                   enable #(c/do! host owner :set-programs {:room c/room :programs %})
                   propose (fn [n]
                             (git-server/propose! host owner c/memory
                               {:from {:revision (files/head conn)} :branch "ada/checks"
                                :files (cond-> {"value.txt" (.getBytes (str n) "UTF-8")}
                                         (= 41 n) (assoc "simmis-checks.edn" (.getBytes "{}" "UTF-8")))
                                :author "Ada <ada@agents.simmis.invalid>" :message "Value"
                                :room c/room :run (c/id)}))
                   read-back #(c/proposal host owner (:id %))
                   results #(get-in (read-back %) [:merge :results])
                   statuses #(mapv :status (results %))
                   accept #(c/decide! host owner % "accepted")
                   python "from pathlib import Path
assert not Path('/network').exists()
assert not Path('/tmp/earlier').exists()
Path('/tmp/earlier').touch()
Path('discard').touch()
assert Path('value.txt').read_text() == Path('expected.txt').read_text(), 'wrong value'"
                   node "if (require('fs').existsSync('discard')) process.exit(3)"
                   policy (fn [py]
                            (pr-str {:checks {:a {:runner :machine :required true :command ["python" "-c" py]
                                                  :timeout-ms (if (= py python) 10000 500)}
                                              :b {:runner :machine :required false :command ["node" "-e" node]}}}))]
               (save "expected.txt" "42")
               (save "simmis-checks.edn" (policy python))
               (let [p (propose 41)]
                 (is (= [:unavailable :unavailable] (statuses p)))
                 (is (= :checks (:error (accept p))))
                 (c/do! host owner :allow-programs {:enabled true})
                 (enable ["python" "node"])
                 (is (= [:pending :pending] (statuses p)))
                 (is (= :checks (:error (accept p))))
                 (is (= [:failed :passed] (statuses p)) (pr-str (results p)))
                 (is (str/includes? (str (:report (first (results p)))) "wrong value"))
                 (is (= 2 (:version (c/save-in! host owner c/memory (:id p) "value.txt" "42"))))
                 (is (= [:passed :passed] (statuses p))))
               (let [p (propose 42)]
                 (is (= [0 0] (mapv :exit (results p))) (pr-str (results p)))
                 (enable ["node"])
                 (is (= :checks (:error (accept p))))
                 (enable ["python" "node"])
                 (save "expected.txt" "43")
                 (is (= [:pending :pending] (statuses p)))
                 (is (= :checks (:error (accept p))))
                 (is (= [:failed :passed] (statuses p)))
                 (save "simmis-checks.edn" (policy "import time; time.sleep(10)"))
                 (is (= :checks (:error (accept p))))
                 (is (= :timeout (:status (first (results p)))))
                 (save "expected.txt" "42")
                 (save "simmis-checks.edn" (policy python))
                 (enable ["python"])
                 (is (:receipt (accept p)) (pr-str (results p)))
                 (is (= [:passed :unavailable] (mapv :status (:results (last (:reports (read-back p)))))))
                 (is (nil? (files/source conn "discard" (files/head conn))))))))))
      (finally (programs/keep-in! nil) ((:close! keeper))))))
