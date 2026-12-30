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
   [citena.shell.proc :as shell-proc]
   [citena.watch :as watch]
   [citena.yaml :as yaml]
   [clojure.java.process :as proc]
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
                           "\"witness\":{\"witness_id\":\"w-git-guide\",\"kind\":\"vcs_file\","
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
                     {:capture-cmds {"github_actions" [stub-ci]}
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
                                "\"witness\":{\"witness_id\":\"w-esc\",\"kind\":\"vcs_file\","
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
                       "\"witness\":{\"witness_id\":\"w-arch\",\"kind\":\"vcs_file\","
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
            (is (true? (get-in verify-res [:value :passed])))))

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
                       "      kind: vcs_file\n"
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

(deftest custom-yaml-provider-capture-stores-and-fetch-cache-test
  (let [tmp (temp-dir "citena-fetch-cache-test-")
        req-dump (str (bfs/path tmp "req.json"))
        cache-file (str (bfs/path tmp "cache" "fetch-cache.yaml"))
        out-dir (str (bfs/path tmp "snaps"))]
    (try
      (let [stub-gitlab (write-executable!
                         tmp "stub-gitlab.sh"
                         (str "#!/usr/bin/env sh\n"
                              "cat > " req-dump "\n"
                              "cat <<'JSON'\n"
                              "{\"payload_utf8\":\"{\\\"description\\\":\\\"# MR 17\\\\n\\\\nCustom GitLab MR body.\\\\n\\\"}\\n\","
                              "\"format\":\"json\","
                              "\"suggested_rel_path\":\"gitlab/mr-17.json\","
                              "\"etag\":\"\\\"gl-etag-1\\\"\",\"last_modified\":\"Tue, 01 Apr 2026 12:00:00 GMT\","
                              "\"witness\":{\"witness_id\":\"w-gl-mr-17\",\"kind\":\"change_request\","
                              "\"provider\":\"gitlab_mr\",\"repo\":\"team/app\",\"number\":17}}\n"
                              "JSON\n"))
            project-defaults {:providers {:gitlab_mr {:witness_kind :change_request
                                                      :format :json
                                                      :projection {:kind :json_pointer
                                                                   :pointer "/description"
                                                                   :inner_format :markdown}
                                                      :presentation_url_template "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
                                                      :fetch_url_template "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
                                                      :snapshot_backed true
                                                      :code_ref_target false
                                                      :conditional_http true}}
                              :routes {:gitlab-mr {:schemes [:https]
                                                   :host "gitlab.example.org"
                                                   :path "/{group}/{proj}/-/merge_requests/{number}"
                                                   :provider "gitlab_mr"
                                                   :witness_kind :change_request
                                                   :target {:repo "{group}/{proj}"
                                                            :number "{number}"}}}
                              :stores {:gitlab ["https://project-gitlab.example.org"]}}
            source-entry {:path "gitlab/mr-17.json"
                          :witness {:witness_id "w-gl-mr-17"
                                    :kind :change_request
                                    :provider "gitlab_mr"
                                    :repo "team/app"
                                    :number 17}}]

        (testing "custom YAML provider uses fetch_url_template, forwards layered stores, and records etag strictly in fetch-cache.yaml"
          (let [acq-res (capture-cmd/acquire-source-bytes
                         "gl-mr-17"
                         source-entry
                         {:project-defaults project-defaults
                          :user-stores {:gitlab ["https://user-gitlab.example.org"]}
                          :cli-stores {"gitlab" ["https://cli-gitlab.example.org"]}
                          :capture-cmds {"gitlab_mr" [stub-gitlab]}
                          :fetch-cache-path cache-file
                          :fetched-at "2026-04-01T12:00:00Z"})]
            (is (result/ok? acq-res) (pr-str (:errors acq-res)))
            (let [req (json/parse-string (slurp req-dump) true)
                  cache-res (shell-proc/read-fetch-cache cache-file)]
              (is (= "gitlab_mr" (:provider req)))
              (is (= "https://gitlab.example.org/team/app/-/merge_requests/17" (:url req)))
              (is (= ["https://cli-gitlab.example.org"
                      "https://user-gitlab.example.org"
                      "https://project-gitlab.example.org"]
                     (get-in req [:stores :gitlab])))
              (is (result/ok? cache-res))
              (is (= {:etag "\"gl-etag-1\""
                      :last_modified "Tue, 01 Apr 2026 12:00:00 GMT"
                      :fetched_at "2026-04-01T12:00:00Z"}
                     (get-in cache-res [:value :entries "https://gitlab.example.org/team/app/-/merge_requests/17"]))))))

        (testing "capture-url! never writes etag or last_modified onto committed witness"
          (let [cap-res (capture-cmd/capture-url!
                         "https://gitlab.example.org/team/app/-/merge_requests/17"
                         out-dir
                         {:project-defaults project-defaults
                          :capture-cmds {"gitlab_mr" [stub-gitlab]}
                          :fetch-cache-path cache-file
                          :fetched-at "2026-04-01T13:00:00Z"})]
            (is (result/ok? cap-res) (pr-str (:errors cap-res)))
            (let [w (get-in cap-res [:value :source_entry :witness])]
              (is (not (contains? w :etag)))
              (is (not (contains? w :last_modified)))
              (is (result/ok? (schema/validate :citena/SourceEntry (get-in cap-res [:value :source_entry])))))))

        (testing "fetch-cache round-trips cleanly and offline api/verify performs zero cache reads"
          (let [wr (shell-proc/write-fetch-cache!
                    cache-file
                    {:entries {"https://example.org/doc" {:etag "\"v2\""
                                                          :last_modified "Wed, 02 Apr 2026 00:00:00 GMT"
                                                          :fetched_at "2026-04-02T00:00:00Z"}}})
                rd (shell-proc/read-fetch-cache cache-file)
                cache-reads (atom 0)]
            (is (result/ok? wr))
            (is (result/ok? rd))
            (is (= "\"v2\"" (get-in rd [:value :entries "https://example.org/doc" :etag])))
            (with-redefs [shell-proc/read-fetch-cache (fn [& _]
                                                        (swap! cache-reads inc)
                                                        (throw (ex-info "Offline verify must not read fetch cache" {})))]
              (let [v-res (api/verify
                           {:sources {:schema_version 1
                                      :sources {"src-web" {:path "web/doc.md"
                                                           :snapshot {:sha256 (hash/sha256-bytes (.getBytes "hello\n" StandardCharsets/UTF_8))}
                                                           :witness {:witness_id "w-web"
                                                                     :kind :web_doc
                                                                     :url "https://example.org/doc"}}}}
                            :citations {:schema_version 1
                                        :citations [{:source_id "src-web" :mode :cite}]}}
                           {:source-store {"src-web" {"web/doc.md" "hello\n"}}})]
                (is (result/ok? v-res) (pr-str (:errors v-res)))
                (is (true? (get-in v-res [:value :passed])))
                (is (zero? @cache-reads)))))))
      (finally
        (delete-tree! tmp)))))

