(ns citena.parser-worker-test
  (:require
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.shell.parser-worker :as parser-worker]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.nio.charset StandardCharsets)))

(defn- rust-worker-bin
  []
  (let [env-bin (System/getenv "CITENA_RUST_PARSER_WORKER")
        local-bin "tools/pulldown-cmark-parity/target/release/verify-pulldown-cmark-parity"]
    (cond
      (and env-bin (not (string/blank? env-bin))) env-bin
      (bfs/exists? local-bin) (str (bfs/absolutize local-bin))
      :else nil)))

(defn- fixture-uses-crlf?
  [dir]
  (let [case-file (bfs/path dir "case.yaml")]
    (and (bfs/exists? case-file)
         (boolean (re-find #"(?m)^\s*line_endings\s*:\s*['\"]?crlf['\"]?\s*(?:#.*)?$"
                           (slurp (str case-file) :encoding "UTF-8"))))))

(defn- materialize-line-endings
  [^String s crlf?]
  (if crlf?
    (-> s
        (string/replace "\r\n" "\n")
        (string/replace "\r" "\n")
        (string/replace "\n" "\r\n"))
    s))

(defn- container-fingerprint
  [c]
  {:kind (:kind c)
   :heading-path (:heading-path c)
   :index (:index c)
   :lang (:lang c)
   :byte-start (:byte-start c)
   :byte-end (:byte-end c)
   :exact-sha256 (hash/sha256-bytes (:raw-bytes c))
   :norm-sha256 (hash/container-norm-sha256 (:kind c) (:text c))
   :rendered-text (:rendered-text c)
   :normalization-mode (:normalization-mode c)})

