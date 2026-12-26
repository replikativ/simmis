(ns is.simm.view.records
  "Records that a view shows and saves are notes: a head of `key: value` lines
   and a text. So people can read, link and search them without the view."
  (:require [clojure.string :as str]
            #?(:clj [clojure.edn :as edn])))

(defn- quoted [s] #?(:cljs (js/JSON.stringify s) :clj (pr-str s)))
(defn- unquoted [s] (try #?(:cljs (js/JSON.parse s) :clj (edn/read-string s)) (catch #?(:cljs :default :clj Exception) _ s)))

(defn parse [path text]
  (let [text (str/replace (or text "") "\r\n" "\n")
        [_ head body] (re-matches #"(?s)---\n(.*?)\n---\n?(.*)" text)]
    (into {:file path :body (str/trim (or body text))}
          (for [line (str/split-lines (or head "")) :let [[_ k v] (re-matches #"([\w-]+):\s*(.*)" line)] :when k]
            [(keyword k) (cond (re-matches #"-?\d{1,15}" v) (parse-long v)
                               (re-matches #"-?\d{1,15}\.\d+" v) (parse-double v)
                               (= v "true") true (= v "false") false
                               (str/starts-with? v "\"") (unquoted v)
                               :else v)]))))

(defn write [record]
  (str "---\n"
       (str/join (for [[k v] (sort-by (comp name key) (dissoc record :file :body)) :when (and (some? v) (re-matches #"[\w-]+" (name k)))]
                   (str (name k) ": " (cond (or (number? v) (boolean? v)) v (keyword? v) (quoted (name v)) :else (quoted (str v))) "\n")))
       "---\n\n" (:body record) "\n"))

(defn file-name [record]
  (let [name (str (or (:title record) (:name record) "Record"))
        plain #?(:cljs (.replace name (js/RegExp. "[^\\p{L}\\p{N}_-]+" "gu") " ") :clj (str/replace name #"[^\p{L}\p{N}_-]+" " "))]
    (str (str/trim (subs plain 0 (min 60 (count plain)))) " " (subs (str (random-uuid)) 0 4) ".md")))