(deftest conditional-http-etag-forwarding-previous-rev-and-not-modified-test
  (let [tmp (temp-dir "citena-cond-http-")
        req-dump (str (bfs/path tmp "req.json"))
        cache-file (str (bfs/path tmp "cache" "fetch-cache.yaml"))
        out-dir (str (bfs/path tmp "snaps"))]
    (try
      (let [stub-cond (write-executable!
                       tmp "stub-cond.sh"
                       (str "#!/usr/bin/env sh\n"
                            "cat > " req-dump "\n"
                            "if grep -q 'etag-v1' " req-dump "; then\n"
                            "cat <<'JSON'\n"
                            "{\"not_modified\":true,\"etag\":\"\\\"etag-v1\\\"\"}\n"
                            "JSON\n"
                            "else\n"
                            "cat <<'JSON'\n"
                            "{\"payload_utf8\":\"# Doc\\n\\nBody v1.\\n\",\"format\":\"markdown\",\"suggested_rel_path\":\"web/doc.md\",\"etag\":\"\\\"etag-v1\\\"\",\"last_modified\":\"Wed, 01 Apr 2026 00:00:00 GMT\",\"witness\":{\"witness_id\":\"w-doc\",\"kind\":\"web_doc\",\"url\":\"https://example.org/doc\"}}\n"
                            "JSON\n"
                            "fi\n"))
            stub-git-rev (write-executable!
                          tmp "stub-git-rev.sh"
                          (str "#!/usr/bin/env sh\n"
                               "cat > " req-dump "\n"
                               "cat <<'JSON'\n"
                               "{\"payload_utf8\":\"hello\\n\",\"format\":\"markdown\",\"suggested_rel_path\":\"repo/README.md\",\"ancestry_status\":\"fast_forward\",\"observed_rev\":\"fedcba9876543210\",\"witness\":{\"witness_id\":\"w-git\",\"kind\":\"vcs_file\",\"repo\":\"https://github.com/org/repo.git\",\"rev\":\"fedcba9876543210\",\"path\":\"README.md\"}}\n"
                               "JSON\n"))
            web-entry {:path "web/doc.md"
                       :snapshot {:path "web/doc.md"
                                  :sha256 (hash/sha256-string "# Doc\n\nBody v1.\n")
                                  :mode :verbatim}
                       :witness {:witness_id "w-doc"
                                 :kind :web_doc
                                 :provider "web_doc"
                                 :url "https://example.org/doc"}}
            git-entry {:path "repo/README.md"
                       :witness {:witness_id "w-git"
                                 :kind :vcs_file
                                 :provider "git_file"
                                 :repo "https://github.com/org/repo.git"
                                 :rev "0123456789abcdef"
                                 :path "README.md"}}]

        (testing "first acquire populates fetch-cache.yaml; second forwards etag/last_modified and handles not_modified=true without writing"
          (let [first-res (capture-cmd/fetch-source!
                           "doc-1"
                           web-entry
                           out-dir
                           {:capture-cmds {"web_doc" [stub-cond]}
                            :fetch-cache-path cache-file
                            :fetched-at "2026-04-01T00:00:00Z"})
                first-req (json/parse-string (slurp req-dump) true)]
            (is (result/ok? first-res) (pr-str (:errors first-res)))
            (is (= :written (get-in first-res [:value :action])))
            (is (nil? (:etag first-req)))
            (is (bfs/exists? (str (bfs/path out-dir "web/doc.md")))))

          (let [second-res (capture-cmd/fetch-source!
                            "doc-1"
                            web-entry
                            out-dir
                            {:capture-cmds {"web_doc" [stub-cond]}
                             :fetch-cache-path cache-file
                             :fetched-at "2026-04-01T01:00:00Z"})
                second-req (json/parse-string (slurp req-dump) true)
                cache-after (shell-proc/read-fetch-cache cache-file)]
            (is (result/ok? second-res) (pr-str (:errors second-res)))
            (is (= "\"etag-v1\"" (:etag second-req)))
            (is (= "Wed, 01 Apr 2026 00:00:00 GMT" (:last_modified second-req)))
            (is (= :not_modified (get-in second-res [:value :action])))
            (is (true? (get-in second-res [:value :not_modified])))
            (is (false? (get-in second-res [:value :changed])))
            (is (= "2026-04-01T01:00:00Z"
                   (get-in cache-after [:value :entries "https://example.org/doc" :fetched_at])))))

        (testing "capture-url! forwards cached etag and returns not_modified=true without creating files"
          (let [empty-out (str (bfs/path tmp "not-mod-out"))
                res (capture-cmd/capture-url!
                     "https://example.org/doc"
                     empty-out
                     {:capture-cmds {"web_doc" [stub-cond]}
                      :fetch-cache-path cache-file
                      :source-id "doc-1"})]
            (is (result/ok? res) (pr-str (:errors res)))
            (is (true? (get-in res [:value :not_modified])))
            (is (not (bfs/exists? empty-out)))))

        (testing "acquire-source-bytes forwards previous_rev and layered stores for vcs_file witnesses"
          (let [acq (capture-cmd/acquire-source-bytes
                     "git-readme"
                     git-entry
                     {:capture-cmds {"git_file" [stub-git-rev]}
                      :cli-stores {"git" ["/var/mirrors/git"]}
                      :fetch-cache-path cache-file})
                req (json/parse-string (slurp req-dump) true)]
            (is (result/ok? acq) (pr-str (:errors acq)))
            (is (= "0123456789abcdef" (:previous_rev req)))
            (is (= ["/var/mirrors/git" "https://github.com/org/repo.git"]
                   (get-in req [:stores :git])))
            (is (= :fast_forward (get-in acq [:value :ancestry_status])))
            (is (= "0123456789abcdef" (get-in acq [:value :previous_rev])))
            (is (= "fedcba9876543210" (get-in acq [:value :observed_rev]))))))
      (finally
        (delete-tree! tmp)))))

