(ns citena.web-normalizer-benchmark-test
  "Tests for the dogfooded noisy engineering web-doc benchmark corpus
  (`spec/benchmarks/web-normalizers/`), deterministic benchmark runner
  (`tools/bench-web-normalizers.clj`), and cited `citena` observation ledger."
  (:require
   [cheshire.core :as json]
   [citena.cli :as cli]
   [citena.hash :as hash]
   [citena.ledger :as ledger]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.fs :as fs]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private bench-ns-loaded
  (delay
    (let [prev (System/getProperty "citena.bench.no-main")]
      (try
        (System/setProperty "citena.bench.no-main" "true")
        (load-file "tools/bench-web-normalizers.clj")
        (find-ns 'bench-web-normalizers)
        (finally
          (if (some? prev)
            (System/setProperty "citena.bench.no-main" prev)
            (System/clearProperty "citena.bench.no-main")))))))

(defn- bench-fn
  [sym]
  (let [v (ns-resolve @bench-ns-loaded sym)]
    (assert (some? v) (str "Missing symbol in bench-web-normalizers: " sym))
    @v))

(deftest benchmark-math-and-invariant-helpers-test
  (let [ratio-metric (bench-fn 'ratio-metric)
        percentile-nearest-rank (bench-fn 'percentile-nearest-rank)
        summarize-latencies (bench-fn 'summarize-latencies)
        check-report-invariants (bench-fn 'check-report-invariants)]
    (testing "ratio-metric handles positive and zero denominators deterministically"
      (is (= {:passed 4 :total 5 :rate 0.8} (ratio-metric 4 5)))
      (is (= {:passed 0 :total 0 :rate 0.0} (ratio-metric 0 0))))

    (testing "percentile and latency summaries compute deterministic min/median/p95/max"
      (is (= 10.0 (percentile-nearest-rank [1.0 2.0 3.0 4.0 5.0 6.0 7.0 8.0 9.0 10.0] 95)))
      (is (= {:samples 4 :min_ms 1.0 :median_ms 2.5 :p95_ms 4.0 :max_ms 4.0}
             (summarize-latencies [4.0 1.0 3.0 2.0]))))

    (testing "check-report-invariants rejects any false-negative semantic mutation"
      (let [bad-report {:family_count 5
                        :families (mapv (fn [id] {:id id}) ["a" "b" "c" "d" "e"])
                        :strategies
                        {"jsoup_css_excluded"
                         {:semantic_drift_recall {:overall {:passed 19 :total 20 :rate 0.95}
                                                  :by_category {"prose_normative" {:passed 4 :total 5 :rate 0.8}
                                                                "cli_flag" {:passed 5 :total 5 :rate 1.0}
                                                                "api_table" {:passed 5 :total 5 :rate 1.0}
                                                                "code_example" {:passed 5 :total 5 :rate 1.0}}}
                          :false_positive_outer_churn {:claims {:passed 0 :total 20 :rate 0.0}
                                                       :documents {:passed 0 :total 5 :rate 0.0}}
                          :code_block_preservation {:passed 10 :total 10 :rate 1.0}
                          :table_preservation {:passed 10 :total 10 :rate 1.0}
                          :per_family {"a" {:semantic_drift_recall {:passed 3 :total 4 :rate 0.75}
                                            :semantic_snapshot_detected true}
                                       "b" {:semantic_drift_recall {:passed 4 :total 4 :rate 1.0}
                                            :semantic_snapshot_detected true}
                                       "c" {:semantic_drift_recall {:passed 4 :total 4 :rate 1.0}
                                            :semantic_snapshot_detected true}
                                       "d" {:semantic_drift_recall {:passed 4 :total 4 :rate 1.0}
                                            :semantic_snapshot_detected true}
                                       "e" {:semantic_drift_recall {:passed 4 :total 4 :rate 1.0}
                                            :semantic_snapshot_detected true}}}}}
            errs (check-report-invariants bad-report)]
        (is (seq errs))
        (is (some #(string/includes? % "100% semantic-drift recall") errs))))))

(deftest corpus-completeness-and-100-percent-semantic-recall-test
  (let [load-corpus (bench-fn 'load-corpus)
        resolve-normalizers (bench-fn 'resolve-benchmark-normalizers)
        evaluate-corpus (bench-fn 'evaluate-corpus)
        check-invariants (bench-fn 'check-report-invariants)
        render-json (bench-fn 'render-deterministic-json)
        corpus-res (load-corpus "spec/benchmarks/web-normalizers/corpus")]
    (is (result/ok? corpus-res) (pr-str (:errors corpus-res)))
    (let [corpus (:value corpus-res)
          norm-res (resolve-normalizers {:require-rs-trafilatura? false})]
      (is (result/ok? norm-res) (pr-str (:errors norm-res)))
      (testing "corpus spans all five engineering documentation families with paired revisions and probes"
        (is (= 5 (count (:families corpus))))
        (is (= #{"go-dev" "clojure-org" "ietf-mdn-spec" "vendor-harness-docs" "github-discussion-pr"}
               (set (map :id (:families corpus)))))
        (doseq [fam (:families corpus)]
          (is (= "MIT" (:license fam)))
          (is (= #{:prose_normative :cli_flag :api_table :code_example}
                 (set (map :category (:claims fam))))
              (str "Family " (:id fam) " must include all 4 semantic mutation categories"))
          (is (seq (:code_probes fam)))
          (is (seq (:table_probes fam)))))

      (let [{:keys [registry strategies has-rs-trafilatura?]} (:value norm-res)
            report1 (evaluate-corpus corpus registry strategies)
            report2 (evaluate-corpus corpus registry strategies)]
        (testing "deterministic report is repeat-run byte-identical"
          (is (= (render-json report1) (render-json report2))))

        (testing "every evaluated strategy achieves 100% semantic-mutation detection across every corpus family"
          (is (empty? (check-invariants report1)))
          (doseq [[sid strat] (:strategies report1)]
            (is (= 1.0 (get-in strat [:semantic_drift_recall :overall :rate]))
                (str "Strategy " sid " must achieve 100% semantic recall"))
            (doseq [[fid fam-m] (:per_family strat)]
              (is (= 1.0 (get-in fam-m [:semantic_drift_recall :rate]))
                  (str "Strategy " sid " failed semantic recall on family " fid))
              (is (true? (:semantic_snapshot_detected fam-m))
                  (str "Strategy " sid " failed snapshot kernel_changed on family " fid)))))

        (testing "CSS-excluded builtin:jsoup has 0% outer churn while unscoped builtin:jsoup proves chrome churn"
          (is (= 0.0 (get-in report1 [:strategies "jsoup_css_excluded" :false_positive_outer_churn :documents :rate])))
          (is (= 1.0 (get-in report1 [:strategies "jsoup_css_excluded" :strict_fresh_noise :rate])))
          (is (= 1.0 (get-in report1 [:strategies "jsoup_unscoped" :false_positive_outer_churn :documents :rate]))))

        (when has-rs-trafilatura?
          (testing "cmd:rs-trafilatura matches committed benchmark-report.json byte-for-byte"
            (let [committed (:value (fs/read-utf8-file "spec/benchmarks/web-normalizers/citena/snapshots/benchmark-report.json"))]
              (is (= committed (render-json report1))))))))))

(deftest dogfooded-citena-project-and-ledger-artifact-hashes-test
  (let [verify-ledger-hashes (bench-fn 'verify-ledger-artifact-hashes)
        run-cli (bench-fn 'run-cli)]
    (testing "ledger.yaml artifact_hashes match committed benchmark-report.json and corpus manifest digests"
      (let [eval-res (verify-ledger-hashes "spec/benchmarks/web-normalizers/citena")]
        (is (result/ok? eval-res) (pr-str (:errors eval-res)))
        (let [rep (:value eval-res)
              summary (:summary rep)
              report-bytes (:value (fs/read-utf8-file "spec/benchmarks/web-normalizers/citena/snapshots/benchmark-report.json"))
              report-sha (hash/sha256-string report-bytes)
              raw-ledger (:value (fs/read-yaml-file "spec/benchmarks/web-normalizers/citena/ledger.yaml"))
              decoded (schema/decode :citena/Ledger raw-ledger)]
          (is (pos? (:total summary)))
          (is (= (:total summary) (:confirmed summary)))
          (is (zero? (:hash_drifted summary)))
          (is (zero? (:hash_missing summary)))
          (is (every? #(= :matched (:hash_status %)) (:entries rep)))
          (is (some #(= report-sha (get-in % [:artifact_hashes "citena/snapshots/benchmark-report.json"]))
                    (:entries decoded)))

          (testing "tampering with benchmark-report.json digest fails closed with :hash_drift"
            (let [tampered (ledger/evaluate-ledger
                            decoded
                            {:target-hashes {"citena/snapshots/benchmark-report.json" (hash/sha256-string "tampered")
                                             "corpus/manifest.yaml" (get-in decoded [:entries 0 :artifact_hashes "corpus/manifest.yaml"])}})]
              (is (result/ok? tampered))
              (is (= 1 (get-in tampered [:value :summary :hash_drifted])))
              (is (= :drifted (get-in tampered [:value :entries 0 :hash_status]))))))))

    (testing "citena verify passes offline with --strict and --public-only on dogfooded benchmark project"
      (let [res (cli/run-cli ["verify"
                              "--project" "spec/benchmarks/web-normalizers/citena"
                              "--strict"
                              "--public-only"
                              "--format" "json"])
            parsed (json/parse-string (:out res) true)]
        (is (= 0 (:exit res)) (str (:out res) (:err res)))
        (is (true? (:passed parsed)))
        (is (= 9 (get-in parsed [:drift :summary :fresh])))
        (is (= 0 (get-in parsed [:drift :summary :failed])))
        (is (= 1 (count (:ledgers parsed))))
        (is (empty? (:unused_witnesses parsed)))
        (is (empty? (:policy_findings parsed)))))

    (testing "benchmark CLI emits valid JSON and YAML 1.2 structured metrics including latencies"
      (let [json-res (run-cli ["--no-require-rs-trafilatura" "--warmup" "0" "--iterations" "2" "--format" "json"])
            yaml-res (run-cli ["--no-require-rs-trafilatura" "--warmup" "0" "--iterations" "2" "--format" "yaml"])]
        (is (= 0 (:exit json-res)) (:err json-res))
        (is (= 0 (:exit yaml-res)) (:err yaml-res))
        (let [j-data (json/parse-string (:out json-res) true)
              y-res (yaml/parse-string (:out yaml-res) {:key-fn keyword})]
          (is (result/ok? y-res) (pr-str (:errors y-res)))
          (is (= 5 (get-in j-data [:deterministic_report :family_count])))
          (is (pos? (get-in j-data [:latency :per_strategy :jsoup_css_excluded :overall :samples])))
          (is (number? (get-in j-data [:latency :per_strategy :jsoup_css_excluded :overall :median_ms])))
          (is (number? (get-in j-data [:latency :per_strategy :jsoup_css_excluded :overall :p95_ms]))))))))
