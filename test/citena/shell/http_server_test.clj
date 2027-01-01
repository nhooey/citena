(ns citena.shell.http-server-test
  "Unit and security tests for GraalVM-safe `citena.shell.http-server` and CLI
  `citena render` / `citena serve` subcommands."
  (:require
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.cli.render :as cli-render]
   [citena.emit.html :as emit-html]
   [citena.result :as result]
   [citena.shell.http-server :as http-server]
   [citena.shell.view-cache :as view-cache]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.io File)
   (java.net URI)
   (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse HttpResponse$BodyHandlers)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.time Duration)))

(def ^:private render-fixture-dir "spec/fixtures/render/01-render-and-serve")
(def ^:private valid-vm-fixture "spec/fixtures/viewer/view-model.valid.json")

(def ^:private stub-viewer-files
  {"index.html" "<!doctype html><html><body><div id=\"citena-viewer-root\"></div></body></html>\n"
   "viewer.js" "console.log('citena-test-viewer');\n"
   "viewer.css" "body{margin:0;}\n"
   "view-model.json" "{\"schema_version\":1}\n"})

(defn- delete-tree!
  [^File root]
  (when (.exists root)
    (doseq [^File f (reverse (file-seq root))]
      (.delete f))))

(defn- send-http
  [^HttpClient client method url]
  (let [builder (-> (HttpRequest/newBuilder (URI/create url))
                    (.timeout (Duration/ofSeconds 5)))
        req (case method
              "GET" (.GET builder)
              "HEAD" (.method builder "HEAD" (HttpRequest$BodyPublishers/noBody))
              "POST" (.POST builder (HttpRequest$BodyPublishers/ofString "{}"))
              "PUT" (.PUT builder (HttpRequest$BodyPublishers/ofString "{}"))
              "DELETE" (.DELETE builder)
              (.method builder method (HttpRequest$BodyPublishers/noBody)))
        ^HttpResponse resp (.send client (.build req) (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :body (.body resp)
     :headers (into {}
                    (map (fn [[k vs]] [(string/lower-case k) (first vs)]))
                    (.map (.headers resp)))}))

(deftest validate-bind-address-and-port-guardrails-test
  (testing "allows loopback addresses without --allow-non-loopback"
    (doseq [host ["127.0.0.1" "::1" "[::1]" "localhost"]]
      (let [res (http-server/validate-bind-address host false)]
        (is (result/ok? res) (str "Expected loopback allowed for " host ": " (pr-str res)))
        (is (true? (get-in res [:value :loopback?]))))))

  (testing "refuses non-loopback addresses fail-closed with :serve/non-loopback-refused"
    (doseq [host ["0.0.0.0" "::" "192.0.2.10"]]
      (let [res (http-server/validate-bind-address host false)]
        (is (result/err? res) (str "Expected refusal for " host))
        (is (= :serve/non-loopback-refused (-> res :errors first :code))))))

  (testing "permits non-loopback addresses only when allow-non-loopback? is explicitly true"
    (let [res (http-server/validate-bind-address "0.0.0.0" true)]
      (is (result/ok? res) (pr-str res))
      (is (false? (get-in res [:value :loopback?])))))

  (testing "rejects blank host and out-of-range ports"
    (is (= :serve/invalid-bind (-> (http-server/validate-bind-address "   " false) :errors first :code)))
    (is (result/ok? (http-server/validate-port 0)))
    (is (result/ok? (http-server/validate-port 8080)))
    (is (result/ok? (http-server/validate-port 65535)))
    (is (= :serve/invalid-port (-> (http-server/validate-port -1) :errors first :code)))
    (is (= :serve/invalid-port (-> (http-server/validate-port 65536) :errors first :code)))))

(deftest local-http-server-serves-allowlisted-routes-with-strict-security-headers-test
  (let [srv-res (http-server/start-server! stub-viewer-files {:bind "127.0.0.1" :port 0})]
    (is (result/ok? srv-res) (pr-str srv-res))
    (let [{:keys [port url stop!]} (:value srv-res)
          base (subs url 0 (dec (count url)))
          client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofSeconds 5))
                     (.build))]
      (try
        (is (pos? port))
        (is (string/starts-with? url "http://127.0.0.1:"))

        (testing "GET serves all 5 allowlisted paths with strict CSP and X-Content-Type-Options: nosniff"
          (doseq [[path expected-ct expected-body]
                  [["/" "text/html; charset=utf-8" (get stub-viewer-files "index.html")]
                   ["/index.html" "text/html; charset=utf-8" (get stub-viewer-files "index.html")]
                   ["/viewer.js" "application/javascript; charset=utf-8" (get stub-viewer-files "viewer.js")]
                   ["/viewer.css" "text/css; charset=utf-8" (get stub-viewer-files "viewer.css")]
                   ["/view-model.json" "application/json; charset=utf-8" (get stub-viewer-files "view-model.json")]]]
            (let [resp (send-http client "GET" (str base path))]
              (is (= 200 (:status resp)) (str "GET " path))
              (is (= expected-ct (get-in resp [:headers "content-type"])) (str "Content-Type " path))
              (is (= http-server/content-security-policy
                     (get-in resp [:headers "content-security-policy"]))
                  (str "CSP " path))
              (is (= "nosniff" (get-in resp [:headers "x-content-type-options"])) (str "nosniff " path))
              (is (= expected-body (:body resp)) (str "Body " path)))))

        (testing "HEAD returns 200 with headers and empty body"
          (doseq [path ["/" "/view-model.json"]]
            (let [resp (send-http client "HEAD" (str base path))]
              (is (= 200 (:status resp)) (str "HEAD " path))
              (is (= "" (:body resp)) (str "HEAD body empty " path))
              (is (= http-server/content-security-policy
                     (get-in resp [:headers "content-security-policy"])))
              (is (= "nosniff" (get-in resp [:headers "x-content-type-options"]))))))

        (testing "mutating HTTP methods return 405 Method Not Allowed with Allow: GET, HEAD"
          (doseq [[method path] [["POST" "/view-model.json"]
                                 ["PUT" "/"]
                                 ["DELETE" "/viewer.js"]
                                 ["PATCH" "/index.html"]]]
            (let [resp (send-http client method (str base path))]
              (is (= 405 (:status resp)) (str method " " path))
              (is (= "GET, HEAD" (get-in resp [:headers "allow"])))
              (is (= http-server/content-security-policy
                     (get-in resp [:headers "content-security-policy"])))
              (is (= "nosniff" (get-in resp [:headers "x-content-type-options"]))))))

        (testing "unknown and traversal paths return 404 Not Found with security headers"
          (doseq [path ["/missing" "/viewer.js/extra" "/..%2Fetc%2Fpasswd" "/citena.yaml"]]
            (let [resp (send-http client "GET" (str base path))]
              (is (= 404 (:status resp)) (str "GET " path))
              (is (= http-server/content-security-policy
                     (get-in resp [:headers "content-security-policy"])))
              (is (= "nosniff" (get-in resp [:headers "x-content-type-options"]))))))
        (finally
          (stop!))))))