(defn- run-git!
  [& args]
  (let [p (apply proc/start
                 {:env {"GIT_CONFIG_NOSYSTEM" "1"
                        "GIT_CONFIG_GLOBAL" "/dev/null"}}
                 (into ["git"] args))
        out (slurp (proc/stdout p))
        err (slurp (proc/stderr p))
        code @(proc/exit-ref p)]
    (when-not (zero? code)
      (throw (ex-info (str "git failed (" code "): " err) {:args args :out out :err err})))
    (string/trim out)))

(deftest first-party-git-capture-adapter-fallback-force-push-and-vcs-refs-test
  (let [tmp (temp-dir "citena-git-adapter-test-")
        primary-bare (str (bfs/path tmp "primary.git"))
        archive-root (str (bfs/path tmp "bare-archive"))
        archive-repo (str (bfs/path archive-root "org" "repo.git"))
        mirror-bare (str (bfs/path tmp "writable-mirror.git"))
        work-dir (str (bfs/path tmp "work"))
        git-adapter (str (bfs/absolutize "tools/capture/citena-capture-git"))]
    (try
      (bfs/create-dirs (str (bfs/parent archive-repo)))
      (run-git! "init" "--bare" "--quiet" "--initial-branch=main" primary-bare)
      (run-git! "init" "--bare" "--quiet" "--initial-branch=main" archive-repo)
      (run-git! "init" "--bare" "--quiet" "--initial-branch=main" mirror-bare)
      (run-git! "init" "--quiet" "--initial-branch=main" work-dir)
      (run-git! "-C" work-dir "config" "user.name" "Citena Test")
      (run-git! "-C" work-dir "config" "user.email" "citena@example.org")

      ;; Base commit c0, then c1 pushed to primary, archive-repo, and writable mirror.
      (bfs/create-dirs (str (bfs/path work-dir "docs")))
      (spit (str (bfs/path work-dir "docs" "guide.md")) "# Guide\n\nBase v0.\n")
      (run-git! "-C" work-dir "add" "docs/guide.md")
      (run-git! "-C" work-dir "commit" "--quiet" "-m" "Base v0")
      (let [c0 (run-git! "-C" work-dir "rev-parse" "HEAD")
            _ (spit (str (bfs/path work-dir "docs" "guide.md")) "# Guide\n\nOriginal v1.\n")
            _ (run-git! "-C" work-dir "add" "docs/guide.md")
            _ (run-git! "-C" work-dir "commit" "--quiet" "-m" "Original v1")
            c1 (run-git! "-C" work-dir "rev-parse" "HEAD")]
        (run-git! "-C" work-dir "push" "--quiet" primary-bare "main")
        (run-git! "-C" work-dir "push" "--quiet" archive-repo "main")
        (run-git! "-C" work-dir "push" "--quiet" mirror-bare "main")

        ;; Rewrite history from c0 -> c2 and force-push to primary, then prune c1 from primary.
        (run-git! "-C" work-dir "reset" "--hard" "--quiet" c0)
        (spit (str (bfs/path work-dir "docs" "guide.md")) "# Guide\n\nRewritten v2 after force-push.\n")
        (run-git! "-C" work-dir "add" "docs/guide.md")
        (run-git! "-C" work-dir "commit" "--quiet" "-m" "Rewritten v2")
        (let [c2 (run-git! "-C" work-dir "rev-parse" "HEAD")]
          (run-git! "-C" work-dir "push" "--quiet" "--force" primary-bare "main")
          (run-git! "-C" primary-bare "reflog" "expire" "--expire=now" "--all")
          (run-git! "-C" primary-bare "gc" "--prune=now" "--quiet")

          (testing "falls back to bare_archive_dir when pinned commit was deleted from primary remote"
            (let [source-entry {:path "docs/guide.md"
                                :witness {:witness_id "w-guide-c1"
                                          :kind :vcs_file
                                          :provider "git_file"
                                          :vcs "git"
                                          :repo "https://github.com/org/repo.git"
                                          :rev c1
                                          :path "docs/guide.md"}}
                  acq (capture-cmd/acquire-source-bytes
                       "guide-c1"
                       source-entry
                       {:capture-cmds {"git_file" [git-adapter]}
                        :cli-stores {"git" [primary-bare
                                            {:kind :bare_archive_dir
                                             :path archive-root
                                             :read_only true}]}
                        :fetch-cache-path false})]
              (is (result/ok? acq) (pr-str (:errors acq)))
              (is (= "# Guide\n\nOriginal v1.\n"
                     (String. ^bytes (:bytes (:value acq)) StandardCharsets/UTF_8)))
              (is (= c1 (:observed_rev (:value acq))))))

          (testing "force-push refresh reports :non_fast_forward, archives overwritten commit in writable mirror, and leaks zero local paths"
            (let [source-entry {:path "docs/guide.md"
                                :witness {:witness_id "w-guide-track"
                                          :kind :vcs_file
                                          :provider "git_file"
                                          :vcs "git"
                                          :repo "https://github.com/org/repo.git"
                                          :rev c1
                                          :track_ref "refs/heads/main"
                                          :path "docs/guide.md"}}
                  out-dir (str (bfs/path tmp "capture-out"))
                  acq (capture-cmd/acquire-source-bytes
                       "guide-track"
                       source-entry
                       {:capture-cmds {"git_file" [git-adapter]}
                        :cli-stores {"git" [primary-bare
                                            {:kind :mirror
                                             :path mirror-bare
                                             :writable true}
                                            {:kind :bare_archive_dir
                                             :path archive-root
                                             :read_only true}]}
                        :fetch-cache-path false})
                  mirror-refs (run-git! "-C" mirror-bare "for-each-ref" "--format=%(refname) %(objectname)" "refs/archive/")
                  archive-refs (run-git! "-C" archive-repo "for-each-ref" "--format=%(refname)" "refs/archive/")
                  cap-res (capture-cmd/capture-url!
                           (str "https://github.com/org/repo/blob/" c2 "/docs/guide.md")
                           out-dir
                           {:capture-cmds {"git_file" [git-adapter]}
                            :cli-stores {"git" [primary-bare
                                                {:kind :mirror
                                                 :path mirror-bare
                                                 :writable true}]}
                            :fetch-cache-path false})]
              (is (result/ok? acq) (pr-str (:errors acq)))
              (is (= :non_fast_forward (get-in acq [:value :ancestry_status])))
              (is (= c1 (get-in acq [:value :previous_rev])))
              (is (= c2 (get-in acq [:value :observed_rev])))
              (is (= "# Guide\n\nRewritten v2 after force-push.\n"
                     (String. ^bytes (:bytes (:value acq)) StandardCharsets/UTF_8)))
              ;; Writable mirror privately preserved c1 under refs/archive/guide-track/...
              (is (string/includes? mirror-refs "refs/archive/guide-track/"))
              (is (string/includes? mirror-refs c1))
              ;; Read-only bare_archive_dir was never mutated.
              (is (string/blank? archive-refs))
              ;; Committed witness contains zero local filesystem paths.
              (is (result/ok? cap-res) (pr-str (:errors cap-res)))
              (let [w (get-in cap-res [:value :source_entry :witness])
                    w-str (pr-str w)]
                (is (= "https://github.com/org/repo.git" (:repo w)))
                (is (not (string/includes? w-str tmp)))
                (is (not (contains? w :ancestry_status))))))

          (testing "vcs_refs snapshot capture feeds cleanly into citena.watch/detect-watch-gaps"
            (let [refs-entry {:path "refs.json"
                              :witness {:witness_id "w-refs"
                                        :kind :external
                                        :provider "vcs_refs"
                                        :id "org/repo"
                                        :fields {:repo "https://github.com/org/repo.git"
                                                 :pinned_refs {"refs/heads/main" c1}}}}
                  acq (capture-cmd/acquire-source-bytes
                       "repo-refs"
                       refs-entry
                       {:capture-cmds {"vcs_refs" [git-adapter]}
                        :cli-stores {"git" [primary-bare
                                            {:kind :mirror
                                             :path mirror-bare
                                             :writable true}]}
                        :fetch-cache-path false})]
              (is (result/ok? acq) (pr-str (:errors acq)))
              (let [payload-str (String. ^bytes (:bytes (:value acq)) StandardCharsets/UTF_8)
                    gaps (watch/detect-watch-gaps
                          [{:id "watch-main"
                            :kind :vcs_refs
                            :source_id "repo-refs"
                            :patterns ["refs/heads/*"]
                            :pinned_refs {"refs/heads/main" c1}}]
                          {"repo-refs" {"refs.json" payload-str}}
                          {:sources {"repo-refs" refs-entry}})]
                (is (= 1 (count gaps)))
                (is (= :non_fast_forward (:change (first gaps))))
                (is (= :non_fast_forward (:ancestry_status (first gaps))))
                (is (= c1 (:pinned_rev (first gaps))))
                (is (= c2 (:observed_rev (first gaps)))))))))
      (finally
        (delete-tree! tmp)))))

