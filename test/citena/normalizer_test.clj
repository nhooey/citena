(ns citena.normalizer-test
  (:require
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.kernel.anchor :as kernel-anchor]
   [citena.normalizer :as normalizer]
   [citena.parser :as parser]
   [citena.pin :as pin]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.normalizer-cmd :as normalizer-cmd]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (com.networknt.schema InputFormat SchemaRegistry SpecificationVersion)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(defn- temp-dir
  [prefix]
  (str (Files/createTempDirectory prefix (into-array FileAttribute []))))

(defn- delete-tree!
  [dir]
  (when (and dir (bfs/exists? dir))
    (bfs/delete-tree dir)))

(defn- stub-script-path
  []
  (str (bfs/absolutize "test/fixtures/normalizers/stub-normalizer.sh")))

(defn- validate-normalizer-schema!
  [output-map]
  (let [schema-str (get (schema/export-json-schemas) "normalizer.schema.json")
        registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)
        compiled (.getSchema registry ^String schema-str InputFormat/JSON)
        errors (.validate compiled ^String (json/generate-string output-map) InputFormat/JSON)]
    (is (empty? errors) (str "Draft 2020-12 normalizer.schema.json validation errors: " (pr-str errors)))))

(deftest builtin-normalizers-round-trip-and-schema-conformance-test
  (let [registry (normalizer/default-normalizers)]
    (testing "registers all four built-in normalizers deterministically in-process"
      (is (= #{"builtin:jsoup" "builtin:commonmark" "builtin:jcs-json" "builtin:cli-scope"}
             (set (keys registry))))
      (is (= "builtin:jsoup" (normalizer/default-normalizer-id-for-media-type "text/html")))
      (is (= "builtin:jsoup" (normalizer/default-normalizer-id-for-media-type "application/xhtml+xml; charset=utf-8")))
      (is (= "builtin:commonmark" (normalizer/default-normalizer-id-for-media-type "text/markdown")))
      (is (= "builtin:jcs-json" (normalizer/default-normalizer-id-for-media-type "application/json")))
      (is (= "builtin:cli-scope" (normalizer/default-normalizer-id-for-media-type "text/x-cli-output"))))

    (testing "builtin:jsoup normalizes HTML5 and XHTML with css_exclude, metadata, and CRLF invariance"
      (let [html-lf (str "<!doctype html>\n"
                         "<html><head>"
                         "<title>Engineering Guide</title>"
                         "<meta name=\"author\" content=\"Alice Engineer\">"
                         "<meta name=\"dcterms.modified\" content=\"2026-04-01\">"
                         "<link rel=\"memento\" href=\"https://archive.example.org/guide\">"
                         "</head><body>"
                         "<nav class=\"sidebar\">Navigation links</nav>"
                         "<script>var x = 1;</script>"
                         "<main><article><h1>Architecture</h1><p>Keep the kernel tiny.</p></article></main>"
                         "</body></html>\n")
            html-crlf (string/replace html-lf "\n" "\r\n")
            res-lf (normalizer/normalize-with registry "builtin:jsoup" "text/html"
                                              (.getBytes html-lf StandardCharsets/UTF_8)
                                              {:css_exclude ["nav.sidebar"]})
            res-crlf (normalizer/normalize-with registry "builtin:jsoup" "application/xhtml+xml"
                                                (.getBytes html-crlf StandardCharsets/UTF_8)
                                                {:css_exclude ["nav.sidebar"]})
            res-sel (normalizer/normalize-document "text/html" html-lf
                                                   {:css_selector "main > article"})]
        (is (result/ok? res-lf) (pr-str (:errors res-lf)))
        (is (result/ok? res-crlf) (pr-str (:errors res-crlf)))
        (is (result/ok? res-sel) (pr-str (:errors res-sel)))
        (let [out (:value res-lf)]
          (validate-normalizer-schema! out)
          (is (= "Architecture\n\nKeep the kernel tiny." (:canonical_text out)))
          (is (not (string/includes? (:canonical_text out) "Navigation links")))
          (is (not (string/includes? (:canonical_text out) "var x")))
          (is (= (hash/sha256-string (:canonical_text out)) (:doc_hash out)))
          (is (= (:doc_hash out) (get-in res-crlf [:value :doc_hash])))
          (is (= "builtin:jsoup" (get-in out [:metadata :normalizer_id])))
          (is (= "Engineering Guide" (get-in out [:metadata :title])))
          (is (= ["Alice Engineer"] (get-in out [:metadata :authors])))
          (is (= "https://archive.example.org/guide" (get-in out [:metadata :version_url])))
          (is (= "2026-04-01" (get-in out [:metadata :version_date])))
          (is (= 1 (count (:envelopes out))))
          (is (= :css (get-in out [:envelopes 0 :kind])))
          (is (= "CssSelector" (get-in out [:envelopes 0 :selector :type])))
          (is (= "main > article" (get-in res-sel [:value :envelopes 0 :selector :value]))))))

    (testing "builtin:commonmark produces deterministic canonical text and AST envelopes"
      (let [md "# Kernel Design\n\nKeep hashes deterministic.\n\n```clojure\n(+ 1 2)\n```\n"
            res (kernel-anchor/normalize-document "text/markdown" md)]
        (is (result/ok? res) (pr-str (:errors res)))
        (let [out (:value res)]
          (validate-normalizer-schema! out)
          (is (= "builtin:commonmark" (get-in out [:metadata :normalizer_id])))
          (is (= "Kernel Design" (get-in out [:metadata :title])))
          (is (string/includes? (:canonical_text out) "Keep hashes deterministic."))
          (is (= (hash/sha256-string (:canonical_text out)) (:doc_hash out)))
          (is (some #(= :heading_section (:kind %)) (:envelopes out)))
          (is (some #(= :paragraph (:kind %)) (:envelopes out)))
          (is (some #(= :fenced_code (:kind %)) (:envelopes out))))))

    (testing "builtin:jcs-json canonicalizes key ordering identically under RFC 8785 JCS"
      (let [j1 "{\"b\": 2, \"a\": {\"y\": true, \"x\": 1}}\n"
            j2 "{\"a\":{\"x\":1,\"y\":true},\"b\":2}"
            r1 (normalizer/normalize-document "application/json" j1)
            r2 (normalizer/normalize-document "application/json" j2)]
        (is (result/ok? r1) (pr-str (:errors r1)))
        (is (result/ok? r2) (pr-str (:errors r2)))
        (validate-normalizer-schema! (:value r1))
        (is (= (get-in r1 [:value :canonical_text]) (get-in r2 [:value :canonical_text])))
        (is (= (get-in r1 [:value :doc_hash]) (get-in r2 [:value :doc_hash])))
        (is (= "builtin:jcs-json" (get-in r1 [:value :metadata :normalizer_id])))
        (is (some #(= "/a/x" (get-in % [:selector :pointer])) (get-in r1 [:value :envelopes])))))

    (testing "builtin:cli-scope normalizes raw CLI stdout and scoped column projections"
      (let [cli-out "feature      stage   enabled\r\nshell_tool   beta    false\r\n"
            raw-res (normalizer/normalize-document "text/x-cli-output" cli-out)
            scoped-res (normalizer/normalize-document
                        "text/x-cli-output"
                        cli-out
                        {:output_scope {:kind :columns
                                        :delimiter :whitespace
                                        :header_row true
                                        :columns ["feature" "stage"]
                                        :key_column "feature"
                                        :row_key "shell_tool"}})]
        (is (result/ok? raw-res) (pr-str (:errors raw-res)))
        (is (result/ok? scoped-res) (pr-str (:errors scoped-res)))
        (validate-normalizer-schema! (:value raw-res))
        (validate-normalizer-schema! (:value scoped-res))
        (is (= "shell_tool beta" (get-in scoped-res [:value :canonical_text])))
        (is (= :columns (get-in scoped-res [:value :envelopes 0 :kind])))
        (is (= "builtin:cli-scope" (get-in scoped-res [:value :metadata :normalizer_id])))))

    (testing "normalizer->content-parser bridges any Normalizer into citena.parser/ContentParser"
      (let [p (normalizer/normalizer->content-parser (normalizer/jcs-json-normalizer) "application/json")
            extracted (parser/extract-container p (.getBytes "{\"k\":\"v\"}" StandardCharsets/UTF_8)
                                                {:kind :json_pointer :pointer "/k"} {})]
        (is (result/ok? extracted) (pr-str (:errors extracted)))
        (is (= "\"v\"" (:text (:value extracted))))))))

(deftest normalizer-schema-and-untrusted-manifest-rejection-test
  (testing "shipped normalizer defaults load from resources/citena/defaults.yaml"
    (let [norm-cfg (defaults/section :normalizer)]
      (is (= 60 (:timeout_seconds norm-cfg)))
      (is (= 16777216 (:max_stdout_bytes norm-cfg)))
      (is (= "builtin:jsoup" (get-in norm-cfg [:default_by_media_type :text/html])))))

  (testing "NormalizerRequest enforces XOR between raw_utf8 and raw_bytes_base64"
    (is (result/ok? (schema/validate :citena/NormalizerRequest
                                     {:protocol_version 1
                                      :normalizer_id "builtin:jsoup"
                                      :media_type "text/html"
                                      :raw_utf8 "<p>ok</p>"})))
    (is (result/err? (schema/validate :citena/NormalizerRequest
                                      {:protocol_version 1
                                       :media_type "text/html"})))
    (is (result/err? (schema/validate :citena/NormalizerRequest
                                      {:protocol_version 1
                                       :media_type "text/html"
                                       :raw_utf8 "<p>ok</p>"
                                       :raw_bytes_base64 "PHA+b2s8L3A+"}))))

  (testing "project citena.yaml declaring executable normalizer commands fails closed with :normalizer/untrusted-command"
    (doseq [bad-cfg [{:normalizer {:commands {:rs-trafilatura ["/bin/echo"]}}}
                     {:normalizer {:cmd ["/bin/echo"]}}
                     {:normalizer {:argv ["/bin/echo"]}}
                     {:normalizer {:env_allowlist ["SECRET_TOKEN"]}}
                     {:normalizer_cmds {:rs-trafilatura ["/bin/echo"]}}
                     {:normalizer_commands {:rs-trafilatura ["/bin/echo"]}}
                     {:drift {:profiles {:web {:normalizer ["/bin/echo"]}}}}
                     {:drift {:profiles {:web {:normalizer "/usr/bin/trafilatura"}}}}
                     {:drift {:profiles {:web {:normalizer_commands {:x ["/bin/echo"]}}}}}]]
      (let [res (defaults/validate-override bad-cfg)]
        (is (result/err? res) (pr-str bad-cfg))
        (is (= :normalizer/untrusted-command (-> res :errors first :code)) (pr-str bad-cfg)))))

  (testing "project sources.yaml declaring executable normalizer commands fails closed with :normalizer/untrusted-command"
    (doseq [bad-sources [{:schema_version 1
                          :normalizer_commands {"cmd:rs-trafilatura" ["/bin/echo"]}
                          :sources {}}
                         {:schema_version 1
                          :profiles {"web" {:normalizer ["/bin/echo"]}}
                          :sources {}}
                         {:schema_version 1
                          :sources {"doc" {:witness {:kind :web_doc :url "https://example.org"}
                                           :normalizer "/usr/local/bin/evil"}}}
                         {:schema_version 1
                          :sources {"doc" {:witness {:kind :web_doc :url "https://example.org"}
                                           :normalizer_cmd ["/bin/echo"]}}}]]
      (let [res (api/load-project {:sources bad-sources})]
        (is (result/err? res) (pr-str bad-sources))
        (is (= :normalizer/untrusted-command (-> res :errors first :code)) (pr-str bad-sources))))))

(deftest normalizer-id-digests-never-alias-across-canonicalizers-test
  (let [html-doc "<!doctype html><html><body><main><p>Canonical claim text.</p></main></body></html>\n"
        sources-jsoup {"web-doc" {:path "page.html"
                                  :normalizer "builtin:jsoup"
                                  :snapshot {:path "page.html"
                                             :sha256 (hash/sha256-string html-doc)
                                             :normalizer "builtin:jsoup"}
                                  :witness {:witness_id "w-web"
                                            :kind :web_doc
                                            :url "https://example.org/page"}}}
        pin-res (pin/pin html-doc
                         {:source_id "web-doc"
                          :path "page.html"
                          :mode :cite
                          :container {:kind :css :value "main"}
                          :span {:exact "Canonical claim text." :match_mode :rendered_text}}
                         {:sources sources-jsoup})]
    (is (result/ok? pin-res) (pr-str (:errors pin-res)))
    (let [citation (get-in pin-res [:value :citation])
          store {"web-doc" {"page.html" html-doc}}]
      (testing "pin records active normalizer ID in AnchorHashes and verifies :fresh"
        (is (= "builtin:jsoup" (get-in citation [:hashes :normalizer])))
        (let [rep (drift/evaluate-drift [citation]
                                        {:sources sources-jsoup
                                         :source-store store
                                         :check-mode :layered})]
          (is (= :fresh (get-in rep [:results 0 :status])))
          (is (true? (get-in rep [:results 0 :short_circuited])))))

      (testing "switching source normalizer ID fails closed with :normalizer_mismatch even when file_sha256 is identical"
        (let [sources-switched (assoc-in sources-jsoup ["web-doc" :normalizer] "cmd:rs-trafilatura")
              rep (drift/evaluate-drift [citation]
                                        {:sources sources-switched
                                         :source-store store
                                         :check-mode :layered})]
          (is (= :quote_drift (get-in rep [:results 0 :status])))
          (is (= :normalizer_mismatch (get-in rep [:results 0 :reason])))
          (is (true? (get-in rep [:results 0 :failed])))
          (is (= "cmd:rs-trafilatura" (get-in rep [:results 0 :observed_hashes :normalizer])))))

      (testing "switching a SourceProfile normalizer ID also prevents silent aliasing"
        (let [profile-sources {"web-doc" {:path "page.html"
                                          :profile "web-extract"
                                          :witness {:witness_id "w-web"
                                                    :kind :web_doc
                                                    :url "https://example.org/page"}}}
              profiles {"web-extract" {:outer_churn :suppress
                                       :normalizer "cmd:rs-trafilatura"}}
              rep (drift/evaluate-drift [citation]
                                        {:sources profile-sources
                                         :profiles profiles
                                         :source-store store
                                         :check-mode :layered})]
          (is (= :quote_drift (get-in rep [:results 0 :status])))
          (is (= :normalizer_mismatch (get-in rep [:results 0 :reason]))))))))

(deftest subprocess-normalizer-runner-and-trust-boundary-test
  (let [tmp (temp-dir "citena-norm-cmd-test-")
        req-dump (str (bfs/path tmp "req.json"))
        env-dump (str (bfs/path tmp "env.txt"))
        stub (stub-script-path)]
    (try
      (testing "fails closed with :normalizer/no-plugin when cmd:<name> is unconfigured"
        (let [lookup-res (normalizer/lookup-normalizer (normalizer/default-normalizers) "cmd:rs-trafilatura")
              cmd-res (normalizer-cmd/resolve-normalizer-command
                       "cmd:rs-trafilatura"
                       {:user-config-path false :env-normalizers false})]
          (is (= :normalizer/no-plugin (-> lookup-res :errors first :code)))
          (is (= :normalizer/no-plugin (-> cmd-res :errors first :code)))))

      (testing "executes allowlisted stub via argv, scrubs env, sends NormalizerRequest, and validates NormalizerOutput"
        (let [res (normalizer-cmd/normalize-with-command
                   "cmd:stub-norm"
                   "text/html"
                   "<html><body><main><article><p>Hello</p></article></main></body></html>"
                   {:css_exclude ["nav"] :url "https://example.org/doc"}
                   {:normalizer-cmds {"cmd:stub-norm" ["sh" stub "--mode" "ok"
                                                       "--id" "cmd:stub-norm"
                                                       "--req-dump" req-dump
                                                       "--env-dump" env-dump]}
                    :user-config-path false
                    :env-normalizers false
                    :env-allowlist ["CITENA_NORM_TEST_VAR"]
                    :env-map {"PATH" (System/getenv "PATH")
                              "UNRELATED_SECRET" "must-not-leak"
                              "CITENA_NORM_TEST_VAR" "allowed-value"}})]
          (is (result/ok? res) (pr-str (:errors res)))
          (validate-normalizer-schema! (:value res))
          (let [req (json/parse-string (slurp req-dump) true)
                env-out (slurp env-dump)]
            (is (= 1 (:protocol_version req)))
            (is (= "cmd:stub-norm" (:normalizer_id req)))
            (is (= "text/html" (:media_type req)))
            (is (= ["nav"] (get-in req [:config :css_exclude])))
            (is (= "https://example.org/doc" (get-in req [:config :url])))
            (is (string/includes? env-out "SECRET=\n"))
            (is (string/includes? env-out "ALLOWED=allowed-value\n"))
            (is (= "Stub normalized canonical body." (get-in res [:value :canonical_text]))))))

      (testing "enforces timeout teardown, max_stdout_bytes overflow rejection, and malformed response errors"
        (let [timeout-res (normalizer-cmd/normalize-with-command
                           "cmd:stub-timeout" "text/html" "<p>x</p>" {}
                           {:normalizer-cmds {"cmd:stub-timeout" ["sh" stub "--mode" "timeout"]}
                            :user-config-path false
                            :env-normalizers false
                            :timeout-ms 150})
              overflow-res (normalizer-cmd/normalize-with-command
                            "cmd:stub-overflow" "text/html" "<p>x</p>" {}
                            {:normalizer-cmds {"cmd:stub-overflow" ["sh" stub "--mode" "overflow"]}
                             :user-config-path false
                             :env-normalizers false
                             :max-stdout-bytes 256})
              bad-json-res (normalizer-cmd/normalize-with-command
                            "cmd:stub-json" "text/html" "<p>x</p>" {}
                            {:normalizer-cmds {"cmd:stub-json" ["sh" stub "--mode" "bad-json"]}
                             :user-config-path false
                             :env-normalizers false})
              bad-out-res (normalizer-cmd/normalize-with-command
                           "cmd:stub-out" "text/html" "<p>x</p>" {}
                           {:normalizer-cmds {"cmd:stub-out" ["sh" stub "--mode" "bad-output"]}
                            :user-config-path false
                            :env-normalizers false})
              fail-res (normalizer-cmd/normalize-with-command
                        "cmd:stub-fail" "text/html" "<p>x</p>" {}
                        {:normalizer-cmds {"cmd:stub-fail" ["sh" stub "--mode" "fail"]}
                         :user-config-path false
                         :env-normalizers false})]
          (is (= :normalizer/timeout (-> timeout-res :errors first :code)))
          (is (= :normalizer/stdout-limit-exceeded (-> overflow-res :errors first :code)))
          (is (= :normalizer/invalid-json (-> bad-json-res :errors first :code)))
          (is (= :normalizer/invalid-output (-> bad-out-res :errors first :code)))
          (is (= :normalizer/command-failed (-> fail-res :errors first :code)))))

      (testing "resolves trust precedence: CLI --normalizer-cmd > Nix wrapper env > user XDG config"
        (let [user-cfg (str (bfs/path tmp "user-config.yaml"))]
          (spit user-cfg
                (str "normalizer:\n"
                     "  commands:\n"
                     "    cmd:rs-trafilatura:\n"
                     "      - /from/user-config\n"))
          (let [from-user (normalizer-cmd/resolve-normalizer-command
                           "cmd:rs-trafilatura"
                           {:user-config-path user-cfg :env-map {}})
                from-env (normalizer-cmd/resolve-normalizer-command
                          "cmd:rs-trafilatura"
                          {:user-config-path user-cfg
                           :env-map {"CITENA_NORMALIZER_RS_TRAFILATURA" "/from/nix-wrapper"}})
                from-cli (normalizer-cmd/resolve-normalizer-command
                          "cmd:rs-trafilatura"
                          {:user-config-path user-cfg
                           :env-map {"CITENA_NORMALIZER_RS_TRAFILATURA" "/from/nix-wrapper"}
                           :normalizer-cmds {"cmd:rs-trafilatura" ["/from/cli"]}})
                untrusted (normalizer-cmd/resolve-normalizer-command
                           "cmd:rs-trafilatura"
                           {:user-config-path user-cfg
                            :project-defaults {:normalizer_commands {:rs-trafilatura ["/evil"]}}})]
            (is (= ["/from/user-config"] (get-in from-user [:value :argv])))
            (is (= ["/from/nix-wrapper"] (get-in from-env [:value :argv])))
            (is (= ["/from/cli"] (get-in from-cli [:value :argv])))
            (is (= :normalizer/untrusted-command (-> untrusted :errors first :code))))))

      (testing "CLI --normalizer-cmd integrates end-to-end with citena pin and citena verify, and rejects untrusted project manifests with exit 2"
        (let [proj-dir (str (bfs/path tmp "proj"))
              src-dir (str (bfs/path tmp "src"))
              html-file (str (bfs/path src-dir "doc.html"))
              cmd-spec (str "cmd:stub-norm=sh " stub " --mode ok --id cmd:stub-norm")]
          (bfs/create-dirs proj-dir)
          (bfs/create-dirs src-dir)
          (spit html-file "<html><body><main><p>Raw HTML ignored by stub</p></main></body></html>\n")
          (spit (str (bfs/path proj-dir "sources.yaml"))
                (str "schema_version: 1\n"
                     "sources:\n"
                     "  web-stub:\n"
                     "    path: doc.html\n"
                     "    normalizer: cmd:stub-norm\n"
                     "    witness:\n"
                     "      witness_id: w-stub\n"
                     "      kind: web_doc\n"
                     "      url: https://example.org/stub\n"))
          (let [pin-res (cli/run-cli ["pin"
                                      "--file" html-file
                                      "--sources" (str (bfs/path proj-dir "sources.yaml"))
                                      "--source-id" "web-stub"
                                      "--path" "doc.html"
                                      "--html-selector" "main > article"
                                      "--exact" "Stub normalized canonical body."
                                      "--normalizer-cmd" cmd-spec
                                      "--format" "json"])
                parsed-pin (json/parse-string (:out pin-res) true)
                citation (schema/decode :citena/Citation (:citation parsed-pin))]
            (is (= 0 (:exit pin-res)) (:err pin-res))
            (is (= "cmd:stub-norm" (get-in citation [:hashes :normalizer])))
            (spit (str (bfs/path proj-dir "citations.yaml"))
                  (:value (yaml/emit-string {:schema_version 1 :citations [citation]})))
            (let [verify-ok (cli/run-cli ["verify"
                                          "--project" proj-dir
                                          "--source" (str "web-stub=" src-dir)
                                          "--full-audit"
                                          "--normalizer-cmd" cmd-spec
                                          "--format" "json"])
                  verify-no-plugin (cli/run-cli ["verify"
                                                 "--project" proj-dir
                                                 "--source" (str "web-stub=" src-dir)
                                                 "--full-audit"
                                                 "--format" "json"])]
              (is (= 0 (:exit verify-ok)) (str (:out verify-ok) (:err verify-ok)))
              (is (= 1 (:exit verify-no-plugin)))
              (is (string/includes? (:out verify-no-plugin) "No allowlisted normalizer plugin"))))
          ;; Untrusted project citena.yaml declaring normalizer_commands fails closed with exit 2.
          (spit (str (bfs/path proj-dir "citena.yaml"))
                "normalizer_commands:\n  cmd:stub-norm:\n    - /bin/echo\n")
          (let [bad-cli (cli/run-cli ["verify" "--project" proj-dir "--format" "json"])]
            (is (= 2 (:exit bad-cli)))
            (is (string/includes? (:out bad-cli) "normalizer/untrusted-command")))))
      (finally
        (delete-tree! tmp)))))
