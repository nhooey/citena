(ns citena.cli-test
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.capture-cmd :as capture-cmd]
   [citena.shell.fs :as fs]
   [citena.shell.parser-worker :as parser-worker]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.nio.file Files Path)
   (java.nio.file.attribute FileAttribute PosixFilePermissions)))

(defn- temp-dir
  [prefix]
  (str (Files/createTempDirectory prefix (into-array FileAttribute []))))

(defn- write-file!
  [dir rel content]
  (let [p (.resolve (Path/of ^String dir (into-array String [])) ^String rel)]
    (when-let [parent (.getParent p)]
      (Files/createDirectories parent (into-array FileAttribute [])))
    (spit (str p) content :encoding "UTF-8")
    (str p)))

(defn- delete-tree!
  [dir]
  (let [root (io/file dir)]
    (when (.exists root)
      (doseq [f (reverse (file-seq root))]
        (.delete f)))))

(defn- write-exec-script!
  [dir rel content]
  (let [p-str (write-file! dir rel content)
        p (Path/of p-str (into-array String []))]
    (Files/setPosixFilePermissions p (PosixFilePermissions/fromString "rwxr-xr-x"))
    p-str))

(deftest sources-containment-and-symlink-policy-test
  (let [root (temp-dir "citena-src-root-")
        outside (temp-dir "citena-src-outside-")]
    (try
      (let [inside-file (write-file! root "docs/ok.md" "hello\n")
            _ (write-file! outside "secret.txt" "TOP-SECRET\n")
            _ (Files/createSymbolicLink
               (Path/of root (into-array String ["docs" "internal-link.md"]))
               (Path/of inside-file (into-array String []))
               (into-array FileAttribute []))
            _ (Files/createSymbolicLink
               (Path/of root (into-array String ["docs" "escape-link.md"]))
               (Path/of outside (into-array String ["secret.txt"]))
               (into-array FileAttribute []))
            _ (Files/createSymbolicLink
               (Path/of root (into-array String ["escape-dir"]))
               (Path/of outside (into-array String []))
               (into-array FileAttribute []))
            store-res (sources/open-source-store [(str "s=" root)])]
        (is (result/ok? store-res))
        (let [store (:source-store (:value store-res))]
          (testing "reads regular files and in-root symlinks"
            (is (= "hello\n" (String. ^bytes (store {:source-id "s" :path "docs/ok.md"}) "UTF-8")))
            (is (= "hello\n" (String. ^bytes (store {:source-id "s" :path "docs/internal-link.md"}) "UTF-8")))
            (is (nil? (store {:source-id "s" :path "docs/missing.md"}))))

          (testing "rejects traversal, absolute paths, NUL bytes, and escaping symlinks"
            (doseq [bad ["../secret.txt"
                         "/etc/passwd"
                         "docs/escape-link.md"
                         "escape-dir/nonexistent.md"
                         "docs/bad\u0000name.md"]]
              (let [caught (try
                             (store {:source-id "s" :path bad})
                             nil
                             (catch clojure.lang.ExceptionInfo ex
                               (:citena/containment-error (ex-data ex))))]
                (is (some? caught) (str "Expected containment failure for " (pr-str bad))))))))
      (finally
        (delete-tree! root)
        (delete-tree! outside)))))

(deftest fs-atomic-writes-and-symlink-escape-test
  (let [out (temp-dir "citena-out-")
        outside (temp-dir "citena-out-outside-")]
    (try
      (testing "writes atomically and avoids rewriting unchanged files"
        (let [first-res (fs/write-outputs-atomically! out {"a/b.txt" "hello\n"})
              target (io/file out "a/b.txt")
              mtime-1 (.lastModified target)
              _ (Thread/sleep 20)
              second-res (fs/write-outputs-atomically! out {"a/b.txt" "hello\n"})
              mtime-2 (.lastModified target)]
          (is (result/ok? first-res))
          (is (= ["a/b.txt"] (:written (:value first-res))))
          (is (result/ok? second-res))
          (is (= ["a/b.txt"] (:unchanged (:value second-res))))
          (is (= mtime-1 mtime-2))))

      (testing "rejects absolute paths, .., and escaping pre-existing symlinks without writing"
        (write-file! outside "target.txt" "ORIGINAL\n")
        (Files/createSymbolicLink
         (Path/of out (into-array String ["escape.txt"]))
         (Path/of outside (into-array String ["target.txt"]))
         (into-array FileAttribute []))
        (is (result/err? (fs/write-outputs-atomically! out {"../evil.txt" "x"})))
        (is (result/err? (fs/write-outputs-atomically! out {"/tmp/evil.txt" "x"})))
        (is (result/err? (fs/write-outputs-atomically! out {"escape.txt" "OVERWRITTEN"})))
        (is (= "ORIGINAL\n" (slurp (io/file outside "target.txt")))))
      (finally
        (delete-tree! out)
        (delete-tree! outside)))))

(deftest synth-cmd-argv-env-scrubbing-and-limits-test
  (let [dir (temp-dir "citena-synth-cmd-")]
    (try
      (let [echo-script (write-exec-script! dir "echo-env.sh"
                                            "#!/usr/bin/env bash\nprintf 'secret=%s|keep=%s|arg=%s' \"${SUPER_SECRET:-}\" \"${KEEP_ME:-}\" \"$1\"\n")
            sleep-script (write-exec-script! dir "slow.sh"
                                             "#!/usr/bin/env bash\nsleep 2\n")
            big-script (write-exec-script! dir "big.sh"
                                           "#!/usr/bin/env bash\nprintf '0123456789abcdef0123456789abcdef'\n")
            runner (synth-cmd/make-runner [echo-script "hello world"]
                                          {:env-allowlist ["PATH" "KEEP_ME"]
                                           :env-map {"PATH" (or (System/getenv "PATH") "/usr/bin:/bin")
                                                     "KEEP_ME" "visible"
                                                     "SUPER_SECRET" "must-not-leak"}})
            ok-res (runner {:node-id "n1" :inputs [] :prompt "p" :model "m" :params {}})
            timeout-res ((synth-cmd/make-runner [sleep-script] {:timeout-ms 150})
                         {:node-id "n1" :inputs [] :prompt "p" :model "m" :params {}})
            cap-res ((synth-cmd/make-runner [big-script] {:max-stdout-bytes 10})
                     {:node-id "n1" :inputs [] :prompt "p" :model "m" :params {}})]
        (is (result/ok? ok-res))
        (is (= "secret=|keep=visible|arg=hello world" (:value ok-res)))
        (is (result/err? timeout-res))
        (is (= :synth/timeout (-> timeout-res :errors first :code)))
        (is (result/err? cap-res))
        (is (= :synth/stdout-limit-exceeded (-> cap-res :errors first :code))))
      (finally
        (delete-tree! dir)))))

(deftest cli-subcommands-exit-codes-and-schema-export-test
  (let [proj (temp-dir "citena-cli-proj-")
        srcs (temp-dir "citena-cli-srcs-")
        out (temp-dir "citena-cli-out-")
        schemas-out (temp-dir "citena-cli-schemas-")
        orig-md "# Guide\n\nPrimary rule text stays intact here.\n"
        rewrap-md "# Guide\n\nPrimary rule text\nstays intact here.\n"
        drift-md "# Guide\n\nPrimary AMENDED text here.\n"
        container {:kind :heading_section :heading_path ["guide"]}
        span {:exact "Primary rule text" :match_mode :raw_markdown}
        hashes (:hashes (:value (anchor/resolve-anchor orig-md {:container container :span span})))
        sources-yaml (str "schema_version: 1\n"
                          "sources:\n"
                          "  guide:\n"
                          "    witness:\n"
                          "      witness_id: w-guide\n"
                          "      kind: git_file\n"
                          "      repo: https://example.org/org/repo.git\n"
                          "      rev: 0123456789abcdef\n"
                          "      path: guide.md\n"
                          "    container:\n"
                          "      kind: heading_section\n"
                          "      heading_path:\n"
                          "        - guide\n"
                          "    span:\n"
                          "      exact: Primary rule text\n"
                          "      match_mode: raw_markdown\n"
                          "    hashes:\n"
                          "      file_sha256: " (:file_sha256 hashes) "\n"
                          "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                          "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                          "      quote_sha256: " (:quote_sha256 hashes) "\n")
        doc-yaml (str "schema_version: 1\n"
                      "id: demo\n"
                      "nodes:\n"
                      "  - id: r1\n"
                      "    kind: prose\n"
                      "    verification_status: verified\n"
                      "    citations:\n"
                      "      - id: g1\n"
                      "        source_id: guide\n"
                      "        mode: transclude\n"
                      "    body: \"Rule: {{ref:g1}}.\"\n")
        ledger-yaml (str "schema_version: 1\n"
                         "ledger_id: obs\n"
                         "entries:\n"
                         "  - id: e1\n"
                         "    observed_at: 2026-01-01\n"
                         "    outcome: inconclusive\n"
                         "    artifact_hashes:\n"
                         "      guide.md: " (hash/sha256-string orig-md) "\n")]
    (try
      (write-file! proj "sources.yaml" sources-yaml)
      (write-file! proj "document.yaml" doc-yaml)
      (write-file! proj "ledger.yaml" ledger-yaml)
      (write-file! srcs "guide.md" orig-md)

      (testing "verify fresh with inconclusive ledger exits 1 by default (strict) and 0 under --no-strict"
        (let [strict-default (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                           "--as-of" "2026-01-10" "--format" "json"])
              non-strict (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                       "--as-of" "2026-01-10" "--no-strict" "--format" "json"])
              parsed (json/parse-string (:out non-strict))]
          (is (= 1 (:exit strict-default)))
          (is (= 0 (:exit non-strict)))
          (is (true? (get parsed "passed")))
          (is (not (contains? parsed "passed?")))))

      (testing "inconclusive ledger exits 0 under --no-strict and 1 by default (strict)"
        (let [non-strict (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                       "--no-strict" "--format" "json"])
              strict (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                   "--format" "json"])]
          (is (= 0 (:exit non-strict)))
          (is (= 1 (:exit strict)))))

      (testing "context_drift exits 0 under --no-strict and 1 by default (strict)"
        (write-file! srcs "guide.md" rewrap-md)
        (let [non-strict (cli/run-cli ["drift" "--project" proj "--source" (str "guide=" srcs) "--no-strict" "--format" "json"])
              strict (cli/run-cli ["drift" "--project" proj "--source" (str "guide=" srcs) "--format" "json"])]
          (is (= 0 (:exit non-strict)))
          (is (= 1 (:exit strict)))))

      (testing "quote_drift exits 1 and recover proposes candidates with exit 0"
        (write-file! srcs "guide.md" drift-md)
        (let [v-res (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs) "--format" "json"])
              r-res (cli/run-cli ["recover" "--project" proj "--source" (str "guide=" srcs) "--format" "json"])]
          (is (= 1 (:exit v-res)))
          (is (= 0 (:exit r-res)))
          (is (false? (get (json/parse-string (:out r-res)) "mutated")))))

      (testing "build and build --check emit cleanly and detect drift"
        (write-file! srcs "guide.md" orig-md)
        (let [b-res (cli/run-cli ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out])
              chk-ok (cli/run-cli ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out "--check"])]
          (is (= 0 (:exit b-res)))
          (is (= 0 (:exit chk-ok)))
          (spit (io/file out "output.md") "tampered\n")
          (let [chk-bad (cli/run-cli ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out "--check"])]
            (is (= 1 (:exit chk-bad))))))

      (testing "pairs and provenance queries run cleanly"
        (is (= 0 (:exit (cli/run-cli ["pairs" "--project" proj "--format" "json"]))))
        (is (= 0 (:exit (cli/run-cli ["provenance" "--project" proj "--query" "clusters" "--format" "json"]))))
        (is (= 0 (:exit (cli/run-cli ["provenance" "--project" proj "--query" "frontier" "--format" "json"]))))
        (is (= 0 (:exit (cli/run-cli ["provenance" "--project" proj "--query" "blast-radius" "--target" "guide" "--format" "json"])))))

      (testing "schema export reproduces canonical citena.schema exports byte-for-byte"
        (let [res (cli/run-cli ["schema" "export" "--out" schemas-out])
              expected (schema/export-json-schemas)]
          (is (= 0 (:exit res)))
          (is (= (set (keys expected))
                 (set (map #(.getName ^java.io.File %)
                           (.listFiles (io/file schemas-out))))))
          (doseq [[filename content] expected]
            (is (= content (slurp (io/file schemas-out filename) :encoding "UTF-8"))
                filename))))

      (testing "corrupt synth.lock.yaml exits 1 while invalid usage and schema errors exit 2"
        (write-file! proj "synth.lock.yaml" "entries: [unclosed")
        (is (= 1 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)]))))
        (write-file! proj "synth.lock.yaml" "")
        (is (= 1 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)]))))
        (.delete (io/file proj "synth.lock.yaml"))
        (is (= 2 (:exit (cli/run-cli ["unknown-cmd"]))))
        (is (= 2 (:exit (cli/run-cli ["verify" "--bogus-flag"]))))
        (write-file! proj "ledger.yaml" "schema_version: 99\nentries: []\n")
        (is (= 2 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)])))))

      (testing "path traversal in citation returns exit 2"
        (write-file! proj "ledger.yaml" ledger-yaml)
        (write-file! proj "document.yaml"
                     (string/replace doc-yaml
                                     "source_id: guide"
                                     "source_id: guide\n        path: ../escape.md"))
        (is (= 2 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)])))))

      (testing "synth --check and --write run external argv command without shell"
        (let [synth-dir (temp-dir "citena-cli-synth-")
              synth-script (write-exec-script! synth-dir "synth.sh"
                                               "#!/usr/bin/env bash\nprintf 'Locked output from %s.' \"$1\"\n")]
          (try
            (write-file! synth-dir "document.yaml"
                         (str "schema_version: 1\n"
                              "id: sdoc\n"
                              "nodes:\n"
                              "  - id: syn1\n"
                              "    kind: synthesize\n"
                              "    title: Summary\n"
                              "    prompt: Summarize.\n"
                              "    model: mock\n"
                              "    children:\n"
                              "      - id: p1\n"
                              "        kind: prose\n"
                              "        body: Deterministic input.\n"))
            (let [chk-miss (cli/run-cli ["synth" "--project" synth-dir "--check"])
                  wr-res (cli/run-cli ["synth" "--project" synth-dir "--write"
                                       "--cmd" synth-script "argv-marker"])
                  chk-ok (cli/run-cli ["synth" "--project" synth-dir "--check"])]
              (is (= 1 (:exit chk-miss)))
              (is (= 0 (:exit wr-res)))
              (is (= 0 (:exit chk-ok)))
              (is (string/includes? (slurp (io/file synth-dir "synth.lock.yaml"))
                                    "Locked output from argv-marker."))
              (is (result/ok? (yaml/parse-string (slurp (io/file synth-dir "synth.lock.yaml"))))))
            (finally
              (delete-tree! synth-dir)))))
      (finally
        (delete-tree! proj)
        (delete-tree! srcs)
        (delete-tree! out)
        (delete-tree! schemas-out)))))

