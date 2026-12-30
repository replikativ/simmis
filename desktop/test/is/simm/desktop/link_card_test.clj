(ns is.simm.desktop.link-card-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.link-card :as link-card]
            [is.simm.desktop.links :as links])
  (:import [java.net URI]))

(deftest what-a-page-says-of-itself
  (is (= {:title "Tom & Jerry’s \"plan\"" :text "One two" :site "Example" :picture "https://example.com/a/cover.png"}
         (link-card/described (URI. "https://example.com/a/page")
                              "<html><head><title>Other</title>
                               <meta property=\"og:title\" content='Tom &amp; Jerry&#8217;s &quot;plan&quot;'><meta content=\"One\n two\" name=description>
                               <meta property=og:site_name content=Example><meta property=\"og:image\" content=\"cover.png\">")))
  (is (= {:title "Plain" :text nil :site "example.com" :picture nil}
         (link-card/described (URI. "https://example.com/") "<title>Plain</title>"))))

(deftest which-links-are-videos
  (is (= (repeat 5 "jNQXAC9IVRw")
         (map link-card/video ["https://www.youtube.com/watch?t=3&v=jNQXAC9IVRw" "https://youtu.be/jNQXAC9IVRw?si=x" "https://m.youtube.com/shorts/jNQXAC9IVRw"
                               "https://youtube.com/live/jNQXAC9IVRw" "https://www.youtube.com/watch?v=jNQXAC9IVRw&list=a"])))
  (is (every? nil? (map link-card/video ["https://www.youtube.com/@jawed" "https://youtube.com.example.com/watch?v=jNQXAC9IVRw" "http://youtu.be/jNQXAC9IVRw" "nonsense"]))))

(deftest which-addresses-of-a-message
  (is (= ["https://a.example/x_(y)" "https://b.example/z" "https://youtu.be/jNQXAC9IVR_"]
         (links/in-text "(see https://a.example/x_(y)), [b](https://b.example/z). `https://code.example` https://b.example/z\nhttps://youtu.be/jNQXAC9IVR_ https://fourth.example")))
  (is (= [] (links/in-text nil))))

(deftest only-public-sites-are-asked
  (testing "neither this computer, nor a private network, nor what a cloud tells its machines"
    (doseq [address ["https://localhost/" "https://127.0.0.1/" "https://[::1]/" "https://10.0.0.1/" "https://192.168.1.64/" "https://169.254.169.254/latest"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"public" (link-card/read! address)) address)))
  (doseq [address ["http://example.com/" "https://example.com:8443/" "https://user:secret@example.com/" "file:///etc/passwd"]]
    (is (nil? (link-card/read! address)) address)))

(deftest a-site-is-asked-once
  (let [asked (atom []) card (link-card/cards #(do (swap! asked conj %) (if (= "bad" %) (throw (ex-info "Away" {})) {:title %})))]
    (is (= [{:title "a"} {:title "a"}] (doall (pmap card ["a" "a"]))))
    (is (= [{} {}] [(card "bad") (card "bad")]))
    (is (= {"a" 1 "bad" 1} (frequencies @asked)))))
