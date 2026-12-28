(ns citena.capture-cmd-test
  (:require
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.capture-cmd :as capture-cmd]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute PosixFilePermissions)
   (java.util Base64)))

(defn- temp-dir
  [prefix]
  (str (Files/createTempDirectory prefix (into-array FileAttribute []))))

(defn- delete-tree!
  [dir]
  (when (and dir (bfs/exists? dir))
    (bfs/delete-tree dir)))

(defn- write-executable!
  [dir filename script-body]
  (let [p (bfs/path dir filename)]
    (spit (str p) script-body)
    (Files/setPosixFilePermissions p (PosixFilePermissions/fromString "rwxr-xr-x"))
    (str p)))

(deftest capture-defaults-and-untrusted-manifest-rejection-test
  (testing "shipped capture defaults load from resources/citena/defaults.yaml"
    (let [cap (defaults/section :capture)]
      (is (= 60 (:timeout_seconds cap)))
      (is (= 16777216 (:max_stdout_bytes cap)))))

  (testing "project manifests declaring capture commands fail closed with :capture/untrusted-command"
    (doseq [bad-cfg [{:capture {:commands {:git_file ["/bin/echo"]}}}
                     {:capture {:cmd ["/bin/echo"]}}
                     {:capture {:env_allowlist ["GITHUB_TOKEN"]}}
                     {:capture_cmds {:git_file ["/bin/echo"]}}
                     {:capture_commands {:git_file ["/bin/echo"]}}]]
      (let [res (defaults/validate-override bad-cfg)]
        (is (result/err? res))
        (is (= :capture/untrusted-command (-> res :errors first :code)))))))

