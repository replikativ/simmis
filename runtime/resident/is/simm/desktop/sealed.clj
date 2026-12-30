(ns is.simm.desktop.sealed
  "Host-only authenticated storage. Each caller supplies its own purpose and scope."
  (:import [java.nio.charset StandardCharsets]
           [java.security SecureRandom]
           [java.util Base64]
           [javax.crypto Cipher]
           [javax.crypto.spec GCMParameterSpec]))

(defn- cipher [mode key nonce ^String scope]
  (doto (Cipher/getInstance "AES/GCM/NoPadding")
    (.init (int mode) ^java.security.Key key (GCMParameterSpec. 128 ^bytes nonce))
    (.updateAAD (.getBytes scope StandardCharsets/UTF_8))))

(defn seal-bytes [key scope ^bytes data]
  (let [nonce (byte-array 12)
        _ (.nextBytes (SecureRandom.) nonce)
        ciphertext (.doFinal (cipher Cipher/ENCRYPT_MODE key nonce scope) data)
        buffer (java.nio.ByteBuffer/allocate (+ 12 (alength ciphertext)))]
    (.put buffer nonce)
    (.put buffer ciphertext)
    (.array buffer)))

(defn seal [key scope ^String text]
  (.encodeToString (Base64/getEncoder) (seal-bytes key scope (.getBytes text StandardCharsets/UTF_8))))

(defn unseal-bytes [key scope ^bytes raw]
  (let [nonce (java.util.Arrays/copyOf raw 12)]
    (.doFinal (cipher Cipher/DECRYPT_MODE key nonce scope) raw 12 (- (alength raw) 12))))

(defn open-bytes [key scope ^String sealed]
  (unseal-bytes key scope (.decode (Base64/getDecoder) sealed)))