(deftest cli-serve-refuses-non-loopback-bind-with-exit-2-test
  (testing "citena serve --bind 0.0.0.0 exits 2 with :serve/non-loopback-refused"
    (let [res (cli/run-cli ["serve"
                            "--project" render-fixture-dir
                            "--source" (str "rfc=" render-fixture-dir "/sources")
                            "--bind" "0.0.0.0"
                            "--port" "0"])]
      (is (= 2 (:exit res)))
      (is (string/includes? (:err res) "serve/non-loopback-refused"))
      (is (string/includes? (:err res) "--allow-non-loopback"))))

  (testing "citena serve --bind 0.0.0.0 --format json emits structured error code"
    (let [res (cli/run-cli ["serve"
                            "--bind" "0.0.0.0"
                            "--format" "json"])
          parsed (json/parse-string (:out res) true)]
      (is (= 2 (:exit res)))
      (is (false? (:ok parsed)))
      (is (= "serve/non-loopback-refused" (get-in parsed [:errors 0 :code])))))

  (testing "citena serve --bind :: without --allow-non-loopback also exits 2"
    (let [res (cli/run-cli ["serve" "--bind" "::"])]
      (is (= 2 (:exit res)))
      (is (string/includes? (:err res) "serve/non-loopback-refused"))))

  (testing "citena serve with --allow-non-loopback passes validation and forwards bind opts"
    (let [captured (atom nil)
          vm (json/parse-string (slurp (io/file valid-vm-fixture) :encoding "UTF-8"))]
      (with-redefs [emit-html/load-viewer-assets
                    (fn [& _]
                      (result/ok {:index-template (slurp (io/resource "citena/viewer/index.html") :encoding "UTF-8")
                                  :single-file-template (slurp (io/resource "citena/viewer/single-file.html") :encoding "UTF-8")
                                  :viewer-js "console.log('stub');"
                                  :viewer-css "body{}"}))]
        (let [res (cli-render/handle-serve
                   "."
                   {:project render-fixture-dir
                    :source [(str "rfc=" render-fixture-dir "/sources")]
                    :enforcement (str render-fixture-dir "/effective-enforcement.yaml")
                    :no-cache true
                    :bind "0.0.0.0"
                    :port 0
                    :allow-non-loopback true}
                   "human"
                   (fn [files opts]
                     (reset! captured {:files files :opts opts})
                     (result/ok {:host (:bind opts) :port 12345 :url "http://0.0.0.0:12345/"})))]
          (is (map? vm))
          (is (= 0 (:exit res)) (pr-str res))
          (is (= "0.0.0.0" (get-in @captured [:opts :bind])))
          (is (true? (get-in @captured [:opts :allow-non-loopback])))
          (is (= ["index.html" "view-model.json" "viewer.css" "viewer.js"]
                 (vec (keys (:files @captured))))))))))