(deftest capture-plugin-wire-protocol-and-containment-test
  (let [tmp (temp-dir "citena-capture-test-")
        out-dir (str (bfs/path tmp "out"))
        req-dump (str (bfs/path tmp "req.json"))
        env-dump (str (bfs/path tmp "env.txt"))]
    (try
      (let [stub-git (write-executable!
                      tmp "stub-git.sh"
                      (str "#!/usr/bin/env sh\n"
                           "cat > " req-dump "\n"
                           "printf 'SECRET=%s\\nAUTH=%s\\n' \"${UNRELATED_SECRET:-}\" \"${CITENA_TEST_TOKEN:-}\" > " env-dump "\n"
                           "cat <<'JSON'\n"
                           "{\"payload_utf8\":\"# Guide\\n\\nCanonical pinned paragraph.\\n\","
                           "\"format\":\"markdown\","
                           "\"suggested_rel_path\":\"vendor/docs/guide.md\","
                           "\"witness\":{\"witness_id\":\"w-git-guide\",\"kind\":\"git_file\","
                           "\"repo\":\"https://github.com/org/repo.git\","
                           "\"rev\":\"0123456789abcdef\","
                           "\"path\":\"docs/guide.md\"}}\n"
                           "JSON\n"))
            b64-payload (.encodeToString (Base64/getEncoder)
                                         (.getBytes "{\"status\":\"passed\"}\n" StandardCharsets/UTF_8))
            stub-ci (write-executable!
                     tmp "stub-ci.sh"
                     (str "#!/usr/bin/env sh\n"
                          "cat >/dev/null\n"
                          "cat <<'JSON'\n"
                          "{\"payload_base64\":\"" b64-payload "\","
                          "\"format\":\"json\","
                          "\"suggested_rel_path\":\"vendor/ci/run-42.json\","
                          "\"witness\":{\"witness_id\":\"w-ci-42\",\"kind\":\"ci_run\","
                          "\"repo\":\"https://github.com/org/repo\","
                          "\"run_id\":42,"
                          "\"commit\":\"0123456789abcdef\"},"
                          "\"attestation\":{\"tier\":\"ci_logged\","
                          "\"run_url\":\"https://github.com/org/repo/actions/runs/42\","
                          "\"workflow\":\"ci.yml\","
                          "\"commit\":\"0123456789abcdef\"}}\n"
                          "JSON\n"))]

        (testing "routes URL, scrubs env while forwarding allowlisted auth var, writes atomically, and validates SourceEntry"
          (let [res (capture-cmd/capture-url!
                     "https://github.com/org/repo/blob/main/docs/guide.md"
                     out-dir
                     {:capture-cmds {"git_file" [stub-git]}
                      :env-allowlist ["CITENA_TEST_TOKEN"]
                      :env-map {"PATH" (System/getenv "PATH")
                                "UNRELATED_SECRET" "top-secret-leak"
                                "CITENA_TEST_TOKEN" "allowed-token-123"}
                      :source-id "guide-src"})]
            (is (result/ok? res) (pr-str (:errors res)))
            (let [v (:value res)
                  req (json/parse-string (slurp req-dump) true)
                  env-out (slurp env-dump)
                  written-file (str (bfs/path out-dir "vendor/docs/guide.md"))
                  expected-sha (hash/sha256-bytes (.getBytes "# Guide\n\nCanonical pinned paragraph.\n"
                                                             StandardCharsets/UTF_8))]
              (is (= 1 (:protocol_version req)))
              (is (= "git_file" (:provider req)))
              (is (= "github-blob" (:route_id req)))
              (is (= "https://github.com/org/repo/blob/main/docs/guide.md" (:presentation_url req)))
              ;; Env scrubbing: unrelated secret stripped, explicitly allowlisted auth var forwarded.
              (is (string/includes? env-out "SECRET=\n"))
              (is (string/includes? env-out "AUTH=allowed-token-123\n"))
              ;; Snapshot written atomically inside out-dir with exact sha256.
              (is (bfs/exists? written-file))
              (is (= expected-sha (:snapshot_sha256 v)))
              (is (= expected-sha (get-in v [:source_entry :snapshot :sha256])))
              (is (= "https://github.com/org/repo/blob/main/docs/guide.md"
                     (get-in v [:source_entry :witness :presentation_url])))
              (is (result/ok? (schema/validate :citena/SourceEntry (:source_entry v)))))))

        (testing "supports payload_base64 and attaches attestation metadata"
          (let [res (capture-cmd/capture-url!
                     "https://github.com/org/repo/actions/runs/42"
                     out-dir
                     {:capture-cmds {"ci_run" [stub-ci]}
                      :source-id "ci-42"})]
            (is (result/ok? res) (pr-str (:errors res)))
            (is (= :ci_logged (get-in res [:value :source_entry :witness :attestation :tier])))
            (is (= "{\"status\":\"passed\"}\n"
                   (slurp (str (bfs/path out-dir "vendor/ci/run-42.json"))))))))

      (testing "rejects path traversal, oversized payloads, invalid JSON, stdout overflow, and timeout with zero partial files"
        (let [clean-out (str (bfs/path tmp "clean-out"))
              escape-stub (write-executable!
                           tmp "escape.sh"
                           (str "#!/usr/bin/env sh\n"
                                "cat >/dev/null\n"
                                "cat <<'JSON'\n"
                                "{\"payload_utf8\":\"bad\",\"format\":\"markdown\","
                                "\"suggested_rel_path\":\"../escape.md\","
                                "\"witness\":{\"witness_id\":\"w-esc\",\"kind\":\"git_file\","
                                "\"repo\":\"https://github.com/org/repo.git\",\"rev\":\"0123456789abcdef\",\"path\":\"x.md\"}}\n"
                                "JSON\n"))
              invalid-json-stub (write-executable!
                                 tmp "bad-json.sh"
                                 "#!/usr/bin/env sh\ncat >/dev/null\nprintf 'not-json'\n")
              overflow-stub (write-executable!
                             tmp "overflow.sh"
                             "#!/usr/bin/env sh\ncat >/dev/null\nhead -c 4096 /dev/zero | tr '\\0' 'a'\n")
              timeout-stub (write-executable!
                            tmp "timeout.sh"
                            "#!/usr/bin/env sh\ncat >/dev/null\nsleep 5\n")
              esc-res (capture-cmd/capture-url!
                       "https://github.com/org/repo/blob/main/x.md"
                       clean-out
                       {:capture-cmds {"git_file" [escape-stub]}})
              bad-json-res (capture-cmd/capture-url!
                            "https://github.com/org/repo/blob/main/x.md"
                            clean-out
                            {:capture-cmds {"git_file" [invalid-json-stub]}})
              overflow-res (capture-cmd/capture-url!
                            "https://github.com/org/repo/blob/main/x.md"
                            clean-out
                            {:capture-cmds {"git_file" [overflow-stub]}
                             :max-stdout-bytes 512})
              timeout-res (capture-cmd/capture-url!
                           "https://github.com/org/repo/blob/main/x.md"
                           clean-out
                           {:capture-cmds {"git_file" [timeout-stub]}
                            :timeout-ms 150})
              oversized-res (capture-cmd/capture-url!
                             "https://github.com/org/repo/blob/main/x.md"
                             clean-out
                             {:capture-cmds {"git_file" [(str (bfs/path tmp "stub-git.sh"))]}
                              :max-file-bytes 8})]
          (is (result/err? esc-res))
          (is (= :capture/invalid-json (-> bad-json-res :errors first :code)))
          (is (= :capture/stdout-limit-exceeded (-> overflow-res :errors first :code)))
          (is (= :capture/timeout (-> timeout-res :errors first :code)))
          (is (= :capture/payload-too-large (-> oversized-res :errors first :code)))
          ;; Zero partial files created on any error.
          (is (not (bfs/exists? clean-out)))
          (is (not (bfs/exists? (str (bfs/path tmp "escape.md")))))))
      (finally
        (delete-tree! tmp)))))

