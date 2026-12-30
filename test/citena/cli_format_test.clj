(ns citena.cli-format-test
  (:require
   [cheshire.core :as json]
   [citena.cli.format :as cli-fmt]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(deftest format-json-and-error-output-test
  (testing "format-json produces deterministic canonical JSON with trailing newline"
    (is (= "{\"a\":1,\"b\":2}\n"
           (cli-fmt/format-json {:b 2 :a 1}))))

  (testing "format-yaml and render-formatted produce deterministic YAML 1.2 with trailing newline"
    (is (= "a: 1\nb: 2\n"
           (cli-fmt/format-yaml {:b 2 :a 1})))
    (is (= "a: 1\nb: 2\n"
           (cli-fmt/render-formatted "yaml" {:b 2 :a 1} (constantly "human"))))
    (is (= "{\"a\":1,\"b\":2}\n"
           (cli-fmt/render-formatted "json" {:b 2 :a 1} (constantly "human"))))
    (is (= "human"
           (cli-fmt/render-formatted "human" {:b 2 :a 1} (constantly "human")))))

  (testing "format-error-code handles qualified keywords, simple keywords, strings, and nil"
    (is (= "cli/invalid-args" (cli-fmt/format-error-code :cli/invalid-args)))
    (is (= "plain" (cli-fmt/format-error-code :plain)))
    (is (= "raw" (cli-fmt/format-error-code "raw")))
    (is (= "" (cli-fmt/format-error-code nil))))

  (testing "format-error-output renders both JSON and human errors with candidate diagnostics"
    (let [errors [{:code :anchor/ambiguous-span
                   :path [:citations 0]
                   :message "Multiple matches"
                   :candidates [{:occurrence 1 :start 0 :end 3 :prefix "" :quote "foo" :suffix " bar"}
                                {:occurrence 2 :byte_start 10 :byte_end 13 :preview "foo"}]}]
          json-out (cli-fmt/format-error-output "json" errors)
          human-out (cli-fmt/format-error-output "human" errors)
          parsed (json/parse-string (:out json-out) true)]
      (is (= "" (:err json-out)))
      (is (false? (:ok parsed)))
      (is (= 1 (count (:errors parsed))))
      (is (= "" (:out human-out)))
      (is (string/includes? (:err human-out) "error [anchor/ambiguous-span] :citations.0: Multiple matches"))
      (is (string/includes? (:err human-out) "occurrence 1 [0..3]:"))
      (is (string/includes? (:err human-out) "occurrence 2 [bytes 10..13]: \"foo\"")))))

(deftest human-verify-drift-and-recover-test
  (testing "human-verify renders skipped drift, warnings, policy findings, and failures"
    (let [rendered (cli-fmt/human-verify
                    {:passed false
                     :strict true
                     :drift_skipped true
                     :drift {:summary {:watch_gaps 2}}
                     :ledgers [{:id "l1"}]
                     :unused_witnesses [{:source_id "old-src"}]
                     :policy_findings [{:severity :error
                                        :code :policy/non-public-witness
                                        :path [:sources "priv"]
                                        :message "Private witness forbidden"}]
                     :failures [:policy/non-public-witness]}
                    false)]
      (is (string/includes? rendered "verify: FAILED (strict=true)"))
      (is (string/includes? rendered "drift: skipped watch-gaps=2"))
      (is (string/includes? rendered "warnings: 1 unused witness(es): old-src"))
      (is (string/includes? rendered "policy findings: 1 (error=1 warning=0 info=0)"))
      (is (string/includes? rendered "[error] policy/non-public-witness sources.priv: Private witness forbidden"))
      (is (string/includes? rendered "failures: policy/non-public-witness"))))

  (testing "human-drift respects show-suppressed? and renders rejected alerts"
    (let [report {:summary {:total 2 :fresh 0 :ambient_update 1 :context_drift 0
                            :quote_drift 1 :unanchored 0 :failed 1 :watch_gaps 0
                            :suppressed_outer_churn 1}
                  :results [{:source_id "s1" :citation_id "c1" :status :ambient_update
                             :reason :outer_churn_suppressed :outer_churn_suppressed true}
                            {:source_id "s2" :citation_id "c2" :status :quote_drift
                             :reason :quote_mismatch :rejected_alert true}]}
          hidden (cli-fmt/human-drift report false)
          shown (cli-fmt/human-drift report true)]
      (is (string/includes? hidden "(suppressed-outer=1)"))
      (is (not (string/includes? hidden "s1 (c1)")))
      (is (string/includes? hidden "s2 (c2): quote_drift [quote_mismatch] [REJECTED-ALERT]"))
      (is (string/includes? shown "s1 (c1): ambient_update [outer_churn_suppressed]"))))

  (testing "human-recover and human-build-write"
    (is (= "recover: no drifted citations requiring recovery\n"
           (cli-fmt/human-recover {:proposals []})))
    (is (string/includes?
         (cli-fmt/human-recover {:proposals [{:source_id "s1" :citation_id "c1" :candidates [1 2]}]})
         "s1 (c1): 2 candidate(s)"))
    (is (= "build: wrote 1, unchanged 2 under /tmp/out\n"
           (cli-fmt/human-build-write {:written ["a"] :unchanged ["b" "c"] :out "/tmp/out"})))))

(deftest human-pairs-table-and-provenance-test
  (testing "format-aligned-table aligns columns and omits trailing spaces on last column"
    (let [tbl (cli-fmt/format-aligned-table ["k" "value"] [["a" "short"] ["longkey" "v"]])]
      (is (= "k        value\n-------  -----\na        short\nlongkey  v\n" tbl))))

  (testing "human-pairs redacts private witnesses by default and reveals when show-private? is true"
    (let [data {:pairs [{:claim_id "c1"
                         :source_id "priv"
                         :mode :cite
                         :witness {:kind :local_file :path "/secret/file.md"}
                         :span {:exact "Secret quote"}}]}
          redacted (cli-fmt/human-pairs data false)
          shown (cli-fmt/human-pairs data true)]
      (is (not (string/includes? redacted "/secret/file.md")))
      (is (not (string/includes? redacted "Secret quote")))
      (is (string/includes? redacted "[redacted-local-file]"))
      (is (string/includes? redacted "[redacted-excerpt]"))
      (is (string/includes? shown "/secret/file.md"))
      (is (string/includes? shown "Secret quote"))))

  (testing "format-provenance handles :report, json, yaml, and human modes"
    (is (= "report: true\n"
           (cli-fmt/format-provenance :report "human" {:report {:report true} :yaml "report: true\n"})))
    (is (= "report: true\n"
           (cli-fmt/format-provenance :report "yaml" {:report {:report true} :yaml "report: true\n"})))
    (is (= "{\"report\":true}\n"
           (cli-fmt/format-provenance :report "json" {:report {:report true} :yaml "report: true\n"})))
    (is (= "{\"a\":1}\n"
           (cli-fmt/format-provenance :frontier "json" {:a 1})))
    (is (= "a: 1\n"
           (cli-fmt/format-provenance :frontier "yaml" {:a 1})))
    (is (= "a: 1\n"
           (cli-fmt/format-provenance :frontier "human" {:a 1})))))

(deftest human-pin-capture-snapshot-and-route-test
  (testing "human-pin-inspect and human-pin-result render digests and kernels"
    (let [insp-str (cli-fmt/human-pin-inspect
                    {:mode :markdown_document
                     :snapshot_sha256 "sha256:abc"
                     :effective_policy {:outer_churn :suppress}
                     :containers [{:kind :paragraph :heading_path ["intro"] :index 0
                                   :byte_start 0 :byte_end 12 :text_preview "Hello"}]})
          pin-str (cli-fmt/human-pin-result
                   {:snapshot_sha256 "sha256:abc"
                    :inspect {:container_exact_sha256 "sha256:def"
                              :kernel_text "Hello"}}
                   "source_id: s1\n")]
      (is (string/includes? insp-str "effective_policy: outer_churn=suppress"))
      (is (string/includes? insp-str "paragraph [intro] #0 bytes=0..12"))
      (is (string/includes? pin-str "--- kernel ---\nHello\n--- citation ---\nsource_id: s1\n"))))

  (testing "human-capture-result, human-snapshot-check, and human-route"
    (let [cap-str (cli-fmt/human-capture-result
                   {:source_id "s1" :path "docs/a.md" :out_dir "/tmp/out"
                    :snapshot_sha256 "sha256:123"
                    :route {:provider "git_file" :presentation_url "https://example.org/a"}}
                   "path: docs/a.md\n")
          snap-str (cli-fmt/human-snapshot-check
                    {:verdict :outer_churn_only :should_update false
                     :raw_changed true :kernel_changed false
                     :source_id "s1" :path "docs/a.md"
                     :observed_file_sha256 "sha256:new"
                     :citations_checked 1 :affected_citation_ids []
                     :results [{:citation_id "c1" :status :ambient_update :reason :ambient_edit}]})
          route-str (cli-fmt/human-route
                     {:route_id "github-blob" :layer :shipped :provider "git_file"
                      :witness_kind :vcs_file :presentation_url "https://example.org/a"
                      :params {"owner" "org"} :target {"repo" "https://example.org/org/r.git"}})]
      (is (string/includes? cap-str "provider: git_file"))
      (is (string/includes? cap-str "--- source_entry ---"))
      (is (string/includes? snap-str "snapshot check: outer_churn_only (should_update=false"))
      (is (string/includes? route-str "route: github-blob (layer=shipped)")))))

(deftest snapshot-ancestry-formatting-determinism-test
  (testing "fast_forward and non_fast_forward transitions render deterministically in JSON, YAML, and human output"
    (doseq [status [:fast_forward :non_fast_forward]]
      (let [check-report {:schema_version 1
                          :source_id "git-guide"
                          :path "docs/guide.md"
                          :verdict :kernel_changed
                          :raw_changed true
                          :kernel_changed true
                          :should_update true
                          :outer_churn :report
                          :kernel_only false
                          :observed_file_sha256 "sha256:1111111111111111111111111111111111111111111111111111111111111111"
                          :ancestry_status status
                          :previous_rev "0123456789abcdef"
                          :observed_rev "fedcba9876543210"
                          :citations_checked 1
                          :affected_citation_ids ["cit-1"]
                          :results [{:citation_id "cit-1" :status :quote_drift :reason :quote_changed}]}
            refresh-report {:schema_version 1
                            :snapshots_dir "citena/snapshots"
                            :summary {:total 1 :written 1 :unchanged 0 :skipped 0}
                            :results [{:source_id "git-guide"
                                       :path "git-guide/docs/guide.md"
                                       :verdict :kernel_changed
                                       :action :written
                                       :sha256 "sha256:1111111111111111111111111111111111111111111111111111111111111111"
                                       :ancestry_status status
                                       :previous_rev "0123456789abcdef"
                                       :observed_rev "fedcba9876543210"}]}
            status-name (name status)
            check-human (cli-fmt/human-snapshot-check check-report)
            check-json (cli-fmt/render-formatted "json" check-report #(cli-fmt/human-snapshot-check check-report))
            check-yaml (cli-fmt/render-formatted "yaml" check-report #(cli-fmt/human-snapshot-check check-report))
            refresh-human (cli-fmt/human-snapshot-refresh refresh-report)
            refresh-json (cli-fmt/render-formatted "json" refresh-report #(cli-fmt/human-snapshot-refresh refresh-report))
            refresh-yaml (cli-fmt/render-formatted "yaml" refresh-report #(cli-fmt/human-snapshot-refresh refresh-report))]
        (is (= check-json (cli-fmt/format-json check-report)))
        (is (= check-yaml (cli-fmt/format-yaml check-report)))
        (is (string/includes? check-human (str "ancestry_status: " status-name "\n")))
        (is (string/includes? check-human "previous_rev: 0123456789abcdef\n"))
        (is (string/includes? check-human "observed_rev: fedcba9876543210\n"))
        (is (string/includes? check-json (str "\"ancestry_status\":\"" status-name "\"")))
        (is (string/includes? check-json "\"observed_rev\":\"fedcba9876543210\""))
        (is (string/includes? check-json "\"previous_rev\":\"0123456789abcdef\""))
        (is (string/includes? check-yaml (str "ancestry_status: " status-name "\n")))
        (is (string/includes? check-yaml "observed_rev: fedcba9876543210\n"))
        (is (string/includes? check-yaml "previous_rev: 0123456789abcdef\n"))
        (is (string/includes? refresh-human (str "ancestry=" status-name " rev=0123456789abcdef..fedcba9876543210")))
        (is (string/includes? refresh-json (str "\"ancestry_status\":\"" status-name "\"")))
        (is (string/includes? refresh-yaml (str "ancestry_status: " status-name "\n")))))))