(deftest cli-render-json-md-html-check-and-flag-errors-test
  (let [tmp-dir (.toFile (Files/createTempDirectory "citena-render-cli-" (into-array FileAttribute [])))
        base-args ["--project" render-fixture-dir
                   "--source" (str "rfc=" render-fixture-dir "/sources")
                   "--enforcement" (str render-fixture-dir "/effective-enforcement.yaml")
                   "--no-cache"]]
    (try
      (testing "render --format json emits canonical view-model.json to stdout and supports --out + --check"
        (let [stdout-res (cli/run-cli (concat ["render" "--format" "json"] base-args))
              parsed (json/parse-string (:out stdout-res) true)
              out-file (.getPath (io/file tmp-dir "view-model.json"))]
          (is (= 0 (:exit stdout-res)) (:err stdout-res))
          (is (= 3 (get-in parsed [:summary :total])))
          (is (= {:cited 1 :original 1 :uncited 1} (get-in parsed [:summary :origin])))
          (is (= {:blocking 1 :advisory 0 :prompt_only 2} (get-in parsed [:summary :enforcement])))
          (let [write-res (cli/run-cli (concat ["render" "--format" "json" "--out" out-file] base-args))
                check-ok (cli/run-cli (concat ["render" "--format" "json" "--out" out-file "--check"] base-args))]
            (is (= 0 (:exit write-res)) (:err write-res))
            (is (= 0 (:exit check-ok)) (:err check-ok))
            (is (= (:out stdout-res) (slurp out-file :encoding "UTF-8")))
            (spit out-file "{}\n")
            (let [check-stale (cli/run-cli (concat ["render" "--format" "json" "--out" out-file "--check"] base-args))]
              (is (= 1 (:exit check-stale)))))))

      (testing "render --format md emits origin-separated GitHub-native CITATIONS.md"
        (let [md-res (cli/run-cli (concat ["render" "--format" "md"] base-args))
              out-file (.getPath (io/file tmp-dir "CITATIONS.md"))]
          (is (= 0 (:exit md-res)) (:err md-res))
          (is (string/includes? (:out md-res) "## Cited engineering advice"))
          (is (string/includes? (:out md-res) "## Personal preferences"))
          (is (string/includes? (:out md-res) "## Uncited rules"))
          (is (string/includes? (:out md-res) "https://archive.example.org/rfc9110"))
          (is (string/includes? (:out md-res) "http/retry-idempotent"))
          (let [write-res (cli/run-cli (concat ["render" "--format" "md" "--out" out-file] base-args))
                check-ok (cli/run-cli (concat ["render" "--format" "md" "--out" out-file "--check"] base-args))]
            (is (= 0 (:exit write-res)))
            (is (= 0 (:exit check-ok))))))

      (testing "render --format html supports both --single-file and multi-file --out directory"
        (let [staged? (and (some? (io/resource "citena/viewer/viewer.js"))
                           (some? (io/resource "citena/viewer/viewer.css")))
              run-html-checks
              (fn []
                (let [sf-res (cli/run-cli (concat ["render" "--format" "html" "--single-file"] base-args))
                      site-dir (.getPath (io/file tmp-dir "site"))
                      dir-res (cli/run-cli (concat ["render" "--format" "html" "--out" site-dir] base-args))
                      dir-chk (cli/run-cli (concat ["render" "--format" "html" "--out" site-dir "--check"] base-args))]
                  (is (= 0 (:exit sf-res)) (:err sf-res))
                  (is (string/includes? (:out sf-res) "<div id=\"citena-viewer-root\"></div>"))
                  (is (string/includes? (:out sf-res) "<script id=\"citena-view-model\" type=\"application/json\">"))
                  (is (= 0 (:exit dir-res)) (:err dir-res))
                  (is (= 0 (:exit dir-chk)) (:err dir-chk))
                  (doseq [f ["index.html" "viewer.js" "viewer.css" "view-model.json"]]
                    (is (.exists (io/file site-dir f)) (str "Missing static HTML output " f)))))]
          (if staged?
            (run-html-checks)
            (with-redefs [emit-html/load-viewer-assets
                          (fn [& _]
                            (result/ok {:index-template (slurp (io/resource "citena/viewer/index.html") :encoding "UTF-8")
                                        :single-file-template (slurp (io/resource "citena/viewer/single-file.html") :encoding "UTF-8")
                                        :viewer-js "console.log('stub');"
                                        :viewer-css "body{}"}))]
              (run-html-checks)))))

      (testing "render rejects conflicting or incomplete flag combinations with exit 2"
        (let [r1 (cli/run-cli ["render" "--format" "json" "--single-file"])
              r2 (cli/run-cli ["render" "--format" "md" "--check"])
              r3 (cli/run-cli ["render" "--format" "html"])
              r4 (cli/run-cli ["render" "--format" "xml"])]
          (is (= 2 (:exit r1)))
          (is (= 2 (:exit r2)))
          (is (= 2 (:exit r3)))
          (is (= 2 (:exit r4)))
          (is (string/includes? (:out r1) "cli/conflicting-flags"))
          (is (string/includes? (:err r2) "cli/missing-out"))
          (is (string/includes? (:err r3) "cli/missing-out"))
          (is (string/includes? (:err r4) "cli/invalid-format"))))

      (testing "render populates and reuses citena.shell.view-cache unless --no-cache is passed"
        (let [cache-dir (.getPath (io/file tmp-dir "views-cache"))
              no-cache-dir (.getPath (io/file tmp-dir "views-no-cache"))
              vm-calls (atom 0)
              orig-vm api/view-model
              cached-args ["--project" render-fixture-dir
                           "--source" (str "rfc=" render-fixture-dir "/sources")
                           "--enforcement" (str render-fixture-dir "/effective-enforcement.yaml")]]
          (with-redefs [view-cache/resolve-cache-dir (fn [_] cache-dir)
                        api/view-model (fn [& args]
                                         (swap! vm-calls inc)
                                         (apply orig-vm args))]
            (let [r1 (cli/run-cli (concat ["render" "--format" "json"] cached-args))
                  r2 (cli/run-cli (concat ["render" "--format" "md"] cached-args))]
              (is (= 0 (:exit r1)) (:err r1))
              (is (= 0 (:exit r2)) (:err r2))
              (is (= 1 @vm-calls) "Second render call should hit view-cache without recomputing api/view-model")
              (is (= 1 (count (filter #(string/ends-with? (.getName ^File %) ".json")
                                      (file-seq (io/file cache-dir))))))))
          (with-redefs [view-cache/resolve-cache-dir (fn [_] no-cache-dir)]
            (let [r3 (cli/run-cli (concat ["render" "--format" "json" "--no-cache"] cached-args))]
              (is (= 0 (:exit r3)) (:err r3))
              (is (not (.exists (io/file no-cache-dir))))))))

      (testing "render --help and serve --help document expected flags"
        (let [r-help (cli/run-cli ["render" "--help"])
              s-help (cli/run-cli ["serve" "--help"])]
          (is (= 0 (:exit r-help)))
          (is (string/includes? (:out r-help) "--single-file"))
          (is (string/includes? (:out r-help) "--no-cache"))
          (is (string/includes? (:out r-help) "--enforcement"))
          (is (string/includes? (:out r-help) "--check"))
          (is (= 0 (:exit s-help)))
          (is (string/includes? (:out s-help) "--bind"))
          (is (string/includes? (:out s-help) "--port"))
          (is (string/includes? (:out s-help) "--allow-non-loopback"))
          (is (string/includes? (:out s-help) "--enforcement"))))

      (finally
        (delete-tree! tmp-dir)))))
