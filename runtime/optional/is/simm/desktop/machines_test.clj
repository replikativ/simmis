(ns is.simm.desktop.machines-test
  "Rooms that keep their programs running, on real gVisor machines. Needs the machines
   library, and SIMMIS_MACHINES as the server takes it. See doc/desktop.md."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.model-turn-test :as t]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.programs :as programs]
            [machines.dvergr :as machines]))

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
  (let [{:keys [close!] :as keeper} (machines/open! (edn/read-string (System/getenv "SIMMIS_MACHINES")))]
    (programs/keep-in! keeper)
    (try
      (#'t/with-composite
       (fn [open agent]
         (open
          (fn [{:keys [owner] :as host} call]
            (let [results (atom [])
                  project ((:file-conn host) c/memory)
                  shell #(#'t/tool-call "shell" {:command (str "cd /memories/" c/memory " && " %)} 0)
                  visit (shell "python -c \"import urllib.request as u; print(u.urlopen('http://127.0.0.1:8000').read().decode())\"")
                  ask (fn [& steps]
                        (reset! results [])
                        (#'t/with-model* (fn [{:keys [step] seen :results}]
                                           (swap! results into seen)
                                           (let [answer (nth steps step "Done")] (if (fn? answer) (answer) answer)))
                          (fn []
                            (let [run (get-in (call :ask-model {:command (c/id) :agent agent :route "rehearsal" :text "Go on"}) [:receipt :run])]
                              (#'t/join! host 300000)
                              [(get-in @(:state host) [:turns run :status]) (vec (distinct (re-seq #"visit \d+ xn--4ca.de" (pr-str @results))))]))))
                  memory #(get-in (ops/invoke! host owner :workspace {:room c/room}) [:memory-use :programs])]
              (doseq [[path text] {"server.py" server "requirements.txt" "idna==3.10\n"}]
                (is (:receipt (files/save! project "owner" {:command (c/id) :path path :text text :basis (files/head project)}))))
              (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada" :persona "reviewer" :policy "manual"})))
              (is (:receipt (call :allow-programs {:command (c/id) :enabled true})))
              (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs ["python"] :keep_running true})))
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
              (testing "it ends when the owner turns this off"
                (is (:receipt (call :set-programs {:command (c/id) :room c/room :programs ["python"] :keep_running false})))
                (is (nil? (memory)))
                (is (= [] (second (ask visit))))))))))
      (finally (programs/keep-in! nil) (close!)))))