(deftest rust-pulldown-cmark-ndjson-fixture-parity-and-reuse-test
  (let [bin (rust-worker-bin)]
    (is (some? bin)
        "Rust pulldown-cmark NDJSON worker binary must be available via CITENA_RUST_PARSER_WORKER or local release build")
    (when bin
      (let [w-res (parser-worker/start-worker :markdown [bin "--serve-ndjson"] {:eager? true})
            _ (is (result/ok? w-res) (pr-str w-res))
            jvm-md (:markdown (parser/default-parsers))]
        (with-open [rust-md (:value w-res)]
          (let [md-dirs (->> (bfs/list-dir "spec/fixtures/markdown")
                             (filter bfs/directory?)
                             (sort-by str))]
            (is (pos? (count md-dirs)))
            (testing "100% byte-identical Markdown fixture parity against commonmark-java"
              (doseq [dir md-dirs]
                (let [raw-src (slurp (str (bfs/path dir "source.md")) :encoding "UTF-8")
                      src (materialize-line-endings raw-src (fixture-uses-crlf? dir))
                      raw-bytes (.getBytes ^String src StandardCharsets/UTF_8)
                      jvm-list (parser/list-containers jvm-md raw-bytes {})
                      rust-list (parser/list-containers rust-md raw-bytes {})
                      jvm-plain (parser/render-plain-text jvm-md raw-bytes nil {})
                      rust-plain (parser/render-plain-text rust-md raw-bytes nil {})]
                  (is (result/ok? jvm-list) (str dir))
                  (is (result/ok? rust-list) (str dir))
                  (is (= (mapv container-fingerprint (:value jvm-list))
                         (mapv container-fingerprint (:value rust-list)))
                      (str "Container mismatch in " dir))
                  (is (= jvm-plain rust-plain)
                      (str "Plain-text mismatch in " dir))
                  (when-let [first-c (first (:value jvm-list))]
                    (let [sel (:address first-c)
                          jvm-ex (parser/extract-container jvm-md raw-bytes sel {})
                          rust-ex (parser/extract-container rust-md raw-bytes sel {})]
                      (is (result/ok? jvm-ex))
                      (is (result/ok? rust-ex))
                      (is (= (container-fingerprint (:value jvm-ex))
                             (container-fingerprint (:value rust-ex)))
                          (str "extract-container mismatch in " dir))))))))

          (testing "end-to-end api/pin and api/verify produce identical digests and drift status"
            (let [doc "# Guide\n\nAlpha **beta** gamma.\n"
                  spec {:source_id "guide"
                        :container {:kind :paragraph :heading_path ["guide"] :index 0}
                        :span {:exact "Alpha beta gamma." :match_mode :rendered_text}}
                  jvm-pin (api/pin doc spec)
                  rust-pin (api/pin doc spec {:parsers {:markdown rust-md}})]
              (is (result/ok? jvm-pin))
              (is (result/ok? rust-pin))
              (is (= (:citation (:value jvm-pin)) (:citation (:value rust-pin))))
              (let [proj {:sources {:schema_version 1
                                    :sources {"guide" {:witness {:witness_id "w-g" :kind :local_file :path "guide.md"}
                                                       :path "guide.md"}}}
                          :citations {:schema_version 1
                                      :verification_status :verified
                                      :citations [(:citation (:value rust-pin))]}}
                    updated (str doc "\nOuter appendix.\n")
                    jvm-v (api/verify proj {:source-store {"guide" {"guide.md" updated}}})
                    rust-v (api/verify proj {:source-store {"guide" {"guide.md" updated}}
                                             :parsers {:markdown rust-md}})]
                (is (result/ok? jvm-v))
                (is (result/ok? rust-v))
                (is (= (get-in jvm-v [:value :drift :results 0 :status])
                       (get-in rust-v [:value :drift :results 0 :status])
                       :ambient-update)))))

          (testing "60+ sequential documents execute on a single persistent worker with zero respawns"
            (let [before-spawns (:spawns (parser-worker/worker-stats rust-md))]
              (is (= 1 before-spawns))
              (doseq [i (range 60)]
                (let [doc (str "# Doc " i "\n\nParagraph number " i ".\n")
                      res (parser/list-containers rust-md (.getBytes doc StandardCharsets/UTF_8) {})]
                  (is (result/ok? res))
                  (is (= 2 (count (:value res))))))
              (let [after-stats (parser-worker/worker-stats rust-md)]
                (is (= 1 (:spawns after-stats)))
                (is (true? (:alive? after-stats))))))

          (testing "malformed UTF-8 and max_file_bytes fail closed on Rust worker"
            (let [bad-utf8 (parser/list-containers rust-md (byte-array [(unchecked-byte 0xff)]) {})
                  too-big (parser/list-containers rust-md (.getBytes "# Big\n" StandardCharsets/UTF_8)
                                                  {:max-file-bytes 2})]
              (is (result/err? bad-utf8))
              (is (= :markdown/invalid-utf8 (get-in bad-utf8 [:errors 0 :code])))
              (is (result/err? too-big))
              (is (= :markdown/file-too-large (get-in too-big [:errors 0 :code]))))))

        ;; After with-open closes the worker, process is terminated cleanly
        (let [closed-stats (parser-worker/worker-stats (:value w-res))]
          (is (true? (:closed? closed-stats)))
          (is (false? (:alive? closed-stats))))))))

