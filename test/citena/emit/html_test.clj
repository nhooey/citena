(ns citena.emit.html-test
  "Unit and security tests for pure `citena.emit.html` single-file and
  multi-file static HTML viewer assembly."
  (:require
   [cheshire.core :as json]
   [citena.emit.html :as emit-html]
   [citena.result :as result]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private valid-fixture-path "spec/fixtures/viewer/view-model.valid.json")
(def ^:private xss-fixture-path "test/fixtures/render/xss-quote-view-model.json")

(def ^:private stub-assets
  {:viewer-js "console.log('citena viewer stub $1 $$');"
   :viewer-css "body{background:#fff;}"})

(defn- read-json-fixture
  [path]
  (json/parse-string (slurp (io/file path) :encoding "UTF-8")))

(defn- extract-inline-view-model-json
  [html]
  (let [marker "<script id=\"citena-view-model\" type=\"application/json\">"
        start (.indexOf ^String html marker)]
    (when (nat-int? start)
      (let [body-start (+ start (count marker))
            end (.indexOf ^String html "</script>" body-start)]
        (when (nat-int? end)
          (subs html body-start end))))))

(deftest single-file-escapes-script-breakout-and-round-trips-json-test
  (let [xss-vm (read-json-fixture xss-fixture-path)
        res (emit-html/render-single-file xss-vm stub-assets)]
    (is (result/ok? res) (pr-str res))
    (let [html (:value res)
          embedded-json (extract-inline-view-model-json html)]
      (testing "mounts onto #citena-viewer-root and embeds escaped HTML title"
        (is (string/includes? html "<div id=\"citena-viewer-root\"></div>"))
        (is (string/includes? html "<title>Security &lt;Title&gt; &amp; &quot;Quotes&quot; &#39;Test&#39;</title>")))

      (testing "escapes </ as <\\/ and <!-- as \\u003c!-- inside <script id=\"citena-view-model\">"
        (is (some? embedded-json))
        (is (not (string/includes? embedded-json "</")))
        (is (not (string/includes? embedded-json "<!--")))
        (is (string/includes? embedded-json "<\\/script><script>alert(1)<\\/script>"))
        (is (string/includes? embedded-json "\\u003c!--")))

      (testing "does not expand template tokens like {{VIEWER_JS}} inside claim payloads"
        (is (string/includes? embedded-json "{{VIEWER_JS}}"))
        (is (not (string/includes? embedded-json "citena viewer stub"))))

      (testing "embedded JSON remains 100% valid RFC 8259 JSON round-tripping the exact quote"
        (let [parsed (json/parse-string embedded-json)]
          (is (= "</script><script>alert(1)</script>"
                 (get-in parsed ["pin_cite_cards" "src-xss" "excerpt"])))
          (is (= "</script><script>alert(1)</script>"
                 (get-in parsed ["pin_cite_cards" "src-xss" "span" "exact"])))
          (is (= "<!-- "
                 (get-in parsed ["pin_cite_cards" "src-xss" "span" "prefix"])))
          (is (= " --> {{VIEWER_JS}}"
                 (get-in parsed ["pin_cite_cards" "src-xss" "span" "suffix"])))))

      (testing "preserves literal $ signs in viewer.js without regex group corruption"
        (is (string/includes? html "citena viewer stub $1 $$"))))))

(deftest escape-script-json-handles-unicode-line-separators-test
  (let [raw "{\"quote\":\"a\u2028b\u2029</script><!--\"}"
        escaped (emit-html/escape-script-json raw)]
    (is (not (string/includes? escaped "</")))
    (is (not (string/includes? escaped "<!--")))
    (is (not (string/includes? escaped "\u2028")))
    (is (not (string/includes? escaped "\u2029")))
    (is (= {"quote" "a\u2028b\u2029</script><!--"}
           (json/parse-string escaped)))))

(deftest render-directory-produces-deterministic-four-file-static-bundle-test
  (let [vm (read-json-fixture valid-fixture-path)
        res-1 (emit-html/render-directory vm stub-assets)
        res-2 (emit-html/render-directory vm stub-assets)]
    (is (result/ok? res-1) (pr-str res-1))
    (is (= res-1 res-2))
    (let [files (:value res-1)]
      (is (= ["index.html" "view-model.json" "viewer.css" "viewer.js"]
             (vec (keys files))))
      (is (string/includes? (get files "index.html") "<title>Example Engineering Guide</title>"))
      (is (string/includes? (get files "index.html") "<div id=\"citena-viewer-root\"></div>"))
      (is (string/includes? (get files "index.html") "href=\"./viewer.css\""))
      (is (string/includes? (get files "index.html") "src=\"./viewer.js\""))
      (is (= (:viewer-js stub-assets) (get files "viewer.js")))
      (is (= (:viewer-css stub-assets) (get files "viewer.css")))
      (is (string/ends-with? (get files "view-model.json") "\n"))
      (is (= 5 (get-in (json/parse-string (get files "view-model.json")) ["summary" "total"]))))))

(deftest render-html-fails-closed-on-invalid-view-model-or-missing-assets-test
  (testing "invalid view-model returns :schema/invalid"
    (let [res (emit-html/render-single-file {:schema_version 1} stub-assets)]
      (is (result/err? res))
      (is (= :schema/invalid (-> res :errors first :code)))))

  (testing "missing viewer assets returns :emit/missing-viewer-assets"
    (let [vm (read-json-fixture valid-fixture-path)
          res (emit-html/render-directory vm {:viewer-js nil :viewer-css nil})]
      (is (result/err? res))
      (is (= :emit/missing-viewer-assets (-> res :errors first :code))))))

(deftest render-html-with-staged-classpath-viewer-assets-test
  (let [require-assets? (= "1" (System/getenv "CITENA_REQUIRE_VIEWER_ASSETS"))
        staged? (and (some? (io/resource "citena/viewer/viewer.js"))
                     (some? (io/resource "citena/viewer/viewer.css")))]
    (when (or require-assets? staged?)
      (let [vm (read-json-fixture valid-fixture-path)
            single-res (emit-html/render-single-file vm)
            dir-res (emit-html/render-directory vm)]
        (is (result/ok? single-res) (pr-str single-res))
        (is (result/ok? dir-res) (pr-str dir-res))
        (when (result/ok? single-res)
          (let [html (:value single-res)
                embedded (extract-inline-view-model-json html)]
            (is (some? embedded))
            (is (string/includes? html "tailwindcss"))
            (is (string/includes? html "citena-viewer-root"))
            (is (= 5 (get-in (json/parse-string embedded) ["summary" "total"])))))
        (when (result/ok? dir-res)
          (is (> (count (get-in dir-res [:value "viewer.js"])) 1000))
          (is (> (count (get-in dir-res [:value "viewer.css"])) 200)))))))