(deftest first-party-github-capture-adapter-mock-gh-and-304-test
  (let [tmp (temp-dir "citena-gh-adapter-test-")
        bin-dir (str (bfs/path tmp "bin"))
        out-dir (str (bfs/path tmp "out"))
        snaps-dir (str (bfs/path tmp "snaps"))
        cache-file (str (bfs/path tmp "cache" "fetch-cache.yaml"))
        gh-adapter (str (bfs/absolutize "tools/capture/citena-capture-github"))]
    (try
      (bfs/create-dirs bin-dir)
      (write-executable!
       bin-dir "gh"
       (str "#!/usr/bin/env sh\n"
            "inm=\"\"\n"
            "endpoint=\"\"\n"
            "while [ \"$#\" -gt 0 ]; do\n"
            "  case \"$1\" in\n"
            "    -H)\n"
            "      shift\n"
            "      case \"$1\" in\n"
            "        If-None-Match:*) inm=\"${1#If-None-Match: }\" ;;\n"
            "      esac\n"
            "      ;;\n"
            "    api|--include)\n"
            "      ;;\n"
            "    *)\n"
            "      endpoint=\"$1\"\n"
            "      ;;\n"
            "  esac\n"
            "  shift\n"
            "done\n"
            "case \"$endpoint\" in\n"
            "  repos/org/repo/issues/42)\n"
            "    if [ \"$inm\" = '\"gh-etag-42\"' ]; then\n"
            "      printf 'HTTP/2.0 304 Not Modified\\r\\nETag: \"gh-etag-42\"\\r\\n\\r\\n'\n"
            "      exit 0\n"
            "    fi\n"
            "    printf 'HTTP/2.0 200 OK\\r\\nETag: \"gh-etag-42\"\\r\\nLast-Modified: Wed, 01 Apr 2026 00:00:00 GMT\\r\\n\\r\\n'\n"
            "    cat <<'JSON'\n"
            "{\"number\":42,\"state\":\"open\",\"state_reason\":null,\"labels\":[{\"name\":\"bug\"},{\"name\":\"p1\"}],\"body\":\"# Issue 42\\n\\nCanonical issue body.\\n\",\"updated_at\":\"2026-04-01T12:00:00Z\",\"reactions\":{\"total_count\":7,\"+1\":7},\"author_association\":\"MEMBER\"}\n"
            "JSON\n"
            "    ;;\n"
            "  repos/org/repo/issues/42/comments*)\n"
            "    printf 'HTTP/2.0 200 OK\\r\\n\\r\\n'\n"
            "    cat <<'JSON'\n"
            "[{\"id\":901,\"user\":{\"login\":\"alice\"},\"created_at\":\"2026-04-01T01:00:00Z\",\"updated_at\":\"2026-04-01T02:00:00Z\",\"body\":\"First comment.\",\"reactions\":{\"total_count\":3}}]\n"
            "JSON\n"
            "    ;;\n"
            "  repos/org/repo/issues/comments/901)\n"
            "    printf 'HTTP/2.0 200 OK\\r\\nETag: \"gh-etag-c901\"\\r\\n\\r\\n'\n"
            "    cat <<'JSON'\n"
            "{\"id\":901,\"user\":{\"login\":\"alice\"},\"created_at\":\"2026-04-01T01:00:00Z\",\"updated_at\":\"2026-04-01T02:00:00Z\",\"body\":\"First comment.\",\"reactions\":{\"total_count\":3}}\n"
            "JSON\n"
            "    ;;\n"
            "  repos/org/repo/actions/runs/77)\n"
            "    printf 'HTTP/2.0 200 OK\\r\\nETag: \"gh-etag-run77\"\\r\\n\\r\\n'\n"
            "    cat <<'JSON'\n"
            "{\"id\":77,\"name\":\"CI\",\"path\":\".github/workflows/ci.yml\",\"status\":\"completed\",\"conclusion\":\"success\",\"head_sha\":\"0123456789abcdef\",\"created_at\":\"2026-04-01T00:00:00Z\",\"updated_at\":\"2026-04-01T00:05:00Z\",\"html_url\":\"https://github.com/org/repo/actions/runs/77\"}\n"
            "JSON\n"
            "    ;;\n"
            "  *)\n"
            "    printf 'HTTP/2.0 404 Not Found\\r\\n\\r\\n{\"message\":\"Not Found\"}'\n"
            "    exit 1\n"
            "    ;;\n"
            "esac\n"))
      (let [test-env {"PATH" (str bin-dir ":" (System/getenv "PATH"))}]
        (testing "normalizes issue + comments into canonical :citena/ThreadSnapshot stripping volatile reactions and updated_at"
          (let [cap-res (capture-cmd/capture-url!
                         "https://github.com/org/repo/issues/42"
                         out-dir
                         {:capture-cmds {"github_issue" [gh-adapter]}
                          :env-map test-env
                          :fetch-cache-path cache-file
                          :fetched-at "2026-04-01T12:00:00Z"
                          :source-id "gh-42"})]
            (is (result/ok? cap-res) (pr-str (:errors cap-res)))
            (let [payload-str (String. ^bytes (:bytes (:value cap-res)) StandardCharsets/UTF_8)
                  parsed (json/parse-string payload-str true)
                  decoded-snap (schema/decode :citena/ThreadSnapshot parsed)]
              (is (result/ok? (schema/validate :citena/ThreadSnapshot decoded-snap)))
              (is (= "open" (:state parsed)))
              (is (= ["bug" "p1"] (:labels parsed)))
              (is (= 1 (count (:comments parsed))))
              (is (= "alice" (get-in parsed [:comments 0 :author])))
              (is (not (string/includes? payload-str "reactions")))
              (is (not (string/includes? payload-str "updated_at")))
              (is (not (string/includes? payload-str "author_association")))
              (is (result/ok? (schema/validate :citena/SourceEntry (:source_entry (:value cap-res))))))))

        (testing "captures #issuecomment-<id> fragment cleanly via github_issue_comment"
          (let [cap-res (capture-cmd/capture-url!
                         "https://github.com/org/repo/issues/42#issuecomment-901"
                         out-dir
                         {:capture-cmds {"github_issue_comment" [gh-adapter]}
                          :env-map test-env
                          :fetch-cache-path cache-file
                          :source-id "gh-42-c901"})]
            (is (result/ok? cap-res) (pr-str (:errors cap-res)))
            (let [payload-str (String. ^bytes (:bytes (:value cap-res)) StandardCharsets/UTF_8)
                  parsed (json/parse-string payload-str true)
                  w (get-in cap-res [:value :source_entry :witness])]
              (is (= 901 (:id parsed)))
              (is (= "First comment." (:body parsed)))
              (is (not (contains? parsed :reactions)))
              (is (= :discussion (:kind w)))
              (is (= 901 (:comment_id w))))))

        (testing "captures github_actions with ci_logged attestation"
          (let [cap-res (capture-cmd/capture-url!
                         "https://github.com/org/repo/actions/runs/77"
                         out-dir
                         {:capture-cmds {"github_actions" [gh-adapter]}
                          :env-map test-env
                          :fetch-cache-path cache-file
                          :source-id "gh-run-77"})]
            (is (result/ok? cap-res) (pr-str (:errors cap-res)))
            (is (= :ci_logged (get-in cap-res [:value :source_entry :witness :attestation :tier])))))

        (testing "returns not_modified=true on HTTP 304 and skips snapshot writes"
          (let [issue-entry {:path "github/org/repo/issues/42.json"
                             :snapshot {:path "github/org/repo/issues/42.json"
                                        :sha256 (hash/sha256-string "existing")
                                        :mode :verbatim}
                             :witness {:witness_id "w-gh-42"
                                       :kind :discussion
                                       :provider "github_issue"
                                       :repo "org/repo"
                                       :number 42}}
                res (capture-cmd/fetch-source!
                     "gh-42"
                     issue-entry
                     snaps-dir
                     {:capture-cmds {"github_issue" [gh-adapter]}
                      :env-map test-env
                      :fetch-cache-path cache-file
                      :fetched-at "2026-04-01T13:00:00Z"})]
            (is (result/ok? res) (pr-str (:errors res)))
            (is (= :not_modified (get-in res [:value :action])))
            (is (true? (get-in res [:value :not_modified])))
            (is (false? (get-in res [:value :changed])))
            (is (not (bfs/exists? snaps-dir))))))
      (finally
        (delete-tree! tmp)))))