(deftest worker-security-isolation-and-failure-modes-test
  (testing "project manifests cannot declare parser worker commands (fail closed with :parser/untrusted-command)"
    (let [r1 (defaults/validate-override {:parser_worker {:cmd ["/bin/echo"]}})
          r2 (defaults/validate-override {:parser_workers {:markdown ["/bin/echo"]}})
          r3 (api/load-project {:defaults {"parser_worker" {"argv" ["/bin/echo"]}}})]
      (is (result/err? r1))
      (is (= :parser/untrusted-command (get-in r1 [:errors 0 :code])))
      (is (result/err? r2))
      (is (= :parser/untrusted-command (get-in r2 [:errors 0 :code])))
      (is (result/err? r3))
      (is (= :parser/untrusted-command (get-in r3 [:errors 0 :code])))))

  (testing "CLI --parser-worker parsing and XDG user config loading"
    (let [parsed (parser-worker/parse-cli-worker-spec "markdown=/usr/bin/worker --serve-ndjson")]
      (is (result/ok? parsed))
      (is (= [:markdown ["/usr/bin/worker" "--serve-ndjson"]] (:value parsed))))
    (is (result/err? (parser-worker/parse-cli-worker-spec "missing-equals")))
    (let [tmp-dir (bfs/create-temp-dir {:prefix "citena-xdg-"})
          cfg-file (bfs/path tmp-dir "config.yaml")]
      (try
        (spit (str cfg-file) "parser_workers:\n  markdown:\n    - /nix/store/fake/bin/worker\n    - --serve-ndjson\n")
        (is (= {:markdown ["/nix/store/fake/bin/worker" "--serve-ndjson"]}
               (parser-worker/load-user-parser-workers (str cfg-file))))
        (finally
          (bfs/delete-tree tmp-dir)))))

  (testing "non-allowlisted environment variables are scrubbed from worker subprocesses"
    (let [script "read line; echo '{\"protocol_version\":1,\"id\":1,\"ok\":true,\"formats\":[\"markdown\"]}'; read line; printf '{\"protocol_version\":1,\"id\":2,\"ok\":true,\"rendered_text\":\"%s\"}\\n' \"${CITENA_SECRET_TOKEN:-SCRUBBED}\""
          w-res (parser-worker/start-worker :markdown ["/bin/sh" "-c" script]
                                            {:env-map {"PATH" (or (System/getenv "PATH") "/usr/bin:/bin")
                                                       "CITENA_SECRET_TOKEN" "TOP-SECRET"}})]
      (is (result/ok? w-res))
      (with-open [w (:value w-res)]
        (let [res (parser/render-plain-text w (.getBytes "hi" StandardCharsets/UTF_8) nil {})]
          (is (result/ok? res))
          (is (= "SCRUBBED" (:value res)))))))

  (testing "worker crash / unexpected EOF fails closed cleanly"
    (let [w-res (parser-worker/start-worker :markdown ["/bin/sh" "-c" "exit 1"])]
      (is (result/ok? w-res))
      (with-open [w (:value w-res)]
        (let [res (parser/list-containers w (.getBytes "# hi\n" StandardCharsets/UTF_8) {})]
          (is (result/err? res))
          (is (= :parser/worker-failed (get-in res [:errors 0 :code])))))))

  (testing "worker request timeout tears down child process and fails closed"
    (let [w-res (parser-worker/start-worker :markdown ["/bin/sh" "-c" "sleep 30"]
                                            {:timeout-ms 150})]
      (is (result/ok? w-res))
      (with-open [w (:value w-res)]
        (let [res (parser/list-containers w (.getBytes "# hi\n" StandardCharsets/UTF_8) {})]
          (is (result/err? res))
          (is (= :parser/worker-timeout (get-in res [:errors 0 :code])))
          (is (false? (:alive? (parser-worker/worker-stats w))))))))

  (testing "oversized response frame fails closed with :parser/frame-too-large"
    (let [script "read line; printf '{\"protocol_version\":1,\"id\":1,\"ok\":true,\"formats\":[\"markdown\"],\"pad\":\"%0200d\"}\\n' 0"
          w-res (parser-worker/start-worker :markdown ["/bin/sh" "-c" script]
                                            {:max-frame-bytes 64})]
      (is (result/ok? w-res))
      (with-open [w (:value w-res)]
        (let [res (parser/list-containers w (.getBytes "# hi\n" StandardCharsets/UTF_8) {})]
          (is (result/err? res))
          (is (= :parser/frame-too-large (get-in res [:errors 0 :code])))
          (is (false? (:alive? (parser-worker/worker-stats w)))))))))