(deftest cli-capture-pin-url-and-offline-isolation-test
  (let [tmp (temp-dir "citena-cli-capture-")
        out-dir (str (bfs/path tmp "snapshots"))
        proj-dir (str (bfs/path tmp "project"))
        sentinel (str (bfs/path tmp "plugin-invoked"))]
    (try
      (bfs/create-dirs proj-dir)
      (let [stub (write-executable!
                  tmp "stub-capture.sh"
                  (str "#!/usr/bin/env sh\n"
                       "cat >/dev/null\n"
                       "printf 'called' > " sentinel "\n"
                       "cat <<'JSON'\n"
                       "{\"payload_utf8\":\"# Architecture\\n\\nCaptured canonical paragraph for pinning.\\n\","
                       "\"format\":\"markdown\","
                       "\"suggested_rel_path\":\"docs/arch.md\","
                       "\"witness\":{\"witness_id\":\"w-arch\",\"kind\":\"git_file\","
                       "\"repo\":\"https://github.com/org/repo.git\","
                       "\"rev\":\"0123456789abcdef\","
                       "\"path\":\"docs/arch.md\"}}\n"
                       "JSON\n"))
            user-cfg (str (bfs/path tmp "user-config.yaml"))]
        (spit user-cfg (str "capture:\n  commands:\n    git_file:\n      - " stub "\n"))

        (testing "citena snapshot capture emits schema-validated YAML and JSON SourceEntry and writes snapshot"
          (let [cap-yaml (cli/run-cli ["snapshot" "capture"
                                       "https://github.com/org/repo/blob/main/docs/arch.md"
                                       "--out" out-dir
                                       "--source-id" "arch-src"
                                       "--user-config" user-cfg])
                cap-json (cli/run-cli ["snapshot" "capture"
                                       "https://github.com/org/repo/blob/main/docs/arch.md"
                                       "--out" out-dir
                                       "--source-id" "arch-src"
                                       "--user-config" user-cfg
                                       "--format" "json"])
                parsed-yaml (yaml/parse-string (:out cap-yaml))
                parsed-json (json/parse-string (:out cap-json) true)]
            (is (= 0 (:exit cap-yaml)) (:err cap-yaml))
            (is (result/ok? parsed-yaml))
            (is (result/ok? (schema/validate :citena/SourceEntry
                                             (schema/decode :citena/SourceEntry (:value parsed-yaml)))))
            (is (= 0 (:exit cap-json)) (:err cap-json))
            (is (= "docs/arch.md" (:path parsed-json)))
            (is (bfs/exists? (str (bfs/path out-dir "docs/arch.md"))))))

        (testing "citena pin --url captures snapshot and delegates into pure offline pin verified :fresh"
          (let [pin-res (cli/run-cli ["pin"
                                      "--url" "https://github.com/org/repo/blob/main/docs/arch.md"
                                      "--out" out-dir
                                      "--source-id" "arch-src"
                                      "--user-config" user-cfg
                                      "--container-kind" "paragraph"
                                      "--heading-path" "architecture"
                                      "--index" "0"
                                      "--exact" "Captured canonical paragraph"
                                      "--format" "json"])
                parsed (json/parse-string (:out pin-res) true)
                source-entry (get-in parsed [:capture :source_entry])
                cit (schema/decode :citena/Citation (:citation parsed))
                verify-res (api/verify
                            {:sources {:schema_version 1
                                       :sources {"arch-src" (schema/decode :citena/SourceEntry source-entry)}}
                             :citations {:schema_version 1
                                         :citations [cit]}}
                            {:source-store {"arch-src" {"docs/arch.md" (slurp (str (bfs/path out-dir "docs/arch.md")))}}})]
            (is (= 0 (:exit pin-res)) (:err pin-res))
            (is (= "fresh" (get-in parsed [:resolved :verified_status])))
            (is (result/ok? verify-res) (pr-str (:errors verify-res)))
            (is (true? (get-in verify-res [:value :passed?])))))

        (testing "project manifest declaring capture commands fails closed with CLI exit 2"
          (spit (str (bfs/path proj-dir "citena.yaml"))
                "capture:\n  commands:\n    git_file:\n      - /bin/echo\n")
          (let [bad (cli/run-cli ["snapshot" "capture"
                                  "https://github.com/org/repo/blob/main/docs/arch.md"
                                  "--out" (str (bfs/path tmp "should-not-exist"))
                                  "--project" proj-dir
                                  "--capture-cmd" (str "git_file=" stub)])]
            (is (= 2 (:exit bad)))
            (is (string/includes? (:err bad) "capture/untrusted-command"))
            (is (not (bfs/exists? (str (bfs/path tmp "should-not-exist")))))))

        (testing "offline commands never invoke capture plugins even when user capture config exists"
          (bfs/delete-if-exists sentinel)
          (let [doc-text (slurp (str (bfs/path out-dir "docs/arch.md")))
                snap-sha (hash/sha256-bytes (.getBytes doc-text StandardCharsets/UTF_8))
                pinned (:citation (:value (api/pin doc-text
                                                   {:source_id "arch-src"
                                                    :path "docs/arch.md"
                                                    :mode :cite
                                                    :span {:exact "Captured canonical paragraph"
                                                           :match_mode :raw_markdown}})))]
            (spit (str (bfs/path proj-dir "citena.yaml")) "policy:\n  require_public: false\n")
            (spit (str (bfs/path proj-dir "sources.yaml"))
                  (str "schema_version: 1\n"
                       "sources:\n"
                       "  arch-src:\n"
                       "    path: docs/arch.md\n"
                       "    snapshot:\n"
                       "      sha256: \"" snap-sha "\"\n"
                       "    witness:\n"
                       "      witness_id: w-arch\n"
                       "      kind: git_file\n"
                       "      repo: https://github.com/org/repo.git\n"
                       "      rev: 0123456789abcdef\n"
                       "      path: docs/arch.md\n"))
            (spit (str (bfs/path proj-dir "citations.yaml"))
                  (:value (yaml/emit-string {:schema_version 1 :citations [pinned]})))
            (doseq [args [["verify" "--project" proj-dir "--graph-only"]
                          ["drift" "--project" proj-dir "--source" (str "arch-src=" out-dir)]
                          ["recover" "--project" proj-dir "--source" (str "arch-src=" out-dir)]
                          ["pin" "--file" (str (bfs/path out-dir "docs/arch.md")) "--preview"]]]
              (let [r (cli/run-cli args)]
                (is (= 0 (:exit r)) (str "Failed offline cmd " args ": " (:out r) (:err r)))
                (is (not (bfs/exists? sentinel)) (str "Capture plugin invoked during offline cmd " args)))))))
      (finally
        (delete-tree! tmp)))))