(deftest cli-and-shell-security-regressions-test
  (let [dir (temp-dir "citena-sec-")]
    (try
      (testing "large stdin to non-reading slow command times out promptly without hanging"
        (let [sleep-script (write-exec-script! dir "ignore-stdin.sh"
                                               "#!/usr/bin/env bash\nsleep 5\n")
              big-prompt (apply str (repeat 200000 "x"))
              t0 (System/nanoTime)
              res ((synth-cmd/make-runner [sleep-script] {:timeout-ms 200})
                   {:node-id "n1" :inputs [] :prompt big-prompt :model "m" :params {}})
              elapsed-ms (/ (- (System/nanoTime) t0) 1000000.0)]
          (is (result/err? res))
          (is (= :synth/timeout (-> res :errors first :code)))
          (is (< elapsed-ms 3000.0) (str "Timed out too slowly: " elapsed-ms " ms"))))

      (testing "noisy stderr (>128 KiB) completes without pipe deadlock"
        (let [noisy-script (write-exec-script! dir "noisy-stderr.sh"
                                               "#!/usr/bin/env bash\nprintf '%200000s' '' >&2\nprintf 'ok'\n")
              res ((synth-cmd/make-runner [noisy-script] {:timeout-ms 3000})
                   {:node-id "n1" :inputs [] :prompt "p" :model "m" :params {}})]
          (is (result/ok? res))
          (is (= "ok" (:value res)))))

      (testing "stdout cap triggers immediate kill well before timeout"
        (let [flood-script (write-exec-script! dir "flood.sh"
                                               "#!/usr/bin/env bash\nwhile true; do printf '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; done\n")
              t0 (System/nanoTime)
              res ((synth-cmd/make-runner [flood-script]
                                          {:max-stdout-bytes 64
                                           :timeout-ms 5000})
                   {:node-id "n1" :inputs [] :prompt "p" :model "m" :params {}})
              elapsed-ms (/ (- (System/nanoTime) t0) 1000000.0)]
          (is (result/err? res))
          (is (= :synth/stdout-limit-exceeded (-> res :errors first :code)))
          (is (< elapsed-ms 3000.0) (str "Did not kill stdout flood promptly: " elapsed-ms " ms"))))

      (testing "rejects bare /nix/store in --allow-store-root"
        (let [root (temp-dir "citena-bare-nix-")
              proj (temp-dir "citena-bare-nix-proj-")]
          (try
            (let [store-res (sources/open-source-store [(str "s=" root)]
                                                       {:allowed-store-roots ["/nix/store"]})
                  cli-res (cli/run-cli ["verify" "--project" proj
                                        "--source" (str "s=" root)
                                        "--allow-store-root" "/nix/store"
                                        "--format" "json"])
                  parsed (json/parse-string (:out cli-res) true)]
              (is (result/err? store-res))
              (is (= :sources/invalid-store-root (-> store-res :errors first :code)))
              (is (= 2 (:exit cli-res)))
              (is (false? (:ok parsed))))
            (finally
              (delete-tree! root)
              (delete-tree! proj)))))

      (testing "rejects dangling symlink inside an allowed store root"
        (let [root (temp-dir "citena-dangling-root-")
              allowed (temp-dir "citena-dangling-allowed-")
              outside (temp-dir "citena-dangling-outside-")]
          (try
            (Files/createSymbolicLink
             (Path/of root (into-array String ["store-link"]))
             (Path/of allowed (into-array String []))
             (into-array FileAttribute []))
            (Files/createSymbolicLink
             (Path/of allowed (into-array String ["dangling.md"]))
             (Path/of outside (into-array String ["missing.md"]))
             (into-array FileAttribute []))
            (let [canon-root (.toRealPath (Path/of root (into-array String []))
                                          (into-array java.nio.file.LinkOption []))
                  canon-allowed (.toRealPath (Path/of allowed (into-array String []))
                                             (into-array java.nio.file.LinkOption []))
                  res (sources/resolve-contained-path canon-root [canon-allowed] "store-link/dangling.md")]
              (is (result/err? res))
              (is (= :sources/symlink-escape (-> res :errors first :code))))
            (finally
              (delete-tree! root)
              (delete-tree! allowed)
              (delete-tree! outside)))))

      (testing "rejects intermediate directory symlink escape under --out"
        (let [out (temp-dir "citena-out-dir-link-")
              outside (temp-dir "citena-out-dir-outside-")]
          (try
            (Files/createSymbolicLink
             (Path/of out (into-array String ["sub"]))
             (Path/of outside (into-array String []))
             (into-array FileAttribute []))
            (let [res (fs/write-outputs-atomically! out {"sub/evil.txt" "OVERWRITTEN"})]
              (is (result/err? res))
              (is (not (.exists (io/file outside "evil.txt")))))
            (finally
              (delete-tree! out)
              (delete-tree! outside)))))

      (testing "build --check on nonexistent --out exits 1 without creating directory"
        (let [proj (temp-dir "citena-chk-proj-")
              nonexistent (str (io/file dir "does-not-exist-out"))]
          (try
            (write-file! proj "document.yaml"
                         "schema_version: 1\nid: chk\nnodes:\n  - id: p1\n    kind: prose\n    body: Hello.\n")
            (let [res (cli/run-cli ["build" "--project" proj "--out" nonexistent "--check"])]
              (is (= 1 (:exit res)))
              (is (not (.exists (io/file nonexistent)))))
            (finally
              (delete-tree! proj)))))

      (testing "containment error in CLI with --format json emits valid JSON error envelope"
        (let [proj (temp-dir "citena-json-err-proj-")
              srcs (temp-dir "citena-json-err-srcs-")]
          (try
            (write-file! srcs "guide.md" "# Guide\n\nText.\n")
            (write-file! proj "sources.yaml"
                         (str "schema_version: 1\n"
                              "sources:\n"
                              "  guide:\n"
                              "    witness:\n"
                              "      witness_id: w1\n"
                              "      kind: git_file\n"
                              "      repo: https://example.org/org/repo.git\n"
                              "      rev: 0123456789abcdef\n"
                              "      path: guide.md\n"
                              "    span:\n"
                              "      exact: Text.\n"
                              "      match_mode: raw_markdown\n"
                              "    hashes:\n"
                              "      file_sha256: " (hash/sha256-string "# Guide\n\nText.\n") "\n"
                              "      quote_sha256: " (hash/sha256-string "Text.") "\n"))
            (write-file! proj "document.yaml"
                         (str "schema_version: 1\n"
                              "id: jerr\n"
                              "nodes:\n"
                              "  - id: r1\n"
                              "    kind: prose\n"
                              "    verification_status: verified\n"
                              "    citations:\n"
                              "      - source_id: guide\n"
                              "        path: ../escape.md\n"
                              "    body: Claim.\n"))
            (let [res (cli/run-cli ["verify" "--project" proj
                                    "--source" (str "guide=" srcs)
                                    "--format" "json"])
                  parsed (json/parse-string (:out res) true)]
              (is (= 2 (:exit res)))
              (is (= "" (:err res)))
              (is (false? (:ok parsed)))
              (is (seq (:errors parsed))))
            (finally
              (delete-tree! proj)
              (delete-tree! srcs)))))

      (testing "synth --write accepts --cmd=PROG form"
        (let [synth-dir (temp-dir "citena-cli-synth-eq-")
              synth-script (write-exec-script! synth-dir "synth-eq.sh"
                                               "#!/usr/bin/env bash\nprintf 'Eq output %s.' \"$1\"\n")]
          (try
            (write-file! synth-dir "document.yaml"
                         (str "schema_version: 1\n"
                              "id: sdoc-eq\n"
                              "nodes:\n"
                              "  - id: syn1\n"
                              "    kind: synthesize\n"
                              "    title: Summary\n"
                              "    prompt: Summarize.\n"
                              "    model: mock\n"
                              "    children:\n"
                              "      - id: p1\n"
                              "        kind: prose\n"
                              "        body: Deterministic input.\n"))
            (let [wr-res (cli/run-cli ["synth" "--project" synth-dir "--write"
                                       (str "--cmd=" synth-script) "eq-arg"])]
              (is (= 0 (:exit wr-res)))
              (is (string/includes? (slurp (io/file synth-dir "synth.lock.yaml"))
                                    "Eq output eq-arg."))
              (is (result/ok? (yaml/parse-string (slurp (io/file synth-dir "synth.lock.yaml"))))))
            (finally
              (delete-tree! synth-dir)))))
      (finally
        (delete-tree! dir)))))

