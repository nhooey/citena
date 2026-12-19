(ns citena.cli-test
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.cli :as cli]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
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
            (is (= "hello\n" (String. ^bytes (store "s" "docs/ok.md") "UTF-8")))
            (is (= "hello\n" (String. ^bytes (store "s" "docs/internal-link.md") "UTF-8")))
            (is (nil? (store "s" "docs/missing.md"))))

          (testing "rejects traversal, absolute paths, NUL bytes, and escaping symlinks"
            (doseq [bad ["../secret.txt"
                         "/etc/passwd"
                         "docs/escape-link.md"
                         "escape-dir/nonexistent.md"
                         "docs/bad\u0000name.md"]]
              (let [caught (try
                             (store "s" bad)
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
                          "      kind: git_span\n"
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

      (testing "verify fresh exits 0 and emits valid JSON"
        (let [res (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                "--as-of" "2026-01-10" "--format" "json"])
              parsed (json/parse-string (:out res))]
          (is (= 0 (:exit res)))
          (is (true? (get parsed "passed?")))))

      (testing "inconclusive ledger exits 0 normally and 1 under --strict"
        (let [non-strict (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                       "--format" "json"])
              strict (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)
                                   "--strict" "--format" "json"])]
          (is (= 0 (:exit non-strict)))
          (is (= 1 (:exit strict)))))

      (testing "context-drift exits 0 non-strict and 1 under --strict"
        (write-file! srcs "guide.md" rewrap-md)
        (let [non-strict (cli/run-cli ["drift" "--project" proj "--source" (str "guide=" srcs) "--format" "json"])
              strict (cli/run-cli ["drift" "--project" proj "--source" (str "guide=" srcs) "--strict" "--format" "json"])]
          (is (= 0 (:exit non-strict)))
          (is (= 1 (:exit strict)))))

      (testing "quote-drift exits 1 and recover proposes candidates with exit 0"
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
          (spit (io/file out "OUTPUT.md") "tampered\n")
          (let [chk-bad (cli/run-cli ["build" "--project" proj "--source" (str "guide=" srcs) "--out" out "--check"])]
            (is (= 1 (:exit chk-bad))))))

      (testing "pairs and provenance queries run cleanly"
        (is (= 0 (:exit (cli/run-cli ["pairs" "--project" proj "--format" "json"]))))
        (is (= 0 (:exit (cli/run-cli ["provenance" "--project" proj "--query" "clusters" "--format" "json"]))))
        (is (= 0 (:exit (cli/run-cli ["provenance" "--project" proj "--query" "frontier" "--format" "json"]))))
        (is (= 0 (:exit (cli/run-cli ["provenance" "--project" proj "--query" "blast-radius" "--target" "guide" "--format" "json"])))))

      (testing "schema export reproduces checked-in schemas/ byte-for-byte"
        (let [res (cli/run-cli ["schema" "export" "--out" schemas-out])]
          (is (= 0 (:exit res)))
          (doseq [f (.listFiles (io/file "schemas"))
                  :when (string/ends-with? (.getName f) ".schema.json")]
            (is (= (slurp f) (slurp (io/file schemas-out (.getName f))))
                (.getName f)))))

      (testing "corrupt synth.lock.json exits 1 while invalid usage and schema errors exit 2"
        (write-file! proj "synth.lock.json" "{not-valid-json")
        (is (= 1 (:exit (cli/run-cli ["verify" "--project" proj "--source" (str "guide=" srcs)]))))
        (.delete (io/file proj "synth.lock.json"))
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
              (is (string/includes? (slurp (io/file synth-dir "synth.lock.json"))
                                    "Locked output from argv-marker.")))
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
                              "      kind: git_span\n"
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
              (is (string/includes? (slurp (io/file synth-dir "synth.lock.json"))
                                    "Eq output eq-arg.")))
            (finally
              (delete-tree! synth-dir)))))
      (finally
        (delete-tree! dir)))))
