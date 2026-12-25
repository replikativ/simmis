(ns is.simm.desktop.package
  "Bounded Office package operations. Only plain trees and bytes cross SCI."
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.nio.file Files]
           [java.util.zip ZipFile ZipOutputStream ZipEntry]
           [javax.xml.parsers SAXParserFactory]
           [org.xml.sax InputSource]
           [org.xml.sax.helpers DefaultHandler]))

(def max-bytes "Of an Office file, which is unpacked and read." (* 4 1024 1024))
(def max-part-parse-bytes (* 8 1024 1024))

(defn- fail! [kind msg] (throw (ex-info msg {:reason :invalid :error kind})))

(defn read-parts [raw]
  ;; Use the central directory. POI emits Zip64 entries which streaming
  ;; ZipInputStream readers may reject, even for tiny packages.
  (when-not (and (bytes? raw) (<= (alength ^bytes raw) max-bytes))
    (fail! :invalid "Expected Office bytes up to 4 MiB"))
  (let [tmp (Files/createTempFile "simmis-package" ".zip" (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (Files/write tmp ^bytes raw (make-array java.nio.file.OpenOption 0))
      (with-open [zip (ZipFile. (.toFile tmp))]
        (when (> (.size zip) 4000) (fail! :limit "Too many archive entries"))
        (loop [remaining (enumeration-seq (.entries zip)) left (* 32 1024 1024) parts {}]
          (if-let [^ZipEntry entry (first remaining)]
            (let [path (.getName entry)]
              (when (or (contains? parts path) (re-find #"(^/|\\|(?:^|/)\.\.(?:$|/))" path))
                (fail! :invalid "Invalid archive path"))
              (if (.isDirectory entry)
                (recur (next remaining) left parts)
                (let [bytes (with-open [stream (.getInputStream zip entry)]
                              (.readNBytes stream (int (inc (min left max-part-parse-bytes)))))
                      n (alength bytes)]
                  (when (> n (min left max-part-parse-bytes)) (fail! :limit "Expanded archive too large"))
                  (recur (next remaining) (- left n) (assoc parts path bytes)))))
            parts)))
      (finally (Files/deleteIfExists tmp)))))
(defn write-parts
  "Zip an ordered map {name → ^bytes} back into a container. `mimetype`, if
   present, is written FIRST and STORED (uncompressed) — the one ODF layout
   requirement a strict reader relies on. Everything else is deflated."
  ^bytes [parts]
  (let [out (ByteArrayOutputStream.)]
    (with-open [zos (ZipOutputStream. out)]
      (let [write-one
            (fn [nm ^bytes bs stored?]
              (let [e (ZipEntry. ^String nm)]
                (when stored?
                  (.setMethod e ZipEntry/STORED)
                  (.setSize e (alength bs))
                  (.setCompressedSize e (alength bs))
                  (let [crc (java.util.zip.CRC32.)]
                    (.update crc bs)
                    (.setCrc e (.getValue crc))))
                (.putNextEntry zos e)
                (.write zos bs)
                (.closeEntry zos)))]
        (when-let [mt (get parts "mimetype")]
          (.setMethod zos ZipOutputStream/DEFLATED)
          (write-one "mimetype" mt true))
        (.setMethod zos ZipOutputStream/DEFLATED)
        (doseq [[nm bs] parts :when (not= nm "mimetype")]
          (write-one nm bs false))))
    (.toByteArray out)))

;; =============================================================================
;; XML — hardened parse to plain data, and a flat emitter
;;
;; We keep tags PREFIXED (`:w:t`, `:a:p`, `:text:span`) — namespace-awareness is
;; OFF, so `xmlns:*` declarations survive as ordinary attributes and re-emit
;; unchanged. This is the representation the agent is trained on. We only ever
;; emit a part the agent explicitly edited; untouched parts are raw bytes, so
;; the emitter never has to be byte-perfect — only well-formed and reopenable.
;; =============================================================================

(defn- hardened-sax-parser
  "A SAXParser with DTDs DISALLOWED and external entities OFF — the XXE and
   entity-expansion gate. `disallow-doctype-decl` alone kills both attack
   classes; the external-entity features are belt-and-braces."
  []
  (let [f (SAXParserFactory/newInstance)]
    (.setNamespaceAware f false)
    (doto f
      (.setFeature "http://apache.org/xml/features/disallow-doctype-decl" true)
      (.setFeature "http://xml.org/sax/features/external-general-entities" false)
      (.setFeature "http://xml.org/sax/features/external-parameter-entities" false))
    (.newSAXParser f)))

(defn parse-xml
  "Parse an XML byte array into a plain-data tree:
     element → {:tag :w:t :attrs {:xml:space \"preserve\"} :content [children…]}
     text    → String (whitespace preserved verbatim)
   Comments and processing instructions are dropped in parts edited through
   this structural API. Untouched parts retain their raw bytes; this is not
   a source-preserving XML editor."
  [^bytes bs & {:keys [max-nodes] :or {max-nodes 100000}}]
  (when (> (alength bs) max-part-parse-bytes)
    (fail! :part-too-large "XML part exceeds the parser byte limit"))
  (let [stack (java.util.ArrayDeque.)
        nodes (volatile! 0)
        root (volatile! nil)
        handler
        (proxy [DefaultHandler] []
          (startElement [_uri _local qname attrs]
            (when (or (>= (.size stack) 256) (> (vswap! nodes inc) max-nodes))
              (fail! :xml-too-complex "XML exceeds the bounded depth or element count"))
            (let [am (persistent!
                       (reduce (fn [m i]
                                 (assoc! m (keyword (.getQName attrs i)) (.getValue attrs i)))
                               (transient {})
                               (range (.getLength attrs))))
                  node {:tag (keyword qname) :attrs am :content (transient [])}]
              (.push stack node)))
          (endElement [_uri _local _qname]
            (let [node (.pop stack)
                  ;; SAX may split a single styled run around an XML entity.
                  children (persistent! (:content node))
                  done (assoc node :content
                              (if (and (seq children) (every? string? children))
                                [(apply str children)] children))]
              (if-let [parent (.peek stack)]
                (conj! (:content parent) done)
                (vreset! root done))))
          (characters [ch start length]
            (when-let [parent (.peek stack)]
              (conj! (:content parent) (String. ^chars ch (int start) (int length))))))]
    (.parse (hardened-sax-parser)
            (InputSource. (ByteArrayInputStream. bs))
            ^DefaultHandler handler)
    @root))

(defn- esc-text ^String [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn- esc-attr ^String [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace "\"" "&quot;")
      (str/replace "\n" "&#10;")))

(defn- emit-node! [^StringBuilder sb node]
  (cond
    (string? node) (.append sb (esc-text node))
    (nil? node) nil
    (map? node)
    (let [{:keys [tag attrs content]} node
          t (name tag)]
      (.append sb "<") (.append sb t)
      (doseq [[k v] attrs]
        (.append sb " ") (.append sb (name k))
        (.append sb "=\"") (.append sb (esc-attr v)) (.append sb "\""))
      (if (seq content)
        (do (.append sb ">")
            (doseq [c content] (emit-node! sb c))
            (.append sb "</") (.append sb t) (.append sb ">"))
        (.append sb "/>")))
    :else (fail! :bad-tree (str "not an XML node: " (pr-str node)))))

(defn- bounded-tree!
  "Bound caller-supplied trees before recursive emission or allocation."
  [tree]
  (loop [pending (list [tree 0]) nodes 0 chars 128]
    (when (> (* 6 chars) max-part-parse-bytes)
      (fail! :xml-too-complex "XML tree exceeds the bounded output size"))
    (when-let [[node depth] (first pending)]
      (when (or (> depth 256) (>= nodes 100000) (> (* 6 chars) max-part-parse-bytes))
        (fail! :xml-too-complex "XML tree exceeds the bounded depth, node count or output size"))
      (cond
        (nil? node) (recur (next pending) (inc nodes) chars)
        (string? node) (recur (next pending) (inc nodes) (+ chars (count node)))
        (map? node)
        (let [{:keys [tag attrs content]} node]
          (when-not (and (or (keyword? tag) (string? tag))
                         (or (nil? attrs) (map? attrs))
                         (or (nil? content) (sequential? content))
                         (<= (count attrs) 10000)
                         (every? (fn [[k v]] (and (or (keyword? k) (string? k)) (string? v))) attrs))
            (fail! :bad-tree "Expected an XML element with named string attributes and sequential content"))
          (recur (concat (map #(vector % (inc depth)) content) (next pending))
                 (inc nodes)
                 (+ chars (* 2 (count (name tag))) 5
                    (reduce + 0 (map (fn [[k v]] (+ (count (name k)) (count v) 4)) attrs)))))
        :else (fail! :bad-tree "Expected an XML element or text")))))

(defn emit-xml
  "Serialise a plain-data tree back to an XML byte array (UTF-8, flat — no
   reindentation, so `xml:space=\"preserve\"` text is untouched)."
  ^bytes [tree & {:keys [trusted?]}]
  (when-not trusted? (bounded-tree! tree))
  (let [sb (StringBuilder. "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")]
    (emit-node! sb tree)
    (.getBytes (.toString sb) "UTF-8")))

(defn xml [raw part]
  (let [data (get (read-parts raw) part)]
    (when-not (and data (str/ends-with? part ".xml"))
      (fail! :invalid "Choose an existing XML part"))
    (parse-xml data)))

(defn with-xml [raw part tree]
  (let [old (xml raw part)
        data (emit-xml tree)]
    (when-not (= (:tag old) (:tag (parse-xml data)))
      (fail! :invalid "Keep the XML root element"))
    (write-parts (assoc (read-parts raw) part data))))

(defn- text-part? [path]
  (re-matches #"(?:word/(?:document|header[0-9]*|footer[0-9]*|footnotes|endnotes|comments)|ppt/(?:slides/slide|notesSlides/notesSlide)[0-9]+|content|xl/sharedStrings)\.xml" path))

(defn- map-text [f node]
  (if (map? node)
    (let [text? (#{:w:t :a:t :t :text:p :text:h :text:span :text:a} (:tag node))]
      (update node :content
              (fn [xs]
                (mapv #(if (and text? (string? %) (not (str/blank? %))) (f %) (map-text f %)) xs))))
    node))

(defn runs [raw]
  (let [parts (read-parts raw)]
    (vec
     (mapcat (fn [part]
               (let [rows (volatile! [])]
                 (map-text (fn [text]
                             (vswap! rows conj {:part part :index (count @rows) :text text})
                             text)
                           (parse-xml (get parts part)))
                 @rows))
             (sort (filter text-part? (keys parts)))))))

(defn correct [raw {:keys [part index text]} replacement]
  (when-not (and (string? replacement) (<= (count replacement) 8192)
                 (string? part) (text-part? part) (not= "xl/sharedStrings.xml" part))
    (fail! :invalid "Choose a document text run and a short replacement"))
  (let [i (volatile! -1)
        found (volatile! false)
        tree (map-text (fn [old]
                         (if (= index (vswap! i inc))
                           (do (when-not (= old text) (fail! :stale "Text has changed"))
                               (vreset! found true)
                               replacement)
                           old))
                       (xml raw part))]
    (when-not @found (fail! :invalid "Text run not found"))
    (with-xml raw part tree)))