(deftest cli-ergonomics-config-watch-and-policy-gates-test
  (let [proj (temp-dir "citena-ergo-proj-")
        srcs (temp-dir "citena-ergo-srcs-")
        orig-md "# Guide\n\nPrimary rule text stays intact here.\n"
        ambient-md "# Guide\n\nPrimary rule text stays intact here.\n\n# Footer\n\nAmbient note.\n"
        rewrap-md "# Guide\n\nPrimary rule text\nstays intact here.\n"
        container {:kind :heading_section :heading_path ["guide"]}
        span {:exact "Primary rule text" :match_mode :raw_markdown}
        hashes (:hashes (:value (anchor/resolve-anchor orig-md {:container container :span span})))
        sources-yaml (str "schema_version: 1\n"
                          "sources:\n"
                          "  guide:\n"
                          "    witness:\n"
                          "      witness_id: w-guide\n"
                          "      kind: git_file\n"
                          "      repo: https://example.org/org/repo.git\n"
                          "      rev: 0123456789abcdef\n"
                          "      path: guide.md\n"
                          "    container:\n"
                          "      kind: heading_section\n"
                          "      heading_path:\n"
                          "        - guide\n"
                          "    span:\n"
                          "      exact: Primary rule text\n"
                          "      match_mode: raw_markdown\n"
                          "    hashes:\n"
                          "      file_sha256: " (:file_sha256 hashes) "\n"
                          "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                          "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                          "      quote_sha256: " (:quote_sha256 hashes) "\n")
        citations-yaml (str "schema_version: 1\n"
                            "citations:\n"
                            "  - source_id: guide\n"
                            "    mode: cite\n")]
    (try
      (write-file! proj "sources.yaml" sources-yaml)
      (write-file! proj "citations.yaml" citations-yaml)
      (write-file! srcs "guide.md" orig-md)

      (testing "subcommand --help prints formatted subcommand flags"
        (let [v-help (cli/run-cli ["verify" "--help"])
              b-help (cli/run-cli ["build" "--help"])
              s-help (cli/run-cli ["schema" "export" "--help"])]
          (is (= 0 (:exit v-help)))
          (is (string/includes? (:out v-help) "--config"))
          (is (not (string/includes? (:out v-help) "--no-drift")))
          (is (string/includes? (:out v-help) "--graph-only"))
          (is (string/includes? (:out v-help) "--public-only"))
          (is (= 0 (:exit b-help)))
          (is (string/includes? (:out b-help) "--check"))
          (is (= 0 (:exit s-help)))
          (is (string/includes? (:out s-help) "--out"))))

      (testing "human errors print qualified error keywords"
        (let [unk (cli/run-cli ["unknown-cmd"])
              bad-opt (cli/run-cli ["verify" "--bogus-flag"])]
          (is (= 2 (:exit unk)))
          (is (string/includes? (:err unk) "error [cli/unknown-subcommand]"))
          (is (= 2 (:exit bad-opt)))
          (is (string/includes? (:err bad-opt) "error [cli/invalid-args]"))))

      (testing "unknown or misplaced flags at root and group commands fail closed with exit 2 while help exits 0"
        (doseq [bad-argv [["--bogus"]
                          ["--bogus" "verify"]
                          ["--strict" "verify"]
                          ["schema" "--bogus"]
                          ["schema" "--bogus" "export"]
                          ["snapshot" "--bogus"]]]
          (let [res (cli/run-cli bad-argv)]
            (is (= 2 (:exit res)) (pr-str bad-argv))
            (is (string/includes? (:err res) "error [cli/invalid-args]") (pr-str bad-argv))))
        (doseq [help-argv [[]
                           ["help"]
                           ["-h"]
                           ["--help"]
                           ["schema"]
                           ["schema" "help"]
                           ["schema" "--help"]
                           ["snapshot"]
                           ["snapshot" "help"]
                           ["snapshot" "--help"]]]
          (let [res (cli/run-cli help-argv)]
            (is (= 0 (:exit res)) (pr-str help-argv))
            (is (string/includes? (:out res) "Usage: citena") (pr-str help-argv)))))

      (testing "auto-discovered citena.yaml and --config override defaults while CLI flags override config"
        (write-file! srcs "guide.md" rewrap-md)
        (is (= 1 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)]))))
        (is (= 0 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs) "--no-strict"]))))

        (write-file! proj "citena.yaml" "drift:\n  strict: false\n")
        (is (= 0 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)]))))
        (is (= 1 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs) "--strict"]))))

        (let [custom-cfg (write-file! proj "custom-config.yaml"
                                      "drift:\n  strict: false\n  fail_on:\n    - ambient_update\n    - quote_drift\n")]
          (write-file! srcs "guide.md" ambient-md)
          (let [res (cli/run-cli ["verify" "--project" proj "--config" custom-cfg
                                  "--source" (str "guide=" srcs) "--format" "json"])
                parsed (json/parse-string (:out res) true)]
            (is (= 1 (:exit res)))
            (is (some #{"ambient_update"} (:failures parsed)))))

        (testing "explicit missing --config fails closed with exit 2"
          (let [missing-res (cli/run-cli ["verify" "--project" proj "--config" (str proj "/missing.yaml")])]
            (is (= 2 (:exit missing-res)))
            (is (string/includes? (:err missing-res) "error [fs/not-found]"))))

        (testing "unknown or malformed config fails closed with exit 2"
          (write-file! proj "citena.yaml" "drift:\n  strcit: true\n")
          (let [bad-cfg (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)])]
            (is (= 2 (:exit bad-cfg)))
            (is (string/includes? (:err bad-cfg) "error [defaults/unknown-key]")))
          (.delete (io/file proj "citena.yaml"))))

      (testing "citena.yaml privacy.show_private is honored and overridden by --no-show-private"
        (let [priv-proj (temp-dir "citena-priv-cfg-")]
          (try
            (write-file! priv-proj "sources.yaml"
                         (str "schema_version: 1\n"
                              "sources:\n"
                              "  priv:\n"
                              "    witness:\n"
                              "      witness_id: w-priv\n"
                              "      kind: local_file\n"
                              "      path: /secret/internal.md\n"))
            (write-file! priv-proj "citations.yaml"
                         "schema_version: 1\ncitations:\n  - source_id: priv\n    mode: cite\n")
            (write-file! priv-proj "citena.yaml" "privacy:\n  show_private: true\n")
            (let [shown (cli/run-cli ["pairs" "--project" priv-proj "--format" "json"])
                  redacted (cli/run-cli ["pairs" "--project" priv-proj "--no-show-private" "--format" "json"])]
              (is (= 0 (:exit shown)))
              (is (string/includes? (:out shown) "/secret/internal.md"))
              (is (= 0 (:exit redacted)))
              (is (not (string/includes? (:out redacted) "/secret/internal.md"))))
            (finally
              (delete-tree! priv-proj)))))

      (testing "watch.yaml rejects extra sibling keys, misspelled keys, empty/scalar files, and malformed globs"
        (write-file! srcs "guide.md" orig-md)
        (write-file! proj "watch.yaml"
                     "watch:\n  - source_id: guide\n    patterns:\n      - '*.md'\nextra_key: true\n")
        (let [extra-res (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)])]
          (is (= 2 (:exit extra-res)))
          (is (string/includes? (:err extra-res) "error [schema/invalid]")))
        (write-file! proj "watch.yaml"
                     "- source: guide\n  pattern:\n    - '*.md'\n")
        (let [misspelled-res (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)])]
          (is (= 2 (:exit misspelled-res)))
          (is (string/includes? (:err misspelled-res) "error [schema/invalid]")))
        (write-file! proj "watch.yaml" "")
        (let [empty-res (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)])]
          (is (= 2 (:exit empty-res)))
          (is (string/includes? (:err empty-res) "error [schema/invalid]")))
        (write-file! proj "watch.yaml"
                     "schema_version: 1\nwatch:\n  - source_id: guide\n    patterns:\n      - 'docs/[unclosed.md'\n")
        (let [bad-glob-human (cli/run-cli ["verify" "--project" proj])
              bad-glob-json (cli/run-cli ["verify" "--project" proj "--format" "json"])
              parsed-bad (json/parse-string (:out bad-glob-json) true)]
          (is (= 2 (:exit bad-glob-human)))
          (is (string/includes? (:err bad-glob-human) "error [watch/invalid-glob]"))
          (is (= 2 (:exit bad-glob-json)))
          (is (false? (:ok parsed-bad)))
          (is (= "watch/invalid-glob" (-> parsed-bad :errors first :code))))
        (.delete (io/file proj "watch.yaml"))
        (let [scalar-watch (write-file! proj "scalar-watch.yaml" "\"not-an-array\"")
              scalar-res (cli/run-cli ["verify" "--project" proj "--watch" scalar-watch])]
          (is (= 2 (:exit scalar-res)))
          (is (string/includes? (:err scalar-res) "error [schema/invalid]"))))

      (testing "synthesis.lock_path in citena.yaml is honored and containment-checked"
        (let [synth-dir (temp-dir "citena-lock-cfg-")
              synth-script (write-exec-script! synth-dir "synth.sh"
                                               "#!/usr/bin/env bash\nprintf 'Custom lock %s.' \"$1\"\n")]
          (try
            (write-file! synth-dir "document.yaml"
                         (str "schema_version: 1\n"
                              "id: lock-cfg-doc\n"
                              "nodes:\n"
                              "  - id: syn1\n"
                              "    kind: synthesize\n"
                              "    title: Summary\n"
                              "    prompt: Summarize.\n"
                              "    model: mock\n"
                              "    children:\n"
                              "      - id: p1\n"
                              "        kind: prose\n"
                              "        body: Deterministic input.\n"))
            (write-file! synth-dir "citena.yaml" "synthesis:\n  lock_path: locks/custom.lock.yaml\n")
            (let [wr-res (cli/run-cli ["synth" "--project" synth-dir "--write" "--cmd" synth-script "ok"])
                  chk-res (cli/run-cli ["synth" "--project" synth-dir "--check"])]
              (is (= 0 (:exit wr-res)))
              (is (.exists (io/file synth-dir "locks/custom.lock.yaml")))
              (is (= 0 (:exit chk-res))))
            (write-file! synth-dir "citena.yaml" "synthesis:\n  lock_path: ../escape.lock.yaml\n")
            (let [esc-res (cli/run-cli ["synth" "--project" synth-dir "--check"])]
              (is (= 2 (:exit esc-res)))
              (is (string/includes? (:err esc-res) "error [emit/escaping-path]")))
            (finally
              (delete-tree! synth-dir)))))

      (testing "--graph-only, --public-only, and unused witnesses on offline registries"
        (let [reg-dir (temp-dir "citena-offline-reg-")]
          (try
            (write-file! reg-dir "sources.yaml"
                         (str "schema_version: 1\n"
                              "sources:\n"
                              "  web-spec:\n"
                              "    witness:\n"
                              "      witness_id: w-web\n"
                              "      kind: web_doc\n"
                              "      url: https://example.org/spec\n"
                              "  unused-cli:\n"
                              "    witness:\n"
                              "      witness_id: w-cli\n"
                              "      kind: local_cli\n"
                              "      command:\n"
                              "        - git\n"
                              "        - --version\n"))
            (write-file! reg-dir "citations.yaml"
                         "schema_version: 1\ncitations:\n  - source_id: web-spec\n    mode: cite\n")
            (let [graph-only-human (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--no-strict"])
                  graph-only (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--no-strict" "--format" "json"])
                  strict-unused (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--format" "json"])
                  pub-ok (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--no-strict" "--public-only"])]
              (is (= 0 (:exit graph-only-human)))
              (is (string/includes? (:out graph-only-human) "drift: skipped"))
              (is (string/includes? (:out graph-only-human) "warnings: 1 unused witness(es): unused-cli"))
              (is (= 0 (:exit graph-only)))
              (is (true? (:drift_skipped (json/parse-string (:out graph-only) true))))
              (is (= 1 (:exit strict-unused)))
              (is (some #{"unused_witnesses"} (:failures (json/parse-string (:out strict-unused) true))))
              (is (= 0 (:exit pub-ok))))

            ;; watch.yaml gaps still run under --graph-only when --source is provided.
            (let [watch-src (temp-dir "citena-watch-graphonly-")]
              (try
                (write-file! watch-src "docs/new.md" "# New\n")
                (write-file! reg-dir "watch.yaml"
                             "schema_version: 1\nwatch:\n  - source_id: web-spec\n    patterns:\n      - 'docs/**/*.md'\n")
                (let [w-res (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--no-strict"
                                          "--source" (str "web-spec=" watch-src) "--format" "json"])
                      w-strict (cli/run-cli ["verify" "--project" reg-dir "--graph-only"
                                             "--source" (str "web-spec=" watch-src) "--format" "json"])]
                  (is (= 0 (:exit w-res)))
                  (is (= 1 (get-in (json/parse-string (:out w-res) true) [:drift :summary :watch_gaps])))
                  (is (= 1 (:exit w-strict)))
                  (is (some #{"watch_gaps"} (:failures (json/parse-string (:out w-strict) true)))))
                (.delete (io/file reg-dir "watch.yaml"))
                (finally
                  (delete-tree! watch-src))))

            ;; Dangling source_id still fails under --graph-only with qualified graph error keyword.
            (write-file! reg-dir "citations.yaml"
                         "schema_version: 1\ncitations:\n  - source_id: missing-src\n    mode: cite\n")
            (let [dangling (cli/run-cli ["verify" "--project" reg-dir "--graph-only"])]
              (is (= 1 (:exit dangling)))
              (is (string/includes? (:err dangling) "error [graph/dangling-source-id]")))

            ;; --public-only rejects local_file and non-public witnesses with exit 1.
            (write-file! reg-dir "citations.yaml"
                         "schema_version: 1\ncitations:\n  - source_id: web-spec\n    mode: cite\n")
            (write-file! reg-dir "sources.yaml"
                         (str "schema_version: 1\n"
                              "sources:\n"
                              "  web-spec:\n"
                              "    witness:\n"
                              "      witness_id: w-web\n"
                              "      kind: web_doc\n"
                              "      url: https://example.org/spec\n"
                              "      visibility: private\n"
                              "  local-note:\n"
                              "    witness:\n"
                              "      witness_id: w-local\n"
                              "      kind: local_file\n"
                              "      path: /secret/local.md\n"))
            (let [pub-bad (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--public-only"])
                  pub-bad-json (cli/run-cli ["verify" "--project" reg-dir "--graph-only" "--public-only" "--format" "json"])
                  parsed-pub (json/parse-string (:out pub-bad-json) true)
                  non-pub-findings (filterv #(= "policy/non-public-witness" (:code %))
                                            (:policy_findings parsed-pub))]
              (is (= 1 (:exit pub-bad)))
              (is (string/includes? (:out pub-bad) "policy/non-public-witness"))
              (is (not (string/includes? (:out pub-bad) "/secret/local.md")))
              (is (= 1 (:exit pub-bad-json)))
              (is (= 2 (count non-pub-findings)))
              (is (not (string/includes? (:out pub-bad-json) "/secret/local.md"))))
            (finally
              (delete-tree! reg-dir)))))

      (testing "mixed anchored + unanchored witnesses pass --strict by default and fail only when opted into drift.fail_on"
        (let [mix-proj (temp-dir "citena-mixed-proj-")
              mix-srcs (temp-dir "citena-mixed-srcs-")]
          (try
            (let [guide "# Guide\n\nAnchored claim quote here.\n"
                  span {:exact "Anchored claim quote" :match_mode :raw_markdown}
                  container {:kind :paragraph :heading_path ["guide"] :index 0}
                  hashes (:hashes (:value (anchor/resolve-anchor guide {:container container :span span})))]
              (write-file! mix-srcs "docs/guide.md" guide)
              (write-file! mix-proj "sources.yaml"
                           (str "schema_version: 1\n"
                                "sources:\n"
                                "  git-guide:\n"
                                "    witness:\n"
                                "      witness_id: w-git\n"
                                "      kind: git_file\n"
                                "      repo: https://example.org/r.git\n"
                                "      rev: 0123456789abcdef\n"
                                "      path: docs/guide.md\n"
                                "  remote-web:\n"
                                "    witness:\n"
                                "      witness_id: w-web\n"
                                "      kind: web_doc\n"
                                "      url: https://example.org/remote\n"
                                "  ref-book:\n"
                                "    witness:\n"
                                "      witness_id: w-bib\n"
                                "      kind: bibliographic\n"
                                "      title: Reference Manual\n"))
              (write-file! mix-proj "citations.yaml"
                           (str "schema_version: 1\n"
                                "citations:\n"
                                "  - source_id: git-guide\n"
                                "    mode: cite\n"
                                "    container:\n"
                                "      kind: paragraph\n"
                                "      heading_path:\n"
                                "        - guide\n"
                                "      index: 0\n"
                                "    span:\n"
                                "      exact: Anchored claim quote\n"
                                "      match_mode: raw_markdown\n"
                                "    hashes:\n"
                                "      file_sha256: " (:file_sha256 hashes) "\n"
                                "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                                "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                                "      quote_sha256: " (:quote_sha256 hashes) "\n"
                                "  - source_id: remote-web\n"
                                "    mode: cite\n"
                                "  - source_id: ref-book\n"
                                "    mode: cite\n"))
              (let [verify-strict (cli/run-cli ["verify" "--project" mix-proj "--strict"
                                                "--source" (str "git-guide=" mix-srcs)])
                    verify-json (cli/run-cli ["verify" "--project" mix-proj "--strict"
                                              "--source" (str "git-guide=" mix-srcs)
                                              "--format" "json"])
                    drift-strict (cli/run-cli ["drift" "--project" mix-proj "--strict"
                                               "--source" (str "git-guide=" mix-srcs)])
                    parsed (json/parse-string (:out verify-json) true)]
                (is (= 0 (:exit verify-strict)) (:err verify-strict))
                (is (string/includes? (:out verify-strict) "unanchored=2"))
                (is (= 0 (:exit verify-json)))
                (is (= 1 (get-in parsed [:drift :summary :fresh])))
                (is (= 2 (get-in parsed [:drift :summary :unanchored])))
                (is (= 0 (:exit drift-strict)))
                (is (string/includes? (:out drift-strict) "unanchored=2")))

              ;; Opting unanchored into drift.fail_on causes exit 1 and populates :failures.
              (write-file! mix-proj "citena.yaml"
                           "drift:\n  fail_on:\n    - quote_drift\n    - unanchored\n")
              (let [fail-res (cli/run-cli ["verify" "--project" mix-proj
                                           "--source" (str "git-guide=" mix-srcs)
                                           "--format" "json"])
                    parsed (json/parse-string (:out fail-res) true)]
                (is (= 1 (:exit fail-res)))
                (is (some #{"unanchored"} (:failures parsed)))))
            (finally
              (delete-tree! mix-proj)
              (delete-tree! mix-srcs)))))

      (testing "vendored web_doc and local_cli snapshots enforce containment, limits, ambient_update, and snapshot_mismatch"
        (let [snap-proj (temp-dir "citena-snap-proj-")
              snap-srcs (temp-dir "citena-snap-srcs-")
              outside (temp-dir "citena-snap-outside-")]
          (try
            (let [base "# Upstream\n\nStable cited line.\n"
                  churned (str "<!-- nonce=123 -->\n\n" base "\nFooter.\n")
                  container {:kind :paragraph :heading_path ["upstream"] :index 0}
                  span {:exact "Stable cited line." :match_mode :raw_markdown}
                  hashes (:hashes (:value (anchor/resolve-anchor base {:container container :span span})))
                  base-sha (hash/sha256-string base)
                  cli-raw "flag_a enabled\n"
                  cli-sha (hash/sha256-string cli-raw)]
              (write-file! snap-srcs "web/page.md" churned)
              (write-file! snap-srcs "cli/out.txt" "flag_a disabled\n")
              (write-file! outside "secret.md" "outside secret\n")
              (Files/createSymbolicLink (.resolve (Path/of snap-srcs (into-array String [])) "escape.md")
                                        (.resolve (Path/of outside (into-array String [])) "secret.md")
                                        (into-array FileAttribute []))
              (write-file! snap-proj "sources.yaml"
                           (str "schema_version: 1\n"
                                "sources:\n"
                                "  web-doc:\n"
                                "    path: web/page.md\n"
                                "    snapshot:\n"
                                "      sha256: " base-sha "\n"
                                "    witness:\n"
                                "      witness_id: w-web\n"
                                "      kind: web_doc\n"
                                "      url: https://example.org/page\n"
                                "      etag: '\"v1\"'\n"
                                "      last_modified: Tue, 01 Apr 2026 12:00:00 GMT\n"
                                "  cli-out:\n"
                                "    path: cli/out.txt\n"
                                "    snapshot:\n"
                                "      sha256: " cli-sha "\n"
                                "    witness:\n"
                                "      witness_id: w-cli\n"
                                "      kind: local_cli\n"
                                "      command:\n"
                                "        - tool\n"
                                "        - list\n"))
              (write-file! snap-proj "citations.yaml"
                           (str "schema_version: 1\n"
                                "citations:\n"
                                "  - source_id: web-doc\n"
                                "    mode: cite\n"
                                "    container:\n"
                                "      kind: paragraph\n"
                                "      heading_path:\n"
                                "        - upstream\n"
                                "      index: 0\n"
                                "    span:\n"
                                "      exact: Stable cited line.\n"
                                "      match_mode: raw_markdown\n"
                                "    hashes:\n"
                                "      file_sha256: " (:file_sha256 hashes) "\n"
                                "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                                "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                                "      quote_sha256: " (:quote_sha256 hashes) "\n"))
              ;; Anchored web snapshot with outer chrome churn -> ambient_update, exit 0 even under --strict.
              (let [web-ok (cli/run-cli ["verify" "--project" snap-proj "--strict"
                                         "--source" (str "web-doc=" snap-srcs)
                                         "--source" (str "cli-out=" snap-srcs)
                                         "--format" "json"])
                    ;; Unused cli-out would fail --strict; test drift --strict directly for ambient_update.
                    drift-ok (cli/run-cli ["drift" "--project" snap-proj "--strict"
                                           "--source" (str "web-doc=" snap-srcs)
                                           "--format" "json"])
                    drift-parsed (json/parse-string (:out drift-ok) true)]
                (is (= 1 (:exit web-ok))) ;; unused-witnesses under --strict
                (is (= 0 (:exit drift-ok)))
                (is (= "ambient_update" (get-in drift-parsed [:results 0 :status])))
                (is (= "ambient_edit" (get-in drift-parsed [:results 0 :reason]))))

              ;; Adding snapshot-only cli-out whose bytes diverged -> quote_drift / snapshot_mismatch, exit 1.
              (write-file! snap-proj "citations.yaml"
                           (str "schema_version: 1\n"
                                "citations:\n"
                                "  - source_id: web-doc\n"
                                "    mode: cite\n"
                                "    container:\n"
                                "      kind: paragraph\n"
                                "      heading_path:\n"
                                "        - upstream\n"
                                "      index: 0\n"
                                "    span:\n"
                                "      exact: Stable cited line.\n"
                                "      match_mode: raw_markdown\n"
                                "    hashes:\n"
                                "      file_sha256: " (:file_sha256 hashes) "\n"
                                "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                                "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                                "      quote_sha256: " (:quote_sha256 hashes) "\n"
                                "  - source_id: cli-out\n"
                                "    mode: cite\n"))
              (let [mismatch (cli/run-cli ["verify" "--project" snap-proj
                                           "--source" (str "web-doc=" snap-srcs)
                                           "--source" (str "cli-out=" snap-srcs)
                                           "--format" "json"])
                    parsed (json/parse-string (:out mismatch) true)]
                (is (= 1 (:exit mismatch)))
                (is (= "snapshot_mismatch" (get-in parsed [:drift :results 1 :reason]))))

              ;; citena recover succeeds (exit 0) on a mixed project with anchored quote_drift + snapshot_mismatch,
              ;; and api/recover :all? true preserves unanchored reasons without :recovery/missing-pattern.
              (write-file! snap-srcs "web/page.md" "# Upstream\n\nStable revised line.\n")
              (let [rec-res (cli/run-cli ["recover" "--project" snap-proj
                                          "--source" (str "web-doc=" snap-srcs)
                                          "--source" (str "cli-out=" snap-srcs)
                                          "--format" "json"])
                    rec-parsed (json/parse-string (:out rec-res) true)
                    by-src (into {} (map (juxt :source_id identity)) (:proposals rec-parsed))]
                (is (= 0 (:exit rec-res)) (:err rec-res))
                (is (seq (get-in by-src ["web-doc" :candidates])))
                (is (= "quote_drift" (get-in by-src ["cli-out" :status])))
                (is (= "snapshot_mismatch" (get-in by-src ["cli-out" :reason])))
                (is (= [] (get-in by-src ["cli-out" :candidates]))))

              (let [all-proj {:sources {:schema_version 1
                                        :sources {"unmounted-web" {:witness {:witness_id "w-um"
                                                                             :kind :web_doc
                                                                             :url "https://example.org/um"
                                                                             :private true}}
                                                  "unmounted-local" {:witness {:witness_id "w-ul"
                                                                               :kind :local_file
                                                                               :path "/secret/missing.md"}}
                                                  "mounted-unanchored" {:path "web/page.md"
                                                                        :witness {:witness_id "w-ma"
                                                                                  :kind :web_doc
                                                                                  :url "https://example.org/ma"}}}}
                              :citations {:schema_version 1
                                          :citations [{:source_id "unmounted-web" :mode :cite}
                                                      {:source_id "unmounted-local" :mode :cite}
                                                      {:source_id "mounted-unanchored" :mode :cite}]}}
                    all-res (api/recover all-proj {:all? true
                                                   :source-store {"mounted-unanchored" {"web/page.md" base}}})
                    by-src (into {} (map (juxt :source_id identity)) (get-in all-res [:value :proposals]))]
                (is (result/ok? all-res) (pr-str all-res))
                (is (= :unanchored (get-in by-src ["unmounted-web" :status])))
                (is (= :no_local_snapshot (get-in by-src ["unmounted-web" :reason])))
                (is (= [] (get-in by-src ["unmounted-web" :candidates])))
                (is (= :quote_drift (get-in by-src ["unmounted-local" :status])))
                (is (= :missing_file (get-in by-src ["unmounted-local" :reason])))
                (is (= "[redacted-local-file]" (get-in by-src ["unmounted-local" :witness :path])))
                (is (true? (get-in by-src ["unmounted-local" :witness :redacted])))
                (is (not (string/includes? (pr-str all-res) "/secret/missing.md")))
                (is (= :unanchored (get-in by-src ["mounted-unanchored" :status])))
                (is (= :unanchored_witness (get-in by-src ["mounted-unanchored" :reason])))
                (is (= [] (get-in by-src ["mounted-unanchored" :candidates]))))

              ;; Mounting --source for an unpathed web_doc witness cleanly stays :unanchored (exit 0)
              ;; rather than triggering a containment error on nil rel-path.
              (write-file! snap-proj "sources.yaml"
                           (str "schema_version: 1\n"
                                "sources:\n"
                                "  unpathed-web:\n"
                                "    witness:\n"
                                "      witness_id: w-unpathed\n"
                                "      kind: web_doc\n"
                                "      url: https://example.org/unpathed\n"
                                "  web-doc:\n"
                                "    path: web/page.md\n"
                                "    snapshot:\n"
                                "      sha256: " base-sha "\n"
                                "    witness:\n"
                                "      witness_id: w-web\n"
                                "      kind: web_doc\n"
                                "      url: https://example.org/page\n"))
              (write-file! snap-proj "citations.yaml"
                           "schema_version: 1\ncitations:\n  - source_id: unpathed-web\n    mode: cite\n")
              (let [unpathed-res (cli/run-cli ["drift" "--project" snap-proj "--strict"
                                               "--source" (str "unpathed-web=" snap-srcs)
                                               "--format" "json"])
                    unpathed-parsed (json/parse-string (:out unpathed-res) true)
                    nil-read (sources/read-source-bytes
                              {"unpathed-web" (.toRealPath (Path/of snap-srcs (into-array String []))
                                                           (into-array java.nio.file.LinkOption []))}
                              []
                              "unpathed-web"
                              nil)]
                (is (= 0 (:exit unpathed-res)) (:err unpathed-res))
                (is (= "unanchored" (get-in unpathed-parsed [:results 0 :status])))
                (is (= "no_local_snapshot" (get-in unpathed-parsed [:results 0 :reason])))
                (is (result/ok? nil-read))
                (is (nil? (:value nil-read))))

              ;; Traversal (..), escaping symlink, and oversized file all fail with exit code 2.
              (write-file! snap-proj "citations.yaml"
                           "schema_version: 1\ncitations:\n  - source_id: web-doc\n    mode: cite\n    path: ../escape.md\n")
              (is (= 2 (:exit (cli/run-cli ["drift" "--project" snap-proj
                                            "--source" (str "web-doc=" snap-srcs)]))))
              (write-file! snap-proj "citations.yaml"
                           "schema_version: 1\ncitations:\n  - source_id: web-doc\n    mode: cite\n    path: escape.md\n")
              (is (= 2 (:exit (cli/run-cli ["drift" "--project" snap-proj
                                            "--source" (str "web-doc=" snap-srcs)]))))
              (let [over-limit (sources/read-source-bytes
                                {"web-doc" (.toRealPath (Path/of snap-srcs (into-array String []))
                                                        (into-array java.nio.file.LinkOption []))}
                                []
                                "web-doc"
                                "web/page.md"
                                {:max-file-bytes 8})]
                (is (result/err? over-limit))
                (is (= :sources/file-too-large (-> over-limit :errors first :code)))))
            (finally
              (delete-tree! snap-proj)
              (delete-tree! snap-srcs)
              (delete-tree! outside)))))
      (finally
        (delete-tree! proj)
        (delete-tree! srcs)))))

(deftest cli-schema-bundle-and-defs-export-test
  (let [dir (temp-dir "citena-schema-bundle-")]
    (try
      (let [template-json (write-file! dir "consumer.schema.json"
                                       (json/generate-string
                                        {"$schema" "https://json-schema.org/draft/2020-12/schema"
                                         "$id" "urn:example:schema:consumer"
                                         "type" "object"
                                         "additionalProperties" false
                                         "properties" {"citation" {"$ref" "urn:citena:schema:defs#/$defs/citena.Citation"}
                                                       "reasons" {"$ref" "urn:citena:schema:defs#/$defs/citena.Reasons"}
                                                       "release_range" {"$ref" "urn:citena:schema:defs#/$defs/citena.ReleaseRange"}
                                                       "observation" {"$ref" "urn:citena:schema:ledger#/$defs/citena.ObservationEntry"}}}
                                        {:pretty true}))
            allof-json (write-file! dir "consumer-allof.schema.json"
                                    (json/generate-string
                                     {"$schema" "https://json-schema.org/draft/2020-12/schema"
                                      "type" "object"
                                      "allOf" [{"$ref" "urn:citena:schema:defs#/$defs/citena.Citation"}]
                                      "properties" {"harness_id" {"type" "string" "minLength" 1}}
                                      "required" ["harness_id"]}
                                     {:pretty true}))
            out-file (str (io/file dir "out" "consumer.bundled.schema.json"))
            allof-out (str (io/file dir "out" "consumer-allof.bundled.schema.json"))]

        (testing "schema help and schema bundle help document options cleanly"
          (let [s-help (cli/run-cli ["schema" "--help"])
                b-help (cli/run-cli ["schema" "bundle" "--help"])]
            (is (= 0 (:exit s-help)))
            (is (string/includes? (:out s-help) "export"))
            (is (string/includes? (:out s-help) "bundle"))
            (is (= 0 (:exit b-help)))
            (is (string/includes? (:out b-help) "--input"))
            (is (string/includes? (:out b-help) "--out"))
            (is (string/includes? (:out b-help) "--check"))
            (is (string/includes? (:out b-help) "--open-allof"))))

        (testing "schema bundle writes deterministic self-contained JSON and --check exits 0 on match, 1 on drift without writing"
          (let [stdout-res (cli/run-cli ["schema" "bundle" "--input" template-json])
                write-res (cli/run-cli ["schema" "bundle" "--input" template-json "--out" out-file])
                check-ok (cli/run-cli ["schema" "bundle" "--input" template-json "--out" out-file "--check"])
                written-bytes (slurp out-file :encoding "UTF-8")]
            (is (= 0 (:exit stdout-res)) (:err stdout-res))
            (is (= 0 (:exit write-res)) (:err write-res))
            (is (= 0 (:exit check-ok)) (:err check-ok))
            (is (= (:out stdout-res) written-bytes))
            (is (not (string/includes? written-bytes "/nix/store")))
            (is (nil? (re-find #"\"\$id\"\s*:\s*\"https?://" written-bytes)))
            (is (nil? (re-find #"\"\$ref\"\s*:\s*\"https?://" written-bytes)))
            ;; Modify target file -> --check exits 1 without overwriting.
            (spit out-file "{\"drifted\": true}\n" :encoding "UTF-8")
            (let [check-drift (cli/run-cli ["schema" "bundle" "--input" template-json "--out" out-file "--check"])]
              (is (= 1 (:exit check-drift)))
              (is (= "{\"drifted\": true}\n" (slurp out-file :encoding "UTF-8"))))))

        (testing "schema bundle --open-allof emits unevaluatedProperties: false on extending object"
          (let [res (cli/run-cli ["schema" "bundle" "--input" allof-json "--open-allof" "--out" allof-out])
                chk (cli/run-cli ["schema" "bundle" "--input" allof-json "--open-allof" "--out" allof-out "--check"])
                parsed (json/parse-string (slurp allof-out :encoding "UTF-8"))]
            (is (= 0 (:exit res)) (:err res))
            (is (= 0 (:exit chk)) (:err chk))
            (is (false? (get parsed "unevaluatedProperties")))
            (is (not (contains? (get-in parsed ["$defs" "citena.Citation"]) "additionalProperties")))))

        (testing "schema bundle exits 2 on unresolved URN, remote $ref, $defs collision, and missing args"
          (let [bad-urn (write-file! dir "bad-urn.json"
                                     "{\"type\":\"object\",\"properties\":{\"x\":{\"$ref\":\"urn:citena:schema:defs#/$defs/citena.Missing\"}}}")
                bad-remote (write-file! dir "bad-remote.json"
                                        "{\"type\":\"object\",\"properties\":{\"x\":{\"$ref\":\"https://example.org/x.json\"}}}")
                bad-coll (write-file! dir "bad-coll.json"
                                      "{\"type\":\"object\",\"properties\":{\"x\":{\"$ref\":\"urn:citena:schema:defs#/$defs/citena.ReleaseRange\"}},\"$defs\":{\"citena.ReleaseRange\":{\"type\":\"string\"}}}")]
            (is (= 2 (:exit (cli/run-cli ["schema" "bundle"]))))
            (is (= 2 (:exit (cli/run-cli ["schema" "bundle" "--input" template-json "--check"]))))
            (is (= 2 (:exit (cli/run-cli ["schema" "bundle" "--input" bad-urn]))))
            (is (= 2 (:exit (cli/run-cli ["schema" "bundle" "--input" bad-remote]))))
            (is (= 2 (:exit (cli/run-cli ["schema" "bundle" "--input" bad-coll])))))))
      (finally
        (delete-tree! dir)))))

(deftest cli-pin-inspection-emission-containment-and-exit-codes-test
  (let [dir (temp-dir "citena-pin-cli-")
        srcs (str (io/file dir "sources"))
        outside (temp-dir "citena-pin-outside-")]
    (try
      (.mkdirs (io/file srcs))
      (let [html-content (str "<!doctype html><html><body>"
                              "<nav>Chrome</nav>"
                              "<article class=\"doc\">"
                              "<div class=\"copy-button\">Copy</div>"
                              "<p>First pinned paragraph.</p>"
                              "<p>Second pinned paragraph.</p>"
                              "<time>Updated 1m ago</time>"
                              "</article>"
                              "</body></html>")
            md-content (str "# Intro\n\n"
                            "Repeat phrase: foo and foo.\n\n"
                            "## Table\n\n"
                            "| Key | Value |\n"
                            "| --- | --- |\n"
                            "| a | 1 |\n")
            cli-content (str "feature      stage   enabled\n"
                             "shell_tool   stable  true\n"
                             "hooks_v2     beta    false\n")
            html-file (write-file! srcs "page.html" html-content)
            md-file (write-file! srcs "guide.md" md-content)
            _cli-file (write-file! srcs "features.txt" cli-content)
            outside-file (write-file! outside "secret.txt" "top secret\n")
            symlink-path (.toPath (io/file srcs "escape.html"))]
        (Files/createSymbolicLink symlink-path (.toPath (io/file outside-file)) (into-array FileAttribute []))

        (testing "citena pin --help documents options and sibling commands validate --format allowlist"
          (let [p-help (cli/run-cli ["pin" "--help"])
                v-bad (cli/run-cli ["verify" "--format" "xml"])]
            (is (= 0 (:exit p-help)))
            (is (string/includes? (:out p-help) "--html-selector"))
            (is (string/includes? (:out p-help) "--exclude"))
            (is (string/includes? (:out p-help) "--auto-borders"))
            (is (string/includes? (:out p-help) "--list-containers"))
            (is (string/includes? (:out p-help) "--preview"))
            (is (= 2 (:exit v-bad)))
            (is (string/includes? (:err v-bad) "expected human, json, or yaml"))))

        (testing "--list-containers and --preview work with --file without requiring --source-id"
          (let [md-list (cli/run-cli ["pin" "--file" md-file "--list-containers" "--format" "json"])
                md-parsed (json/parse-string (:out md-list) true)
                html-prev (cli/run-cli ["pin" "--file" html-file
                                        "--html-selector" "article.doc"
                                        "--exclude" ".copy-button"
                                        "--exclude" "time"
                                        "--preview"
                                        "--format" "human"])]
            (is (= 0 (:exit md-list)) (:err md-list))
            (is (= "markdown_document" (:mode md-parsed)))
            (is (seq (:containers md-parsed)))
            (is (= 0 (:exit html-prev)) (:err html-prev))
            (is (string/includes? (:out html-prev) "First pinned paragraph."))
            (is (string/includes? (:out html-prev) ".copy-button:1"))))

        (testing "pinning with --file without --source-id fails closed with exit 2"
          (let [res (cli/run-cli ["pin" "--file" md-file "--exact" "Intro"])]
            (is (= 2 (:exit res)))
            (is (string/includes? (:err res) "error [cli/missing-source-id]"))))

        (testing "emits verified YAML 1.2, canonical JSON, and human output for html_element + exclude"
          (let [yaml-res (cli/run-cli ["pin"
                                       "--source" (str "web=" srcs)
                                       "--source-id" "web"
                                       "--path" "page.html"
                                       "--html-selector" "article.doc"
                                       "--exclude" ".copy-button"
                                       "--exclude" "time"
                                       "--exact" "First pinned paragraph.\n\nSecond pinned paragraph."])
                json-res (cli/run-cli ["pin"
                                       "--source" (str "web=" srcs)
                                       "--source-id" "web"
                                       "--path" "page.html"
                                       "--html-selector" "article.doc"
                                       "--exclude" ".copy-button"
                                       "--exclude" "time"
                                       "--exact" "First pinned paragraph.\n\nSecond pinned paragraph."
                                       "--format" "json"])
                human-res (cli/run-cli ["pin"
                                        "--file" html-file
                                        "--source-id" "web"
                                        "--html-selector" "article.doc"
                                        "--exclude" ".copy-button"
                                        "--exclude" "time"
                                        "--exact" "First pinned paragraph.\n\nSecond pinned paragraph."
                                        "--format" "human"])]
            (is (= 0 (:exit yaml-res)) (:err yaml-res))
            (let [parsed-yaml (yaml/parse-string (:out yaml-res))
                  decoded (schema/decode :citena/Citation (:value parsed-yaml))
                  validated (schema/validate :citena/Citation decoded)]
              (is (result/ok? parsed-yaml))
              (is (result/ok? validated))
              (is (= :html_element (get-in (:value validated) [:container :kind]))))
            (is (= 0 (:exit json-res)) (:err json-res))
            (let [j (json/parse-string (:out json-res) true)]
              (is (contains? j :citation))
              (is (contains? j :resolved))
              (is (contains? j :inspect))
              (is (contains? j :snapshot_sha256))
              (is (= "fresh" (get-in j [:resolved :verified_status]))))
            (is (= 0 (:exit human-res)) (:err human-res))
            (is (string/includes? (:out human-res) "--- kernel ---"))
            (is (string/includes? (:out human-res) "--- citation ---"))))

        (testing "pins local_cli output_scope columns via --source without mutating files"
          (let [res (cli/run-cli ["pin"
                                  "--source" (str "cli=" srcs)
                                  "--source-id" "cli"
                                  "--path" "features.txt"
                                  "--scope-columns" "feature,stage"
                                  "--scope-header-row" "true"
                                  "--scope-key-column" "feature"
                                  "--scope-row-key" "shell_tool"
                                  "--format" "json"])
                j (json/parse-string (:out res) true)]
            (is (= 0 (:exit res)) (:err res))
            (is (= "shell_tool stable" (get-in j [:resolved :quote])))))

        (testing "mode: absence with --match-mode rendered_text only synthesizes rendered_text container span"
          (let [res (cli/run-cli ["pin"
                                  "--file" md-file
                                  "--source-id" "g"
                                  "--mode" "absence"
                                  "--container-kind" "table"
                                  "--heading-path" "Intro"
                                  "--heading-path" "Table"
                                  "--index" "0"
                                  "--match-mode" "rendered_text"
                                  "--format" "json"])
                j (json/parse-string (:out res) true)]
            (is (= 0 (:exit res)) (:err res))
            (is (= "rendered_text" (get-in j [:citation :span :match_mode])))
            (is (= "Key | Value\na | 1" (get-in j [:citation :span :exact])))
            (is (= "fresh" (get-in j [:resolved :verified_status])))))

        (testing "ambiguous span exits 1 with candidate diagnostics and --occurrence --auto-borders succeeds"
          (let [amb (cli/run-cli ["pin" "--file" md-file "--source-id" "g"
                                  "--exact" "foo" "--format" "json"])
                amb-json (json/parse-string (:out amb) true)
                auto (cli/run-cli ["pin" "--file" md-file "--source-id" "g"
                                   "--exact" "foo" "--occurrence" "2" "--auto-borders" "--format" "json"])
                auto-json (json/parse-string (:out auto) true)]
            (is (= 1 (:exit amb)))
            (is (= 2 (count (get-in amb-json [:errors 0 :candidates]))))
            (is (= 0 (:exit auto)) (:err auto))
            (is (nil? (get-in auto-json [:citation :span :occurrence])))
            (is (or (some? (get-in auto-json [:citation :span :prefix]))
                    (some? (get-in auto-json [:citation :span :suffix]))))))

        (testing "exit 1 on missing container/span; exit 2 on invalid selector, raw_markdown on html_element, traversal, and symlink escape"
          (is (= 1 (:exit (cli/run-cli ["pin" "--file" html-file "--source-id" "w"
                                        "--html-selector" "section#missing" "--exact" "x"]))))
          (is (= 2 (:exit (cli/run-cli ["pin" "--file" html-file "--source-id" "w"
                                        "--html-selector" "p:contains(First)" "--exact" "First"]))))
          (is (= 2 (:exit (cli/run-cli ["pin" "--file" html-file "--source-id" "w"
                                        "--html-selector" "article.doc" "--exact" "First"
                                        "--match-mode" "raw_markdown"]))))
          (is (= 2 (:exit (cli/run-cli ["pin" "--source" (str "web=" srcs)
                                        "--source-id" "web" "--path" "../outside/secret.txt"
                                        "--exact" "secret"]))))
          (is (= 2 (:exit (cli/run-cli ["pin" "--source" (str "web=" srcs)
                                        "--source-id" "web" "--path" "escape.html"
                                        "--exact" "secret"])))))

        (testing "zero filesystem mutations occurred in source directory"
          (is (= html-content (slurp html-file :encoding "UTF-8")))
          (is (= md-content (slurp md-file :encoding "UTF-8")))))
      (finally
        (delete-tree! dir)
        (delete-tree! outside)))))

(deftest cli-full-audit-and-pin-sources-policy-test
  (let [dir (temp-dir "citena-cli-adaptive-")]
    (try
      (let [srcs (str dir "/sources")
            html-v1 (str "<!doctype html><html><body><header>Date 1</header>"
                         "<article id=\"spec\"><nav class=\"toc\">TOC</nav>"
                         "<div class=\"copy-button\">Copy</div>"
                         "<div class=\"currency-toggle\">USD</div>"
                         "<p>Context limit is 200k tokens.</p>"
                         "<time>1m ago</time></article></body></html>")
            sources-file (str dir "/sources.yaml")]
        (write-file! dir "sources/snapshots/spec.html" html-v1)
        (write-file! dir "sources.yaml"
                     (str "schema_version: 1\n"
                          "profiles:\n"
                          "  docs-site:\n"
                          "    extends: volatile-web\n"
                          "    html_exclude:\n"
                          "      - nav.toc\n"
                          "      - .copy-button\n"
                          "      - time\n"
                          "sources:\n"
                          "  web-spec:\n"
                          "    path: snapshots/spec.html\n"
                          "    profile: docs-site\n"
                          "    witness:\n"
                          "      witness_id: w-web-spec\n"
                          "      kind: web_doc\n"
                          "      url: https://example.org/spec\n"))

        (testing "citena pin --sources --source-id --preview shows effective exclusions and pins without duplicating them"
          (let [prev (cli/run-cli ["pin"
                                   "--sources" sources-file
                                   "--source" (str "web-spec=" srcs)
                                   "--source-id" "web-spec"
                                   "--html-selector" "article#spec"
                                   "--exclude" ".currency-toggle"
                                   "--preview"
                                   "--format" "human"])
                pinned (cli/run-cli ["pin"
                                     "--sources" sources-file
                                     "--source" (str "web-spec=" srcs)
                                     "--source-id" "web-spec"
                                     "--html-selector" "article#spec"
                                     "--exclude" ".currency-toggle"
                                     "--exact" "Context limit is 200k tokens."
                                     "--format" "json"])
                opt-out (cli/run-cli ["pin"
                                      "--sources" sources-file
                                      "--source" (str "web-spec=" srcs)
                                      "--source-id" "web-spec"
                                      "--html-selector" "article#spec"
                                      "--no-inherit-exclude"
                                      "--preview"
                                      "--format" "json"])]
            (is (= 0 (:exit prev)) (:err prev))
            (is (string/includes? (:out prev) "effective_exclude: nav.toc, .copy-button, time, .currency-toggle"))
            (is (string/includes? (:out prev) "Context limit is 200k tokens."))
            (is (= 0 (:exit pinned)) (:err pinned))
            (let [pj (json/parse-string (:out pinned) true)
                  cit (:citation pj)
                  bad-cit (assoc-in cit [:hashes :quote_sha256]
                                    (str "sha256:" (apply str (repeat 64 "0"))))]
              (is (= [".currency-toggle"] (get-in cit [:container :exclude])))
              (is (= ["nav.toc" ".copy-button" "time" ".currency-toggle"]
                     (get-in pj [:inspect :effective_exclude])))
              (is (= 0 (:exit opt-out)) (:err opt-out))
              (is (= [] (get-in (json/parse-string (:out opt-out) true) [:effective_exclude])))
              ;; Write corrupted citation whose file_sha256 still matches disk:
              ;; default :layered short-circuits Level 1 (exit 0, files_parsed 0),
              ;; while --full-audit catches the corrupted quote_sha256 (exit 1, files_parsed 1).
              (write-file! dir "citations.yaml"
                           (:value (yaml/emit-string {:schema_version 1
                                                      :verification_status :verified
                                                      :citations [bad-cit]})))
              (let [layered-drift (cli/run-cli ["drift" "--project" dir
                                                "--source" (str "web-spec=" srcs)
                                                "--format" "json"])
                    full-drift (cli/run-cli ["drift" "--project" dir
                                             "--source" (str "web-spec=" srcs)
                                             "--full-audit"
                                             "--format" "json"])
                    full-verify (cli/run-cli ["verify" "--project" dir
                                              "--source" (str "web-spec=" srcs)
                                              "--full-audit"
                                              "--format" "json"])
                    ld-json (json/parse-string (:out layered-drift) true)
                    fd-json (json/parse-string (:out full-drift) true)
                    fv-json (json/parse-string (:out full-verify) true)]
                (is (= 0 (:exit layered-drift)) (:err layered-drift))
                (is (= 0 (get-in ld-json [:stats :files_parsed])))
                (is (= 1 (get-in ld-json [:stats :short_circuited_file])))
                (is (= "file" (get-in ld-json [:results 0 :evaluated_to])))
                (is (true? (get-in ld-json [:results 0 :short_circuited])))
                (is (= 1 (:exit full-drift)))
                (is (= 1 (get-in fd-json [:stats :files_parsed])))
                (is (= 0 (get-in fd-json [:stats :short_circuited_file])))
                (is (= 1 (get-in fd-json [:stats :full_span_evaluations])))
                (is (= "quote_drift" (get-in fd-json [:results 0 :status])))
                (is (= "span" (get-in fd-json [:results 0 :evaluated_to])))
                (is (false? (get-in fd-json [:results 0 :short_circuited])))
                (is (= 1 (:exit full-verify)))
                (is (= "quote_drift" (get-in fv-json [:drift :results 0 :status])))))))

        (testing "citena pin --sources --preview --format human succeeds when sources.yaml overrides static-file without outer_churn"
          (let [override-sources (str dir "/override-sources.yaml")]
            (write-file! dir "override-sources.yaml"
                         (str "schema_version: 1\n"
                              "profiles:\n"
                              "  static-file:\n"
                              "    html_exclude:\n"
                              "      - nav.toc\n"
                              "sources:\n"
                              "  web-spec:\n"
                              "    path: snapshots/spec.html\n"
                              "    witness:\n"
                              "      witness_id: w-web-spec\n"
                              "      kind: web_doc\n"
                              "      url: https://example.org/spec\n"))
            (let [res (cli/run-cli ["pin"
                                    "--sources" override-sources
                                    "--source" (str "web-spec=" srcs)
                                    "--source-id" "web-spec"
                                    "--html-selector" "article#spec"
                                    "--preview"
                                    "--format" "human"])]
              (is (= 0 (:exit res)) (:err res))
              (is (string/includes? (:out res) "effective_policy: outer_churn=report"))
              (is (string/includes? (:out res) "effective_exclude: nav.toc")))))

        (testing "citena pin --config fails closed on invalid CSS selectors in citena.yaml drift.profiles"
          (let [bad-cfg (str dir "/bad-citena.yaml")]
            (write-file! dir "bad-citena.yaml"
                         (str "drift:\n"
                              "  profiles:\n"
                              "    bad-site:\n"
                              "      html_exclude:\n"
                              "        - \"div:contains(bad)\"\n"))
            (let [res (cli/run-cli ["pin"
                                    "--config" bad-cfg
                                    "--sources" sources-file
                                    "--source" (str "web-spec=" srcs)
                                    "--source-id" "web-spec"
                                    "--html-selector" "article#spec"
                                    "--preview"
                                    "--format" "json"])]
              (is (= 2 (:exit res)))))))
      (finally
        (delete-tree! dir)))))

(deftest cli-quiet-suppression-ignore-spans-and-snapshot-check-test
  (let [dir (temp-dir "citena-pr2-cli-")
        srcs (str dir "/sources")
        outside (temp-dir "citena-pr2-outside-")]
    (try
      (let [html-v1 (str "<!doctype html><html><body>"
                         "<header>Banner 2026-12-20 nonce=aaa</header>"
                         "<article id=\"limits\">"
                         "<nav class=\"toc\">TOC v1</nav>"
                         "<p>Context limit is 200k tokens (page rendered 2026-12-20 15:04 UTC).</p>"
                         "<time>2026-12-20</time>"
                         "</article></body></html>")
            html-outer (str "<!doctype html><html><body>"
                            "<header>Banner 2026-12-21 nonce=bbb</header>"
                            "<article id=\"limits\">"
                            "<nav class=\"toc\">TOC v2</nav>"
                            "<p>Context limit is 200k tokens (page rendered 2026-12-21 09:00 UTC).</p>"
                            "<time>2026-12-21</time>"
                            "</article></body></html>")
            html-inner (str "<!doctype html><html><body>"
                            "<header>Banner 2026-12-21 nonce=ccc</header>"
                            "<article id=\"limits\">"
                            "<nav class=\"toc\">TOC v2</nav>"
                            "<p>Context limit is 200k tokens (page rendered 2026-12-21 09:00 UTC).</p>"
                            "<p>Added visible prose change.</p>"
                            "<time>2026-12-21</time>"
                            "</article></body></html>")
            sources-file (write-file! dir "sources.yaml"
                                      (str "schema_version: 1\n"
                                           "profiles:\n"
                                           "  docs-inline:\n"
                                           "    extends: volatile-web\n"
                                           "    html_exclude:\n"
                                           "      - nav.toc\n"
                                           "      - time\n"
                                           "    ignore_spans:\n"
                                           "      - start: '(page rendered '\n"
                                           "        end: ' UTC)'\n"
                                           "        max_chars: 48\n"
                                           "sources:\n"
                                           "  web-limits:\n"
                                           "    path: snapshots/limits.html\n"
                                           "    profile: docs-inline\n"
                                           "    witness:\n"
                                           "      witness_id: w-limits\n"
                                           "      kind: web_doc\n"
                                           "      url: https://example.org/limits\n"))
            _ (write-file! dir "citena.yaml"
                           (str "drift:\n"
                                "  fail_on:\n"
                                "    - quote_drift\n"
                                "    - ambient_update\n"))
            _ (write-file! srcs "snapshots/limits.html" html-v1)
            cand-same (write-file! dir "cand-same.html" html-v1)
            cand-outer (write-file! dir "cand-outer.html" html-outer)
            cand-inner (write-file! dir "cand-inner.html" html-inner)
            cand-big (write-file! dir "cand-big.html" (apply str (repeat 2048 "x")))
            cand-bad-utf8 (str dir "/cand-bad-utf8.html")
            _ (Files/write (Path/of cand-bad-utf8 (into-array String []))
                           (byte-array [(unchecked-byte 0xFF) (unchecked-byte 0xFE)])
                           (into-array java.nio.file.OpenOption []))
            outside-secret (write-file! outside "secret.html" html-outer)
            escape-link (str dir "/escape-cand.html")
            _ (Files/createSymbolicLink (Path/of escape-link (into-array String []))
                                        (Path/of outside-secret (into-array String []))
                                        (into-array FileAttribute []))]

        (testing "citena pin --preview displays ignore_spans match counts and [citena:volatile]"
          (let [prev (cli/run-cli ["pin"
                                   "--sources" sources-file
                                   "--source" (str "web-limits=" srcs)
                                   "--source-id" "web-limits"
                                   "--html-selector" "article#limits"
                                   "--preview"
                                   "--format" "human"])]
            (is (= 0 (:exit prev)) (:err prev))
            (is (string/includes? (:out prev) "ignore_spans:"))
            (is (string/includes? (:out prev) "[citena:volatile]"))))

        (let [pinned (cli/run-cli ["pin"
                                   "--sources" sources-file
                                   "--source" (str "web-limits=" srcs)
                                   "--source-id" "web-limits"
                                   "--html-selector" "article#limits"
                                   "--exact" "Context limit is 200k tokens"
                                   "--format" "json"])
              cit (get-in (json/parse-string (:out pinned) true) [:citation])]
          (is (= 0 (:exit pinned)) (:err pinned))
          (write-file! dir "citations.yaml"
                       (:value (yaml/emit-string {:schema_version 1
                                                  :verification_status :verified
                                                  :citations [cit]})))

          (testing "quiet human output omits (suppressed-outer=0) when unchanged, and suppresses outer churn when rotated"
            ;; Baseline unchanged: no (suppressed-outer=...) suffix.
            (let [unchanged-human (cli/run-cli ["drift" "--project" dir "--source" (str "web-limits=" srcs)])]
              (is (= 0 (:exit unchanged-human)) (:err unchanged-human))
              (is (not (string/includes? (:out unchanged-human) "suppressed-outer="))))

            ;; Mutate snapshot to outer + volatile timestamp churn.
            (write-file! srcs "snapshots/limits.html" html-outer)
            (let [quiet-drift (cli/run-cli ["drift" "--project" dir "--strict" "--source" (str "web-limits=" srcs)])
                  quiet-verify (cli/run-cli ["verify" "--project" dir "--strict" "--source" (str "web-limits=" srcs)])
                  shown-drift (cli/run-cli ["drift" "--project" dir "--strict" "--show-suppressed"
                                            "--source" (str "web-limits=" srcs)])
                  shown-verify (cli/run-cli ["verify" "--project" dir "--strict" "--show-suppressed"
                                             "--source" (str "web-limits=" srcs)])
                  no-sup-drift (cli/run-cli ["drift" "--project" dir "--strict" "--no-suppress"
                                             "--source" (str "web-limits=" srcs)])
                  json-drift (cli/run-cli ["drift" "--project" dir "--strict" "--format" "json"
                                           "--source" (str "web-limits=" srcs)])
                  jd (json/parse-string (:out json-drift) true)]
              (is (= 0 (:exit quiet-drift)) (:err quiet-drift))
              (is (string/includes? (:out quiet-drift) "(suppressed-outer=1)"))
              (is (not (string/includes? (:out quiet-drift) "[outer_churn_suppressed]")))
              (is (= 0 (:exit quiet-verify)) (:err quiet-verify))
              (is (string/includes? (:out quiet-verify) "(suppressed-outer=1)"))
              (is (not (string/includes? (:out quiet-verify) "[outer_churn_suppressed]")))
              (is (= 0 (:exit shown-drift)) (:err shown-drift))
              (is (string/includes? (:out shown-drift) "[outer_churn_suppressed]"))
              (is (= 0 (:exit shown-verify)) (:err shown-verify))
              (is (string/includes? (:out shown-verify) "[outer_churn_suppressed]"))
              ;; --no-suppress disables outer_churn: suppress -> raw ambient_update fails because fail_on includes ambient_update.
              (is (= 1 (:exit no-sup-drift)))
              (is (string/includes? (:out no-sup-drift) "ambient_update [ambient_edit]"))
              (is (not (string/includes? (:out no-sup-drift) "suppressed-outer=")))
              ;; JSON always carries full audit fields regardless of human verbosity.
              (is (= 0 (:exit json-drift)))
              (is (= 1 (get-in jd [:summary :suppressed_outer_churn])))
              (is (= "outer_churn_suppressed" (get-in jd [:results 0 :reason])))
              (is (true? (get-in jd [:results 0 :outer_churn_suppressed])))
              (is (= 1 (get-in jd [:stats :files_parsed])))))

          (testing "citena snapshot help and check exit-code contract, read-only guarantee, and containment errors"
            (write-file! srcs "snapshots/limits.html" html-v1)
            (let [s-help (cli/run-cli ["snapshot" "--help"])
                  sc-help (cli/run-cli ["snapshot" "check" "--help"])
                  r-id (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                     "--candidate" cand-same "--format" "json"])
                  r-outer (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                        "--candidate" cand-outer "--format" "json"])
                  r-inner (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                        "--source" (str "web-limits=" srcs)
                                        "--candidate" cand-inner "--format" "json"])
                  r-human (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                        "--candidate" cand-outer "--format" "human"])
                  r-unknown (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "missing"
                                          "--candidate" cand-same])
                  r-missing-cand (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                               "--candidate" (str dir "/nope.html")])
                  r-bad-utf8 (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                           "--candidate" cand-bad-utf8])
                  r-escape-sym (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                             "--candidate" escape-link])
                  r-escape-path (cli/run-cli ["snapshot" "check" "--project" dir "--source-id" "web-limits"
                                              "--path" "../escape.html"
                                              "--candidate" cand-same])
                  small-cfg (write-file! dir "small-limit.yaml" "limits:\n  max_file_bytes: 64\n")
                  r-oversized (cli/run-cli ["snapshot" "check" "--project" dir "--config" small-cfg
                                            "--source-id" "web-limits"
                                            "--candidate" cand-big])]
              (is (= 0 (:exit s-help)))
              (is (string/includes? (:out s-help) "check"))
              (is (string/includes? (:out s-help) "capture"))
              (is (= 0 (:exit sc-help)))
              (is (string/includes? (:out sc-help) "--candidate"))
              (is (string/includes? (:out sc-help) "--kernel-only"))
              (is (= 0 (:exit r-id)) (:err r-id))
              (is (= "identical" (:verdict (json/parse-string (:out r-id) true))))
              (is (= 0 (:exit r-outer)) (:err r-outer))
              (is (= "outer_churn_only" (:verdict (json/parse-string (:out r-outer) true))))
              (is (= 1 (:exit r-inner)))
              (let [inner-json (json/parse-string (:out r-inner) true)]
                (is (= "kernel_changed" (:verdict inner-json)))
                (is (true? (:should_update inner-json)))
                (is (= ["manifest#0"] (:affected_citation_ids inner-json))))
              (is (= 0 (:exit r-human)))
              (is (string/includes? (:out r-human) "snapshot check: outer_churn_only"))
              (is (= 2 (:exit r-unknown)))
              (is (= 2 (:exit r-missing-cand)))
              (is (= 2 (:exit r-bad-utf8)))
              (is (= 2 (:exit r-escape-sym)))
              (is (= 2 (:exit r-escape-path)))
              (is (= 2 (:exit r-oversized)))
              ;; Read-only guarantee: mounted snapshot on disk was never mutated.
              (is (= html-v1 (slurp (io/file srcs "snapshots/limits.html") :encoding "UTF-8")))))))
      (finally
        (delete-tree! dir)
        (delete-tree! outside)))))

(deftest cli-version-flag-test
  (let [expected (str "citena " (cli/citena-version) "\n")]
    (testing "top-level --version and -V print citena <version> and exit 0"
      (is (re-matches #"[0-9]+\.[0-9]+\.[0-9]+.*" (cli/citena-version)))
      (doseq [argv [["--version"] ["-V"]]]
        (let [res (cli/run-cli argv)]
          (is (= 0 (:exit res)) (pr-str argv))
          (is (= expected (:out res)) (pr-str argv))
          (is (= "" (:err res)) (pr-str argv)))))

    (testing "misplaced flags with --version fail closed with exit 2"
      (doseq [argv [["--version" "--bogus"]
                    ["--version" "verify"]
                    ["-V" "pairs"]]]
        (let [res (cli/run-cli argv)]
          (is (= 2 (:exit res)) (pr-str argv))
          (is (string/includes? (:err res) "error [cli/invalid-args]") (pr-str argv)))))))

(deftest cli-pairs-human-table-redaction-and-truncation-test
  (let [empty-proj (temp-dir "citena-pairs-empty-")
        proj (temp-dir "citena-pairs-human-")
        ;; 59 ASCII chars + supplementary-plane emoji (UTF-16 surrogate pair, 2 code units)
        ;; forces truncation right on the surrogate pair boundary (max 60 code units).
        long-quote (str (apply str (repeat 59 "a")) "\uD83D\uDE80 trailing text\nsecond line")]
    (try
      (testing "empty project renders only the summary line"
        (write-file! empty-proj "document.yaml"
                     "schema_version: 1\nid: empty\nnodes:\n  - id: n1\n    kind: prose\n    body: Plain text.\n")
        (let [res (cli/run-cli ["pairs" "--project" empty-proj "--format" "human"])]
          (is (= 0 (:exit res)))
          (is (= "pairs: 0 claim-source pair(s)\n" (:out res)))
          (is (= "" (:err res)))))

      (testing "non-empty project renders aligned, deterministic, redacted table with surrogate-safe quote previews"
        (write-file! proj "sources.yaml"
                     (str "schema_version: 1\n"
                          "sources:\n"
                          "  guide:\n"
                          "    witness:\n"
                          "      witness_id: w-guide\n"
                          "      kind: git_file\n"
                          "      repo: https://example.org/org/repo.git\n"
                          "      rev: 0123456789abcdef\n"
                          "      path: docs/guide.md\n"
                          "    span:\n"
                          "      exact: |\n"
                          "        " (string/replace long-quote "\n" "\n        ") "\n"
                          "      match_mode: raw_markdown\n"
                          "  web-spec:\n"
                          "    witness:\n"
                          "      witness_id: w-web\n"
                          "      kind: web_doc\n"
                          "      url: https://example.org/spec/v1\n"
                          "      presentation_url: https://example.org/spec\n"
                          "    span:\n"
                          "      exact: \"Line one\\nLine two\"\n"
                          "      match_mode: rendered_text\n"
                          "  priv-local:\n"
                          "    witness:\n"
                          "      witness_id: w-priv-local\n"
                          "      kind: local_file\n"
                          "      path: /secret/internal-notes.md\n"
                          "    span:\n"
                          "      exact: \"Top secret verbatim quote\"\n"
                          "      match_mode: raw_markdown\n"
                          "  priv-web:\n"
                          "    witness:\n"
                          "      witness_id: w-priv-web\n"
                          "      kind: web_doc\n"
                          "      url: https://private.internal/confidential\n"
                          "      visibility: private\n"))
        (write-file! proj "document.yaml"
                     (str "schema_version: 1\n"
                          "id: pairs-demo\n"
                          "nodes:\n"
                          "  - id: c1\n"
                          "    kind: prose\n"
                          "    citations:\n"
                          "      - id: g1\n"
                          "        source_id: guide\n"
                          "        mode: transclude\n"
                          "      - id: w1\n"
                          "        source_id: web-spec\n"
                          "        mode: cite\n"
                          "    body: \"Rule {{ref:g1}} {{ref:w1}}.\"\n"
                          "  - id: c2\n"
                          "    kind: prose\n"
                          "    citations:\n"
                          "      - id: p1\n"
                          "        source_id: priv-local\n"
                          "        mode: cite\n"
                          "      - id: pw1\n"
                          "        source_id: priv-web\n"
                          "        mode: cite\n"
                          "    body: \"Private {{ref:p1}} {{ref:pw1}}.\"\n"))

        (let [human-redacted (cli/run-cli ["pairs" "--project" proj "--format" "human"])
              human-redacted-2 (cli/run-cli ["pairs" "--project" proj "--format" "human"])
              human-shown (cli/run-cli ["pairs" "--project" proj "--format" "human" "--show-private"])
              json-res (cli/run-cli ["pairs" "--project" proj "--format" "json"])
              lines (string/split-lines (:out human-redacted))]
          (is (= 0 (:exit human-redacted)) (:err human-redacted))
          (is (= (:out human-redacted) (:out human-redacted-2)))
          (is (= "pairs: 4 claim-source pair(s)" (first lines)))
          ;; Header + separator + 4 data rows = 7 total lines.
          (is (= 7 (count lines)))
          (is (re-find #"^claim_id\s+source_id\s+mode\s+target\s+quote$" (nth lines 1)))
          (is (re-find #"^-+\s+-+\s+-+\s+-+\s+-+$" (nth lines 2)))
          ;; Public rows: surrogate-safe truncation (59 'a's + "...", never half a surrogate) and presentation_url.
          (is (string/includes? (nth lines 3) "c1"))
          (is (string/includes? (nth lines 3) "guide"))
          (is (string/includes? (nth lines 3) "transclude"))
          (is (string/includes? (nth lines 3) "docs/guide.md"))
          (is (string/includes? (nth lines 3) (str (apply str (repeat 59 "a")) "...")))
          (is (not (some #(Character/isHighSurrogate ^char %) (nth lines 3))))
          (is (string/includes? (nth lines 4) "https://example.org/spec"))
          (is (string/includes? (nth lines 4) "Line one Line two"))
          ;; Private rows redacted by default.
          (is (not (string/includes? (:out human-redacted) "/secret/internal-notes.md")))
          (is (not (string/includes? (:out human-redacted) "Top secret verbatim quote")))
          (is (not (string/includes? (:out human-redacted) "https://private.internal/confidential")))
          (is (string/includes? (nth lines 5) "[redacted-local-file]"))
          (is (string/includes? (nth lines 5) "[redacted-excerpt]"))
          (is (string/includes? (nth lines 6) "[redacted-local-file]"))
          ;; --show-private reveals private target and quote.
          (is (= 0 (:exit human-shown)))
          (is (string/includes? (:out human-shown) "/secret/internal-notes.md"))
          (is (string/includes? (:out human-shown) "Top secret verbatim quote"))
          (is (string/includes? (:out human-shown) "https://private.internal/confidential"))
          ;; JSON format stays unchanged and valid.
          (is (= 0 (:exit json-res)))
          (let [parsed (json/parse-string (:out json-res) true)]
            (is (= 4 (count (:pairs parsed))))
            (is (not (string/includes? (:out json-res) "/secret/internal-notes.md"))))))
      (finally
        (delete-tree! empty-proj)
        (delete-tree! proj)))))

(deftest cli-removed-flags-and-consolidated-commands-test
  (testing "removed flags and top-level capture command fail closed with exit 2"
    (doseq [[argv expected-code]
            [[["verify" "--no-drift"] "cli/invalid-args"]
             [["snapshot" "capture" "https://example.org/a" "--out-dir" "/tmp/x"] "cli/invalid-args"]
             [["pin" "--url" "https://example.org/a" "--out-dir" "/tmp/x"] "cli/invalid-args"]
             [["pin" "--file" "a.json" "--scope-pointer" "/a"] "cli/invalid-args"]
             [["capture" "https://example.org/a" "--out" "/tmp/x"] "cli/unknown-subcommand"]]]
      (let [res (cli/run-cli argv)]
        (is (= 2 (:exit res)) (pr-str argv))
        (is (string/includes? (:err res) (str "error [" expected-code "]")) (pr-str argv)))))

  (testing "snapshot capture --help documents --out and omits removed flags"
    (let [cap-help (cli/run-cli ["snapshot" "capture" "--help"])]
      (is (= 0 (:exit cap-help)))
      (is (string/includes? (:out cap-help) "--out"))
      (is (not (string/includes? (:out cap-help) "--out-dir")))))

  (testing "pin --json-pointer resolves json_pointer container cleanly"
    (let [dir (temp-dir "citena-pin-json-ptr-")]
      (try
        (let [json-file (write-file! dir "data.json" "{\"service\":{\"limit\":\"200k\",\"b\":1,\"a\":2}}\n")
              res (cli/run-cli ["pin"
                                "--file" json-file
                                "--source-id" "svc"
                                "--json-pointer" "/service/limit"
                                "--exact" "200k"
                                "--match-mode" "rendered_text"
                                "--format" "json"])
              parsed (json/parse-string (:out res) true)]
          (is (= 0 (:exit res)) (:err res))
          (is (= {:kind "json_pointer" :pointer "/service/limit"}
                 (get-in parsed [:citation :container])))
          (is (= "fresh" (get-in parsed [:resolved :verified_status]))))
        (finally
          (delete-tree! dir))))))

(deftest standard-citena-directory-convention-test
  (let [repo (temp-dir "citena-dir-conv-repo-")
        empty-repo (temp-dir "citena-dir-conv-empty-")
        srcs (temp-dir "citena-dir-conv-srcs-")
        orig-md "# Guide\n\nStandard directory rule.\n"
        container {:kind :heading_section :heading_path ["guide"]}
        span {:exact "Standard directory rule." :match_mode :raw_markdown}
        hashes (:hashes (:value (anchor/resolve-anchor orig-md {:container container :span span})))
        sources-yaml (str "schema_version: 1\n"
                          "sources:\n"
                          "  guide:\n"
                          "    witness:\n"
                          "      kind: git_file\n"
                          "      repo: https://example.org/org/repo.git\n"
                          "      rev: 0123456789abcdef\n"
                          "      path: guide.md\n"
                          "    container:\n"
                          "      kind: heading_section\n"
                          "      heading_path:\n"
                          "        - guide\n"
                          "    span:\n"
                          "      exact: Standard directory rule.\n"
                          "      match_mode: raw_markdown\n"
                          "    hashes:\n"
                          "      file_sha256: " (:file_sha256 hashes) "\n"
                          "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                          "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                          "      quote_sha256: " (:quote_sha256 hashes) "\n")
        doc-yaml (str "schema_version: 1\n"
                      "id: demo\n"
                      "nodes:\n"
                      "  - id: r1\n"
                      "    kind: prose\n"
                      "    verification_status: verified\n"
                      "    citations:\n"
                      "      - id: g1\n"
                      "        source_id: guide\n"
                      "        mode: cite\n"
                      "    body: \"Rule: {{ref:g1}}.\"\n")]
    (try
      (write-file! repo "citena/sources.yaml" sources-yaml)
      (write-file! repo "citena/document.yaml" doc-yaml)
      (write-file! srcs "guide.md" orig-md)

      (testing "omitted --project auto-discovers ./citena/ in CLI"
        (binding [cli/*working-dir* repo]
          (let [res (cli/run-cli ["verify" "--source" (str "guide=" srcs) "--format" "json"])
                parsed (json/parse-string (:out res) true)]
            (is (= 0 (:exit res)) (:err res))
            (is (= 0 (:exit_code parsed))))))

      (testing "explicit --project DIR overrides default discovery"
        (binding [cli/*working-dir* empty-repo]
          (let [res (cli/run-cli ["verify" "--project" (str repo "/citena") "--source" (str "guide=" srcs) "--format" "json"])
                parsed (json/parse-string (:out res) true)]
            (is (= 0 (:exit res)) (:err res))
            (is (= 0 (:exit_code parsed))))))

      (testing "omitted --project reports structured error when neither ./citena/ nor . contains manifests"
        (binding [cli/*working-dir* empty-repo]
          (let [res (cli/run-cli ["verify" "--format" "json"])
                parsed (json/parse-string (:out res) true)]
            (is (= 2 (:exit res)))
            (is (= false (:ok parsed)))
            (is (= "fs/project-not-found" (get-in parsed [:errors 0 :code]))))))

      (testing "citena.shell.fs/load-project-dir loads ./citena/ and verifies via citena.api/verify in two calls"
        (let [loaded-res (fs/load-project-dir nil {:base-dir repo :source [(str "guide=" srcs)]})]
          (is (result/ok? loaded-res) (pr-str loaded-res))
          (let [{:keys [project source-store project-dir]} (:value loaded-res)
                verify-res (api/verify project {:source-store source-store})]
            (is (string/ends-with? project-dir "/citena"))
            (is (result/ok? verify-res) (pr-str verify-res))
            (is (= 0 (:exit_code (:value verify-res)))))))
      (finally
        (delete-tree! repo)
        (delete-tree! empty-repo)
        (delete-tree! srcs)))))

(deftest snapshot-store-auto-mounting-and-containment-test
  (let [repo (temp-dir "citena-snap-mount-repo-")
        outside (temp-dir "citena-snap-mount-outside-")
        override-dir (temp-dir "citena-snap-mount-override-")
        orig-md "# Spec\n\nAuto-mounted snapshot rule.\n"
        override-md "# Spec\n\nOverridden rule.\n"
        container {:kind :heading_section :heading_path ["spec"]}
        span {:exact "Auto-mounted snapshot rule." :match_mode :raw_markdown}
        hashes (:hashes (:value (anchor/resolve-anchor orig-md {:container container :span span})))
        sources-yaml (str "schema_version: 1\n"
                          "sources:\n"
                          "  spec-doc:\n"
                          "    path: spec.md\n"
                          "    snapshot:\n"
                          "      sha256: " (:file_sha256 hashes) "\n"
                          "      mode: verbatim\n"
                          "    witness:\n"
                          "      kind: web_doc\n"
                          "      url: https://example.org/spec\n"
                          "    container:\n"
                          "      kind: heading_section\n"
                          "      heading_path:\n"
                          "        - spec\n"
                          "    span:\n"
                          "      exact: Auto-mounted snapshot rule.\n"
                          "      match_mode: raw_markdown\n"
                          "    hashes:\n"
                          "      file_sha256: " (:file_sha256 hashes) "\n"
                          "      container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                          "      container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                          "      quote_sha256: " (:quote_sha256 hashes) "\n")
        doc-yaml (str "schema_version: 1\n"
                      "id: demo\n"
                      "nodes:\n"
                      "  - id: r1\n"
                      "    kind: prose\n"
                      "    verification_status: verified\n"
                      "    citations:\n"
                      "      - id: s1\n"
                      "        source_id: spec-doc\n"
                      "        mode: cite\n"
                      "    body: \"Spec: {{ref:s1}}.\"\n")]
    (try
      (write-file! repo "citena/sources.yaml" sources-yaml)
      (write-file! repo "citena/document.yaml" doc-yaml)
      (write-file! repo "citena/snapshots/spec-doc/spec.md" orig-md)
      (write-file! outside "secret.md" "TOP SECRET\n")
      (write-file! override-dir "spec.md" override-md)

      (testing "verifies citena/snapshots/ offline with zero --project or --source flags"
        (binding [cli/*working-dir* repo]
          (let [v-res (cli/run-cli ["verify" "--format" "json"])
                v-json (json/parse-string (:out v-res) true)
                d-res (cli/run-cli ["drift" "--format" "json"])
                d-json (json/parse-string (:out d-res) true)]
            (is (= 0 (:exit v-res)) (:err v-res))
            (is (= 0 (:exit_code v-json)))
            (is (= "fresh" (get-in v-json [:drift :results 0 :status])))
            (is (= 0 (:exit d-res)) (:err d-res))
            (is (= "fresh" (get-in d-json [:results 0 :status]))))))

      (testing "explicit --source mount takes precedence over auto-mounted citena/snapshots/"
        (binding [cli/*working-dir* repo]
          (let [d-res (cli/run-cli ["drift" "--source" (str "spec-doc=" override-dir) "--format" "json"])
                d-json (json/parse-string (:out d-res) true)]
            (is (= 1 (:exit d-res)))
            (is (= "quote_drift" (get-in d-json [:results 0 :status]))))))

      (testing "snapshot store rejects .. traversal, absolute paths, and escaping symlinks"
        (Files/createSymbolicLink
         (Path/of repo (into-array String ["citena" "snapshots" "escape-link.md"]))
         (Path/of outside (into-array String ["secret.md"]))
         (into-array FileAttribute []))
        (let [snap-store (:source-store (:value (sources/open-snapshot-store (str repo "/citena"))))]
          (doseq [bad-path ["../sources.yaml" "/etc/passwd" "escape-link.md"]]
            (let [caught (try
                           (snap-store {:source-id "spec-doc"
                                        :path "spec.md"
                                        :overlay {:snapshot {:path bad-path :sha256 (:file_sha256 hashes)}}})
                           nil
                           (catch clojure.lang.ExceptionInfo ex
                             (:citena/containment-error (ex-data ex))))]
              (is (some? caught) (str "Expected containment error for " bad-path))))))
      (finally
        (delete-tree! repo)
        (delete-tree! outside)
        (delete-tree! override-dir)))))

(deftest snapshot-fetch-and-refresh-lifecycle-test
  (let [repo (temp-dir "citena-snap-fetch-repo-")
        scripts (temp-dir "citena-snap-fetch-scripts-")
        v1-html "<html><body><header>H-v1</header><article id=\"a\"><p>Stable rule text.</p></article></body></html>\n"
        v2-outer-html "<html><body><header>H-v2-churn</header><article id=\"a\"><p>Stable rule text.</p></article></body></html>\n"
        v3-kernel-html "<html><body><header>H-v3</header><article id=\"a\"><p>Changed rule text.</p></article></body></html>\n"
        ex-upstream (str "# Module\n"
                         "\n"
                         "## Public\n"
                         "\n"
                         "Safe option = true\n"
                         "\n"
                         "## Secret\n"
                         "\n"
                         "FAKE_PRIVATE_KEY=DO_NOT_VENDOR\n")
        ex-expected "## Public\n\nSafe option = true\n"
        html-cont {:kind :html_element :selector "article#a"}
        html-span {:exact "Stable rule text." :match_mode :rendered_text}
        html-hashes (:hashes (:value (anchor/resolve-anchor v1-html {:container html-cont :span html-span})))
        payload-file (write-file! scripts "payload.txt" v1-html)
        mock-plugin (write-exec-script!
                     scripts
                     "mock-fetch.sh"
                     (str "#!/usr/bin/env bash\n"
                          "set -euo pipefail\n"
                          "cat >/dev/null\n"
                          "b64=$(base64 < \"" payload-file "\" | tr -d '\\n')\n"
                          "printf '{\"payload_base64\":\"%s\",\"format\":\"html\",\"suggested_rel_path\":\"page.html\",\"witness\":{\"kind\":\"web_doc\",\"url\":\"https://example.org/page\"}}\\n' \"$b64\"\n"))
        sources-yaml (str "schema_version: 1\n"
                          "sources:\n"
                          "  web-page:\n"
                          "    path: page.html\n"
                          "    profile: volatile-web\n"
                          "    snapshot:\n"
                          "      sha256: " (:file_sha256 html-hashes) "\n"
                          "      mode: verbatim\n"
                          "    witness:\n"
                          "      kind: web_doc\n"
                          "      url: https://example.org/page\n"
                          "    container:\n"
                          "      kind: html_element\n"
                          "      selector: article#a\n"
                          "    span:\n"
                          "      exact: Stable rule text.\n"
                          "      match_mode: rendered_text\n"
                          "    hashes:\n"
                          "      file_sha256: " (:file_sha256 html-hashes) "\n"
                          "      container_exact_sha256: " (:container_exact_sha256 html-hashes) "\n"
                          "      container_norm_sha256: " (:container_norm_sha256 html-hashes) "\n"
                          "      quote_sha256: " (:quote_sha256 html-hashes) "\n"
                          "  ex-doc:\n"
                          "    path: mod.md\n"
                          "    snapshot:\n"
                          "      sha256: " (hash/sha256-string ex-expected) "\n"
                          "      mode: excerpt\n"
                          "      excerpt:\n"
                          "        lines: [3, 5]\n"
                          "    witness:\n"
                          "      kind: web_doc\n"
                          "      url: https://example.org/mod.md\n")
        citations-yaml (str "schema_version: 1\n"
                            "citations:\n"
                            "  - source_id: web-page\n"
                            "    mode: cite\n")]
    (try
      (write-file! repo "citena/sources.yaml" sources-yaml)
      (write-file! repo "citena/citations.yaml" citations-yaml)

      (testing "snapshot fetch rejects unallowlisted capture plugin"
        (binding [cli/*working-dir* repo]
          (let [res (cli/run-cli ["snapshot" "fetch" "--source-id" "web-page" "--format" "json"])
                parsed (json/parse-string (:out res) true)]
            (is (= 2 (:exit res)))
            (is (= false (:ok parsed))))))

      (testing "snapshot fetch acquires verbatim snapshot atomically into citena/snapshots/"
        (binding [cli/*working-dir* repo]
          (let [res (cli/run-cli ["snapshot" "fetch"
                                  "--source-id" "web-page"
                                  "--capture-cmd" (str "web_doc=" mock-plugin)
                                  "--format" "json"])
                parsed (json/parse-string (:out res) true)
                written-file (io/file repo "citena/snapshots/web-page/page.html")]
            (is (= 0 (:exit res)) (:err res))
            (is (= "written" (:action parsed)))
            (is (= "verbatim" (:mode parsed)))
            (is (= (:file_sha256 html-hashes) (:sha256 parsed)))
            (is (.exists written-file))
            (is (= v1-html (slurp written-file :encoding "UTF-8"))))))

      (testing "snapshot fetch slices mode: excerpt and excludes sensitive lines"
        (spit payload-file ex-upstream :encoding "UTF-8")
        (binding [cli/*working-dir* repo]
          (let [res (cli/run-cli ["snapshot" "fetch"
                                  "--source-id" "ex-doc"
                                  "--capture-cmd" (str "web_doc=" mock-plugin)
                                  "--format" "json"])
                parsed (json/parse-string (:out res) true)
                written-file (io/file repo "citena/snapshots/ex-doc/mod.md")]
            (is (= 0 (:exit res)) (:err res))
            (is (= "excerpt" (:mode parsed)))
            (is (= (hash/sha256-string ex-expected) (:sha256 parsed)))
            (is (= (hash/sha256-string ex-upstream) (:upstream_sha256 parsed)))
            (is (= ex-expected (slurp written-file :encoding "UTF-8")))
            (is (not (string/includes? (slurp written-file :encoding "UTF-8") "FAKE_PRIVATE_KEY"))))))

      (testing "snapshot refresh skips outer_churn_only unless --force, and writes atomically on kernel_changed"
        (spit payload-file v2-outer-html :encoding "UTF-8")
        (binding [cli/*working-dir* repo]
          (let [skip-res (cli/run-cli ["snapshot" "refresh"
                                       "--source-id" "web-page"
                                       "--capture-cmd" (str "web_doc=" mock-plugin)
                                       "--format" "json"])
                skip-json (json/parse-string (:out skip-res) true)
                snap-file (io/file repo "citena/snapshots/web-page/page.html")]
            (is (= 0 (:exit skip-res)) (str (:err skip-res) "\n" (:out skip-res)))
            (is (= "outer_churn_only" (get-in skip-json [:results 0 :verdict])))
            (is (= "skipped" (get-in skip-json [:results 0 :action])))
            (is (= 1 (get-in skip-json [:summary :skipped])))
            ;; Disk content stayed v1-html.
            (is (= v1-html (slurp snap-file :encoding "UTF-8"))))

          ;; Now simulate kernel change -> writes atomically.
          (spit payload-file v3-kernel-html :encoding "UTF-8")
          (let [wr-res (cli/run-cli ["snapshot" "refresh"
                                     "--source-id" "web-page"
                                     "--capture-cmd" (str "web_doc=" mock-plugin)
                                     "--format" "json"])
                wr-json (json/parse-string (:out wr-res) true)
                snap-file (io/file repo "citena/snapshots/web-page/page.html")]
            (is (= 0 (:exit wr-res)) (str (:err wr-res) "\n" (:out wr-res)))
            (is (= "kernel_changed" (get-in wr-json [:results 0 :verdict])))
            (is (= "written" (get-in wr-json [:results 0 :action])))
            (is (= 1 (get-in wr-json [:summary :written])))
            (is (= v3-kernel-html (slurp snap-file :encoding "UTF-8"))))))
      (finally
        (delete-tree! repo)
        (delete-tree! scripts)))))

(deftest cli-format-yaml-uniform-support-test
  (let [proj (temp-dir "citena-yaml-fmt-proj-")
        srcs (temp-dir "citena-yaml-fmt-srcs-")
        out-yaml (temp-dir "citena-yaml-fmt-out-yaml-")
        out-json (temp-dir "citena-yaml-fmt-out-json-")
        md "# Guide\n\nPrimary rule text stays intact here.\n"
        cand-file (write-file! srcs "cand.md" md)
        schema-in (write-file! proj "consumer.schema.json"
                               (json/generate-string
                                {"$schema" "https://json-schema.org/draft/2020-12/schema"
                                 "type" "object"
                                 "properties" {"citation" {"$ref" "urn:citena:schema:defs#/$defs/citena.Citation"}}
                                 "required" ["citation"]
                                 "additionalProperties" false}))
        schema-out-yaml (str (io/file out-yaml "bundled.schema.json"))
        schema-out-json (str (io/file out-json "bundled.schema.json"))
        resolved (:value (anchor/resolve-anchor md {:container {:kind :heading_section
                                                                :heading_path ["guide"]}
                                                    :span {:exact "Primary rule text"
                                                           :match_mode :raw_markdown}}))
        hashes (:hashes resolved)]
    (try
      (write-file! srcs "guide.md" md)
      (write-file! proj "sources.yaml"
                   (str "schema_version: 1\n"
                        "sources:\n"
                        "  guide:\n"
                        "    witness:\n"
                        "      witness_id: w-guide\n"
                        "      kind: git_file\n"
                        "      repo: https://example.org/org/repo.git\n"
                        "      rev: deadbeef\n"
                        "      path: guide.md\n"))
      (write-file! proj "document.yaml"
                   (str "schema_version: 1\n"
                        "id: yaml-fmt-doc\n"
                        "nodes:\n"
                        "  - id: r1\n"
                        "    kind: prose\n"
                        "    body: Keep pure logic pure.\n"
                        "    citations:\n"
                        "      - source_id: guide\n"
                        "        mode: cite\n"
                        "        container:\n"
                        "          kind: heading_section\n"
                        "          heading_path: [guide]\n"
                        "        span:\n"
                        "          exact: Primary rule text\n"
                        "          match_mode: raw_markdown\n"
                        "        hashes:\n"
                        "          file_sha256: " (:file_sha256 hashes) "\n"
                        "          container_exact_sha256: " (:container_exact_sha256 hashes) "\n"
                        "          container_norm_sha256: " (:container_norm_sha256 hashes) "\n"
                        "          quote_sha256: " (:quote_sha256 hashes) "\n"))
      (doseq [[label argv]
              [["verify" ["verify" "--project" proj "--source" (str "guide=" srcs)]]
               ["drift" ["drift" "--project" proj "--source" (str "guide=" srcs)]]
               ["recover" ["recover" "--project" proj "--source" (str "guide=" srcs)]]
               ["synth --check" ["synth" "--project" proj "--source" (str "guide=" srcs) "--check"]]
               ["pairs" ["pairs" "--project" proj "--source" (str "guide=" srcs)]]
               ["provenance report" ["provenance" "--project" proj "--query" "report"]]
               ["provenance clusters" ["provenance" "--project" proj "--query" "clusters"]]
               ["provenance frontier" ["provenance" "--project" proj "--query" "frontier"]]
               ["provenance blast-radius" ["provenance" "--project" proj "--query" "blast-radius" "--target" "guide"]]
               ["route" ["route" "https://github.com/org/repo/blob/main/README.md"]]
               ["snapshot check" ["snapshot" "check" "--project" proj "--source" (str "guide=" srcs)
                                  "--source-id" "guide" "--candidate" cand-file]]]]
        (let [yaml-res (cli/run-cli (conj argv "--format" "yaml"))
              json-res (cli/run-cli (conj argv "--format" "json"))
              parsed-yaml (yaml/parse-string (:out yaml-res))
              parsed-json (json/parse-string (:out json-res))]
          (is (= 0 (:exit yaml-res)) (str label " yaml failed: " (:err yaml-res)))
          (is (= 0 (:exit json-res)) (str label " json failed: " (:err json-res)))
          (is (result/ok? parsed-yaml) (str label " invalid YAML: " (pr-str parsed-yaml)))
          (is (= parsed-json (:value parsed-yaml)) (str label " YAML/JSON data mismatch"))))
      (doseq [[label yaml-argv json-argv]
              [["build"
                ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out-yaml]
                ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out-json]]
               ["build --check"
                ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out-yaml "--check"]
                ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out-json "--check"]]
               ["schema bundle"
                ["schema" "bundle" "--input" schema-in "--out" schema-out-yaml]
                ["schema" "bundle" "--input" schema-in "--out" schema-out-json]]
               ["schema bundle --check"
                ["schema" "bundle" "--input" schema-in "--out" schema-out-yaml "--check"]
                ["schema" "bundle" "--input" schema-in "--out" schema-out-json "--check"]]]]
        (let [yaml-res (cli/run-cli (conj yaml-argv "--format" "yaml"))
              json-res (cli/run-cli (conj json-argv "--format" "json"))
              parsed-yaml (yaml/parse-string (:out yaml-res))
              parsed-json (json/parse-string (:out json-res))]
          (is (= 0 (:exit yaml-res)) (str label " yaml failed: " (:err yaml-res)))
          (is (= 0 (:exit json-res)) (str label " json failed: " (:err json-res)))
          (is (result/ok? parsed-yaml) (str label " invalid YAML: " (pr-str parsed-yaml)))
          (is (= (dissoc parsed-json "out-dir")
                 (dissoc (:value parsed-yaml) "out-dir"))
              (str label " YAML/JSON data mismatch"))))
      (is (.exists (io/file out-yaml "provenance.yaml")))
      (is (not (.exists (io/file out-yaml "provenance.json"))))
      (finally
        (delete-tree! proj)
        (delete-tree! srcs)
        (delete-tree! out-yaml)
        (delete-tree! out-json)))))

(deftest cli-snapshot-watch-inventory-and-quoted-command-specs-test
  (testing "CLI verify scans watch.yaml gaps against citena/snapshots/ via fs/load-project-dir"
    (let [proj (temp-dir "citena-cli-snap-watch-")
          snap-content "# Snap\n\nBody.\n"
          snap-sha (hash/sha256-string snap-content)]
      (try
        (write-file! proj "snapshots/web-doc/docs/new.md" snap-content)
        (write-file! proj "sources.yaml"
                     (str "schema_version: 1\n"
                          "sources:\n"
                          "  web-doc:\n"
                          "    witness:\n"
                          "      witness_id: w-web\n"
                          "      kind: web_doc\n"
                          "      url: https://example.org/docs\n"
                          "    snapshot:\n"
                          "      path: web-doc/docs/new.md\n"
                          "      sha256: " snap-sha "\n"))
        (write-file! proj "citations.yaml"
                     "schema_version: 1\ncitations:\n  - source_id: web-doc\n    mode: cite\n")
        (write-file! proj "watch.yaml"
                     "schema_version: 1\nwatch:\n  - source_id: web-doc\n    patterns:\n      - 'docs/**/*.md'\n")
        (let [strict-res (cli/run-cli ["verify" "--project" proj "--graph-only" "--format" "json"])
              non-strict-res (cli/run-cli ["verify" "--project" proj "--graph-only" "--no-strict" "--format" "json"])
              parsed (json/parse-string (:out non-strict-res) true)]
          (is (= 1 (:exit strict-res)))
          (is (= 0 (:exit non-strict-res)))
          (is (= 1 (get-in parsed [:drift :summary :watch_gaps]))))
        (finally
          (delete-tree! proj)))))

  (testing "CLI worker and capture command specs support quoted paths with spaces and reject unclosed quotes"
    (let [pw-ok (parser-worker/parse-cli-worker-spec
                 "markdown=\"/opt/my tools/worker\" --flag 'arg with spaces' plain\\ arg")
          cap-ok (capture-cmd/parse-cli-capture-cmd-spec
                  "web=\"/opt/my tools/fetch\" --header \"Accept: text/html\"")
          pw-bad (parser-worker/parse-cli-worker-spec
                  "markdown=\"/unterminated/path")]
      (is (result/ok? pw-ok))
      (is (= [:markdown ["/opt/my tools/worker" "--flag" "arg with spaces" "plain arg"]]
             (:value pw-ok)))
      (is (result/ok? cap-ok))
      (is (= ["web" ["/opt/my tools/fetch" "--header" "Accept: text/html"]]
             (:value cap-ok)))
      (is (result/err? pw-bad))
      (is (= :parser/invalid-command (-> pw-bad :errors first :code)))))

  (testing "fs/read-json-file uses strict single-value JSON parsing"
    (let [dir (temp-dir "citena-strict-json-")]
      (try
        (let [bad-file (write-file! dir "trailing.json" "{\"a\": 1} {\"b\": 2}\n")
              res (fs/read-json-file bad-file)]
          (is (result/err? res))
          (is (= :fs/json-parse-error (-> res :errors first :code))))
        (finally
          (delete-tree! dir))))))
