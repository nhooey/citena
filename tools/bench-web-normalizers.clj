#!/usr/bin/env -S clojure -M
(ns ^{:clj-kondo/ignore [:namespace-name-mismatch]} bench-web-normalizers
  "Deterministic offline benchmark runner comparing `builtin:jsoup` (unscoped and
  explicitly CSS-excluded) against `cmd:rs-trafilatura` across the five-family
  noisy engineering documentation corpus under
  `spec/benchmarks/web-normalizers/corpus/`.

  Separates pure deterministic accuracy/survival/churn/recall/fidelity metrics
  (serialized into the hash-pinned `benchmark-report.json` snapshot) from
  repeated interleaved wall-clock normalization latency telemetry (reported on
  stdout or `--out-timings`, never baked into hashed artifacts)."
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.ledger :as ledger]
   [citena.normalizer :as normalizer]
   [citena.pin :as pin]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.fs :as fs]
   [citena.shell.normalizer-cmd :as normalizer-cmd]
   [citena.snapshot :as snapshot]
   [citena.yaml :as yaml]
   [clojure.string :as string])
  (:import
   (java.nio.file Files)))

;; ---------------------------------------------------------------------------
;; Pure data tables and math helpers
;; ---------------------------------------------------------------------------

(def default-corpus-dir "spec/benchmarks/web-normalizers/corpus")
(def default-project-dir "spec/benchmarks/web-normalizers/citena")
(def default-report-path "spec/benchmarks/web-normalizers/citena/snapshots/benchmark-report.json")
(def rs-trafilatura-id "cmd:rs-trafilatura")

(def claim-categories
  "Ordered semantic mutation categories asserted across every corpus family."
  [:prose_normative :cli_flag :api_table :code_example])

(def strategy-specs
  "Ordered table of evaluated normalizer strategies (data over control flow)."
  [{:id "jsoup_unscoped"
    :label "builtin:jsoup (unscoped body)"
    :normalizer_id normalizer/builtin-jsoup-id
    :profile_mode "unscoped"
    :requires_css_rules false
    :container-fn (fn [_family]
                    {:kind :css
                     :type "CssSelector"
                     :value "body"})
    :normalize-config-fn (fn [family]
                           {:url (:url family)})}
   {:id "jsoup_css_excluded"
    :label "builtin:jsoup (CSS-scoped + exclude)"
    :normalizer_id normalizer/builtin-jsoup-id
    :profile_mode "css_excluded"
    :requires_css_rules true
    :container-fn (fn [family]
                    (let [{:keys [value exclude]} (:css_scoped family)]
                      (cond-> {:kind :css
                               :type "CssSelector"
                               :value value}
                        (seq exclude) (assoc :exclude (vec exclude)))))
    :normalize-config-fn (fn [family]
                           (let [{:keys [value exclude]} (:css_scoped family)]
                             (cond-> {:url (:url family)
                                      :css_selector value}
                               (seq exclude) (assoc :css_exclude (vec exclude)))))}
   {:id "rs_trafilatura"
    :label "cmd:rs-trafilatura (automatic boilerplate extraction)"
    :normalizer_id rs-trafilatura-id
    :profile_mode "automatic"
    :requires_css_rules false
    :container-fn (fn [_family]
                    {:kind :css
                     :type "CssSelector"
                     :value "body"})
    :normalize-config-fn (fn [family]
                           {:url (:url family)})}])

(defn round-fixed
  "Rounds double `x` deterministically to `places` decimal places."
  [x places]
  (let [factor (Math/pow 10.0 (double places))]
    (/ (double (Math/round (* (double x) factor))) factor)))

(defn ratio-metric
  "Returns a canonical `{:passed :total :rate}` metric map."
  [passed total]
  {:passed (long passed)
   :total (long total)
   :rate (if (pos? (long total))
           (round-fixed (/ (double passed) (double total)) 4)
           0.0)})

(defn percentile-nearest-rank
  "Computes the deterministic nearest-rank percentile (`0 < p <= 100`) over a
  non-empty collection of numeric samples."
  [samples p]
  (when (seq samples)
    (let [ordered (vec (sort samples))
          n (count ordered)
          idx (max 0 (min (dec n) (dec (int (Math/ceil (* (/ (double p) 100.0) n))))))]
      (nth ordered idx))))

(defn summarize-latencies
  "Summarizes latency samples in milliseconds into `{:samples :min_ms
  :median_ms :p95_ms :max_ms}`."
  [samples-ms]
  (if (empty? samples-ms)
    {:samples 0 :min_ms 0.0 :median_ms 0.0 :p95_ms 0.0 :max_ms 0.0}
    (let [ordered (vec (sort samples-ms))
          n (count ordered)
          mid (quot n 2)
          median (if (odd? n)
                   (nth ordered mid)
                   (/ (+ (double (nth ordered (dec mid)))
                         (double (nth ordered mid)))
                      2.0))]
      {:samples n
       :min_ms (round-fixed (first ordered) 3)
       :median_ms (round-fixed median 3)
       :p95_ms (round-fixed (percentile-nearest-rank ordered 95) 3)
       :max_ms (round-fixed (peek ordered) 3)})))

(defn sort-keys-deep
  "Recursively converts Clojure maps into sorted string-keyed maps for
  deterministic JSON serialization."
  [x]
  (cond
    (map? x)
    (into (sorted-map)
          (map (fn [[k v]]
                 [(if (keyword? k)
                    (if-let [ns-part (namespace k)]
                      (str ns-part "/" (name k))
                      (name k))
                    (str k))
                  (sort-keys-deep v)]))
          x)

    (vector? x) (mapv sort-keys-deep x)
    (sequential? x) (mapv sort-keys-deep x)
    (keyword? x) (if-let [ns-part (namespace x)]
                   (str ns-part "/" (name x))
                   (name x))
    :else x))

(defn render-deterministic-json
  "Serializes `data` as deterministic, sorted-key pretty-printed UTF-8 JSON with
  a trailing newline."
  [data]
  (str (json/generate-string (sort-keys-deep data) {:pretty true}) "\n"))

;; ---------------------------------------------------------------------------
;; Pure benchmark evaluation core
;; ---------------------------------------------------------------------------

(defn- build-source-catalog
  [family strategy-spec baseline-bytes]
  (let [source-id (:id family)
        norm-id (:normalizer_id strategy-spec)
        container ((:container-fn strategy-spec) family)]
    {source-id
     {:path "page.html"
      :profile "volatile-web"
      :normalizer norm-id
      :container container
      :snapshot {:path "page.html"
                 :sha256 (hash/sha256-bytes baseline-bytes)
                 :mode :verbatim
                 :normalizer norm-id}
      :witness {:witness_id (str "w-" source-id)
                :kind :web_doc
                :url (:url family)
                :license (:license family)
                :visibility :public}}}))

(defn- evaluate-probes
  [canonical-text probes]
  (let [text (or canonical-text "")
        results (mapv (fn [probe]
                        {:probe probe
                         :preserved (string/includes? text probe)})
                      probes)
        passed (count (filter :preserved results))]
    {:metric (ratio-metric passed (count results))
     :missing (mapv :probe (remove :preserved results))}))

(defn- pin-family-claims
  [family strategy-spec sources-map baseline-bytes normalizers]
  (let [source-id (:id family)
        container ((:container-fn strategy-spec) family)
        pin-opts {:sources sources-map
                  :normalizers normalizers}]
    (mapv (fn [claim]
            (let [res (pin/pin baseline-bytes
                               {:source_id source-id
                                :path "page.html"
                                :mode :cite
                                :container container
                                :span {:type "TextQuoteSelector"
                                       :exact (:exact claim)
                                       :match_mode :rendered_text}}
                               pin-opts)]
              (if (result/ok? res)
                {:claim claim
                 :pinned? true
                 :citation (assoc (get-in res [:value :citation])
                                  :citation_id (:id claim))}
                {:claim claim
                 :pinned? false
                 :error (-> res :errors first :code name)})))
          (:claims family))))

(defn- evaluate-revision-against-pins
  [family sources-map pinned-entries revision-bytes normalizers]
  (let [source-id (:id family)
        store {source-id {"page.html" revision-bytes}}
        pinned-citations (vec (keep :citation pinned-entries))
        drift-report (drift/evaluate-drift pinned-citations
                                           {:sources sources-map
                                            :source-store store
                                            :normalizers normalizers
                                            :strict? true
                                            :watch-gaps? false
                                            :check-mode :full})
        drift-by-id (into {} (map (fn [item] [(:citation_id item) item])) (:results drift-report))
        snap-res (snapshot/check-snapshot {:sources sources-map
                                           :citations pinned-citations}
                                          revision-bytes
                                          {:source-id source-id
                                           :path "page.html"
                                           :source-store {source-id {"page.html" (:baseline-bytes family)}}
                                           :normalizers normalizers
                                           :kernel-only? true})
        snap-verdict (if (result/ok? snap-res)
                       (:verdict (:value snap-res))
                       :kernel_changed)]
    {:drift-by-id drift-by-id
     :snapshot-verdict snap-verdict}))

(defn evaluate-family-strategy
  "Purely evaluates a single loaded corpus `family` under `strategy-spec` using
  injected `normalizers` registry."
  [family strategy-spec normalizers]
  (let [norm-id (:normalizer_id strategy-spec)
        norm-cfg ((:normalize-config-fn strategy-spec) family)
        baseline-bytes (:baseline-bytes family)
        noise-bytes (:noise-bytes family)
        semantic-bytes (:semantic-bytes family)
        base-norm-res (normalizer/normalize-with normalizers norm-id "text/html" baseline-bytes norm-cfg)
        noise-norm-res (normalizer/normalize-with normalizers norm-id "text/html" noise-bytes norm-cfg)
        base-text (when (result/ok? base-norm-res) (get-in base-norm-res [:value :canonical_text]))
        base-envelopes (when (result/ok? base-norm-res) (get-in base-norm-res [:value :envelopes]))
        code-eval (evaluate-probes base-text (:code_probes family))
        table-eval (evaluate-probes base-text (:table_probes family))
        sources-map (build-source-catalog family strategy-spec baseline-bytes)
        pinned-entries (pin-family-claims family strategy-spec sources-map baseline-bytes normalizers)
        noise-eval (evaluate-revision-against-pins family sources-map pinned-entries noise-bytes normalizers)
        semantic-eval (evaluate-revision-against-pins family sources-map pinned-entries semantic-bytes normalizers)
        claim-results
        (mapv (fn [{:keys [claim pinned? error]}]
                (let [cid (:id claim)
                      n-item (get (:drift-by-id noise-eval) cid)
                      s-item (get (:drift-by-id semantic-eval) cid)
                      n-status (if pinned? (:status n-item) :quote_drift)
                      n-reason (if pinned? (:reason n-item) :missing_span)
                      n-failed (if pinned? (boolean (:failed n-item)) true)
                      s-status (if pinned? (:status s-item) :quote_drift)
                      s-reason (if pinned? (:reason s-item) :missing_span)
                      s-failed (if pinned? (boolean (:failed s-item)) true)
                      quote-survived? (boolean (and pinned? (not= :quote_drift n-status)))
                      fresh-on-noise? (boolean (and pinned?
                                                    (contains? #{:fresh :ambient_update} n-status)
                                                    (not n-failed)))
                      semantic-detected? (boolean (and pinned?
                                                       (contains? #{:quote_drift :context_drift} s-status)
                                                       s-failed))]
                  (cond-> {:claim_id cid
                           :category (name (:category claim))
                           :baseline_pinned (boolean pinned?)
                           :noise_status (name n-status)
                           :noise_reason (name n-reason)
                           :noise_quote_survived quote-survived?
                           :noise_fresh_or_suppressed fresh-on-noise?
                           :noise_false_positive_churn (not fresh-on-noise?)
                           :semantic_status (name s-status)
                           :semantic_reason (name s-reason)
                           :semantic_detected semantic-detected?}
                    error (assoc :pin_error error))))
              pinned-entries)
        total-claims (count claim-results)
        noise-snap (:snapshot-verdict noise-eval)
        semantic-snap (:snapshot-verdict semantic-eval)
        noise-snap-fp? (not (contains? #{:identical :outer_churn_only} noise-snap))]
    {:family_id (:id family)
     :family_label (:family family)
     :doc_hash_identical_on_noise (boolean (and (result/ok? base-norm-res)
                                                (result/ok? noise-norm-res)
                                                (= (get-in base-norm-res [:value :doc_hash])
                                                   (get-in noise-norm-res [:value :doc_hash]))))
     :noise_snapshot_verdict (name noise-snap)
     :noise_snapshot_false_positive noise-snap-fp?
     :semantic_snapshot_verdict (name semantic-snap)
     :semantic_snapshot_detected (= :kernel_changed semantic-snap)
     :baseline_envelope_kinds (vec (sort (distinct (map (comp name :kind) base-envelopes))))
     :anchor_survival_noise (ratio-metric (count (filter :noise_quote_survived claim-results)) total-claims)
     :strict_fresh_noise (ratio-metric (count (filter :noise_fresh_or_suppressed claim-results)) total-claims)
     :false_positive_outer_churn_claims (ratio-metric (count (filter :noise_false_positive_churn claim-results)) total-claims)
     :semantic_drift_recall (ratio-metric (count (filter :semantic_detected claim-results)) total-claims)
     :code_block_preservation (:metric code-eval)
     :table_preservation (:metric table-eval)
     :missing_code_probes (:missing code-eval)
     :missing_table_probes (:missing table-eval)
     :claims claim-results}))

(defn- sum-ratio
  [items metric-key]
  (let [passed (reduce + 0 (map #(get-in % [metric-key :passed] 0) items))
        total (reduce + 0 (map #(get-in % [metric-key :total] 0) items))]
    (ratio-metric passed total)))

(defn aggregate-strategy-metrics
  "Aggregates per-family evaluations into strategy-wide deterministic metrics."
  [strategy-spec family-results]
  (let [all-claims (vec (mapcat :claims family-results))
        doc-count (count family-results)
        doc-fp-count (count (filter :noise_snapshot_false_positive family-results))
        recall-by-category
        (into (sorted-map)
              (map (fn [cat]
                     (let [cat-name (name cat)
                           xs (filterv #(= cat-name (:category %)) all-claims)]
                       [cat-name (ratio-metric (count (filter :semantic_detected xs))
                                               (count xs))])))
              claim-categories)]
    {:id (:id strategy-spec)
     :label (:label strategy-spec)
     :normalizer_id (:normalizer_id strategy-spec)
     :profile_mode (:profile_mode strategy-spec)
     :requires_css_rules (:requires_css_rules strategy-spec)
     :anchor_survival_noise (sum-ratio family-results :anchor_survival_noise)
     :strict_fresh_noise (sum-ratio family-results :strict_fresh_noise)
     :false_positive_outer_churn {:claims (sum-ratio family-results :false_positive_outer_churn_claims)
                                  :documents (ratio-metric doc-fp-count doc-count)}
     :semantic_drift_recall {:overall (sum-ratio family-results :semantic_drift_recall)
                             :by_category recall-by-category}
     :code_block_preservation (sum-ratio family-results :code_block_preservation)
     :table_preservation (sum-ratio family-results :table_preservation)
     :per_family (into (sorted-map)
                       (map (fn [fr]
                              [(:family_id fr) (dissoc fr :family_id)]))
                       family-results)}))

(defn build-conclusion
  "Derives the declarative default-normalizer conclusion directly from measured
  strategy summaries."
  [strategies-map]
  (let [jsoup-unscoped (get strategies-map "jsoup_unscoped")
        jsoup-css (get strategies-map "jsoup_css_excluded")
        rs-traf (get strategies-map "rs_trafilatura")
        css-fp (get-in jsoup-css [:false_positive_outer_churn :documents :rate])
        unscoped-fp (get-in jsoup-unscoped [:false_positive_outer_churn :documents :rate])
        rs-fp (get-in rs-traf [:false_positive_outer_churn :documents :rate])
        keep-jsoup? (and (some? jsoup-css)
                         (<= (double (or css-fp 1.0)) (double (or rs-fp 1.0))))]
    {:default_html_normalizer (if keep-jsoup?
                                normalizer/builtin-jsoup-id
                                rs-trafilatura-id)
     :keep_builtin_jsoup_default keep-jsoup?
     :unscoped_jsoup_doc_churn_rate unscoped-fp
     :css_excluded_jsoup_doc_churn_rate css-fp
     :rs_trafilatura_doc_churn_rate rs-fp
     :rationale (str "builtin:jsoup with explicit CSS exclude profiles achieves "
                     (get-in jsoup-css [:strict_fresh_noise :passed]) "/"
                     (get-in jsoup-css [:strict_fresh_noise :total])
                     " fresh noise-only anchors (0% false-positive outer churn), "
                     (get-in jsoup-css [:semantic_drift_recall :overall :passed]) "/"
                     (get-in jsoup-css [:semantic_drift_recall :overall :total])
                     " semantic-drift recall, and 100% code/table preservation in-process inside citena-graal. "
                     "Unscoped builtin:jsoup incurs "
                     (get-in jsoup-unscoped [:false_positive_outer_churn :documents :passed]) "/"
                     (get-in jsoup-unscoped [:false_positive_outer_churn :documents :total])
                     " document-level outer-churn false positives, while opt-in cmd:rs-trafilatura reduces unscoped outer churn to "
                     (get-in rs-traf [:false_positive_outer_churn :documents :passed]) "/"
                     (get-in rs-traf [:false_positive_outer_churn :documents :total])
                     " documents without per-site CSS rules while keeping 100% semantic-drift recall and 100% code/table preservation.")}))

(defn evaluate-corpus
  "Purely evaluates all active strategies over loaded `corpus` using injected
  `normalizers` registry and returns the deterministic benchmark report map."
  [corpus normalizers active-strategies]
  (let [families (:families corpus)
        strategies-map
        (into (sorted-map)
              (map (fn [spec]
                     (let [family-results (mapv #(evaluate-family-strategy % spec normalizers) families)]
                       [(:id spec) (aggregate-strategy-metrics spec family-results)])))
              active-strategies)]
    {:schema_version 1
     :corpus_id (:corpus_id corpus)
     :license (:license corpus)
     :corpus_digest (:corpus_digest corpus)
     :family_count (count families)
     :claim_count (reduce + 0 (map (comp count :claims) families))
     :families (mapv (fn [f]
                       {:id (:id f)
                        :family (:family f)
                        :title (:title f)
                        :license (:license f)
                        :claim_count (count (:claims f))
                        :code_probe_count (count (:code_probes f))
                        :table_probe_count (count (:table_probes f))})
                     families)
     :strategies strategies-map
     :conclusion (build-conclusion strategies-map)}))

(defn check-report-invariants
  "Validates benchmark acceptance invariants on a deterministic report map,
  returning a vector of human-readable failure messages (empty when passing)."
  [report]
  (let [strategies (:strategies report)
        expected-families (set (map :id (:families report)))
        errs (transient [])]
    (when (not= 5 (:family_count report))
      (conj! errs (str "Expected 5 corpus families, got " (:family_count report))))
    (doseq [[sid strat] strategies]
      (let [overall-rate (get-in strat [:semantic_drift_recall :overall :rate])
            overall-passed (get-in strat [:semantic_drift_recall :overall :passed])
            overall-total (get-in strat [:semantic_drift_recall :overall :total])]
        (when (or (zero? (long (or overall-total 0)))
                  (not= 1.0 (double (or overall-rate 0.0))))
          (conj! errs (str "Strategy " sid " failed 100% semantic-drift recall: "
                           overall-passed "/" overall-total " (" overall-rate ")")))
        (doseq [cat claim-categories]
          (let [cat-name (name cat)
                cat-m (get-in strat [:semantic_drift_recall :by_category cat-name])]
            (when (or (zero? (long (or (:total cat-m) 0)))
                      (not= 1.0 (double (or (:rate cat-m) 0.0))))
              (conj! errs (str "Strategy " sid " failed 100% recall for category " cat-name ": "
                               (pr-str cat-m))))))
        (doseq [fid expected-families]
          (let [fam-m (get-in strat [:per_family fid])]
            (cond
              (nil? fam-m)
              (conj! errs (str "Strategy " sid " missing per_family entry for " fid))

              (not= 1.0 (double (get-in fam-m [:semantic_drift_recall :rate] 0.0)))
              (conj! errs (str "Strategy " sid " failed 100% semantic-drift recall in family " fid ": "
                               (pr-str (:semantic_drift_recall fam-m))))

              (not (:semantic_snapshot_detected fam-m))
              (conj! errs (str "Strategy " sid " failed snapshot kernel_changed detection in family " fid)))))))
    (when-let [css-strat (get strategies "jsoup_css_excluded")]
      (when (not= 0.0 (double (get-in css-strat [:false_positive_outer_churn :claims :rate] 1.0)))
        (conj! errs "Strategy jsoup_css_excluded must have 0% claim false-positive outer churn"))
      (when (not= 0.0 (double (get-in css-strat [:false_positive_outer_churn :documents :rate] 1.0)))
        (conj! errs "Strategy jsoup_css_excluded must have 0% document false-positive outer churn"))
      (when (not= 1.0 (double (get-in css-strat [:code_block_preservation :rate] 0.0)))
        (conj! errs "Strategy jsoup_css_excluded must preserve 100% of code probes"))
      (when (not= 1.0 (double (get-in css-strat [:table_preservation :rate] 0.0)))
        (conj! errs "Strategy jsoup_css_excluded must preserve 100% of table probes")))
    (persistent! errs)))

;; ---------------------------------------------------------------------------
;; Thin effectful shell: corpus loading, latency measurement, ledger check
;; ---------------------------------------------------------------------------

(defn- read-bytes!
  [path]
  (Files/readAllBytes (bfs/path path)))

(defn load-corpus
  "Reads `manifest.yaml` and all baseline/noise/semantic HTML fixtures under
  `corpus-dir`, computing a deterministic `corpus_digest` over all files."
  [corpus-dir]
  (let [manifest-path (str (bfs/path corpus-dir "manifest.yaml"))]
    (result/let-ok [raw-manifest (fs/read-yaml-file manifest-path {:key-fn keyword})]
      (let [manifest-bytes (read-bytes! manifest-path)
            loaded-families
            (mapv (fn [fam]
                    (let [base-p (str (bfs/path corpus-dir (:baseline fam)))
                          noise-p (str (bfs/path corpus-dir (:noise fam)))
                          sem-p (str (bfs/path corpus-dir (:semantic fam)))
                          base-bs (read-bytes! base-p)
                          noise-bs (read-bytes! noise-p)
                          sem-bs (read-bytes! sem-p)]
                      (assoc fam
                             :claims (mapv #(update % :category keyword) (:claims fam))
                             :baseline-bytes base-bs
                             :noise-bytes noise-bs
                             :semantic-bytes sem-bs
                             :file-hashes {(:baseline fam) (hash/sha256-bytes base-bs)
                                           (:noise fam) (hash/sha256-bytes noise-bs)
                                           (:semantic fam) (hash/sha256-bytes sem-bs)})))
                  (:families raw-manifest))
            all-file-hashes (into (sorted-map "manifest.yaml" (hash/sha256-bytes manifest-bytes))
                                  (mapcat :file-hashes)
                                  loaded-families)
            corpus-digest (hash/sha256-string (hash/canonical-json all-file-hashes))]
        (result/ok {:corpus_id (:corpus_id raw-manifest)
                    :license (:license raw-manifest)
                    :description (:description raw-manifest)
                    :corpus_digest corpus-digest
                    :file_hashes all-file-hashes
                    :families loaded-families})))))

(defn measure-latencies
  "Measures per-document and per-strategy normalization latency in milliseconds
  with `warmup` discarded warm-up passes and `iterations` interleaved measured
  passes across all strategies, corpus families, and revisions."
  [corpus active-strategies normalizers {:keys [warmup iterations]
                                         :or {warmup 1 iterations 5}}]
  (let [revisions [:baseline-bytes :noise-bytes :semantic-bytes]
        work-items (for [fam (:families corpus)
                         rev revisions]
                     {:family fam
                      :family-id (:id fam)
                      :bytes (get fam rev)})
        run-once! (fn [spec {:keys [family bytes]}]
                    (let [norm-id (:normalizer_id spec)
                          cfg ((:normalize-config-fn spec) family)
                          t0 (System/nanoTime)
                          res (normalizer/normalize-with normalizers norm-id "text/html" bytes cfg)
                          elapsed-ms (/ (double (- (System/nanoTime) t0)) 1000000.0)]
                      (when (result/err? res)
                        (throw (ex-info (str "Normalization failed during timing for "
                                             (:id spec) "/" (:id family))
                                        {:errors (:errors res)})))
                      elapsed-ms))]
    (dotimes [_ warmup]
      (doseq [item work-items
              spec active-strategies]
        (run-once! spec item)))
    (let [samples
          (reduce (fn [acc _iter]
                    (reduce (fn [acc2 item]
                              (reduce (fn [acc3 spec]
                                        (let [ms (run-once! spec item)]
                                          (update-in acc3 [(:id spec) (:family-id item)]
                                                     (fnil conj [])
                                                     ms)))
                                      acc2
                                      active-strategies))
                            acc
                            work-items))
                  {}
                  (range iterations))]
      {:warmup_runs (long warmup)
       :measured_runs (long iterations)
       :per_strategy
       (into (sorted-map)
             (map (fn [spec]
                    (let [sid (:id spec)
                          by-fam (get samples sid {})
                          all-ms (vec (mapcat val by-fam))]
                      [sid {:overall (summarize-latencies all-ms)
                            :per_document (into (sorted-map)
                                                (map (fn [[fid xs]]
                                                       [fid (summarize-latencies xs)]))
                                                by-fam)}])))
             active-strategies)})))

(defn verify-ledger-artifact-hashes
  "Evaluates `ledger.yaml` in `project-dir` against actual on-disk SHA-256
  digests rooted at the benchmark root directory (`parent(project-dir)`)."
  [project-dir]
  (let [ledger-path (str (bfs/path project-dir "ledger.yaml"))
        bench-root (bfs/parent (bfs/absolutize (bfs/path project-dir)))]
    (result/let-ok [raw-ledger (fs/read-yaml-file ledger-path)
                    :let [decoded-ledger (schema/decode :citena/Ledger raw-ledger)
                          artifact-keys (vec (sort (distinct (mapcat (comp keys :artifact_hashes)
                                                                     (:entries decoded-ledger)))))
                          target-hashes (reduce (fn [acc rel-str]
                                                  (let [p (bfs/path bench-root rel-str)]
                                                    (if (and (bfs/exists? p) (bfs/regular-file? p))
                                                      (assoc acc rel-str (hash/sha256-bytes (read-bytes! p)))
                                                      acc)))
                                                (sorted-map)
                                                artifact-keys)]]
      (ledger/evaluate-ledger decoded-ledger {:target-hashes target-hashes}))))

(defn resolve-benchmark-normalizers
  "Resolves built-in normalizers plus allowlisted `cmd:rs-trafilatura` when
  configured via `--normalizer-cmd`, `CITENA_NORMALIZER_RS_TRAFILATURA`, or
  user config."
  [{:keys [normalizer-cmds require-rs-trafilatura?]}]
  (result/let-ok [cmd-reg (normalizer-cmd/build-normalizer-registry
                           {:normalizer-cmds (or normalizer-cmds {})
                            :user-config-path false})]
    (let [registry (normalizer/resolve-normalizers {:normalizers cmd-reg})
          has-rs? (contains? registry rs-trafilatura-id)]
      (if (and require-rs-trafilatura? (not has-rs?))
        (result/err :bench/missing-rs-trafilatura
                    "CITENA_NORMALIZER_RS_TRAFILATURA (or --normalizer-cmd cmd:rs-trafilatura=...) is required")
        (result/ok {:registry registry
                    :has-rs-trafilatura? has-rs?
                    :strategies (if has-rs?
                                  strategy-specs
                                  (filterv #(not= rs-trafilatura-id (:normalizer_id %)) strategy-specs))})))))

(defn format-human-summary
  "Formats deterministic benchmark metrics and runtime latency summary as a
  compact terminal table."
  [report latency]
  (let [header (str "Web Normalizer Benchmark (" (:corpus_id report)
                    ", " (:family_count report) " families, "
                    (:claim_count report) " claims)\n"
                    "Corpus digest: " (:corpus_digest report) "\n\n"
                    (format "%-20s %-10s %-10s %-10s %-10s %-10s %-10s %-10s\n"
                            "Strategy" "Survival" "Fresh" "FP-Doc" "Recall" "Code" "Table" "Med/p95ms")
                    (apply str (repeat 96 "-")) "\n")
        rows (for [[sid strat] (:strategies report)]
               (let [lat (get-in latency [:per_strategy sid :overall])
                     fmt-r (fn [m] (format "%d/%d" (:passed m) (:total m)))]
                 (format "%-20s %-10s %-10s %-10s %-10s %-10s %-10s %.2f/%.2f\n"
                         sid
                         (fmt-r (:anchor_survival_noise strat))
                         (fmt-r (:strict_fresh_noise strat))
                         (fmt-r (get-in strat [:false_positive_outer_churn :documents]))
                         (fmt-r (get-in strat [:semantic_drift_recall :overall]))
                         (fmt-r (:code_block_preservation strat))
                         (fmt-r (:table_preservation strat))
                         (double (or (:median_ms lat) 0.0))
                         (double (or (:p95_ms lat) 0.0)))))
        footer (str "\nDefault recommendation: " (get-in report [:conclusion :default_html_normalizer]) "\n"
                    (get-in report [:conclusion :rationale]) "\n")]
    (str header (apply str rows) footer)))

(def ^:private cli-spec
  {:corpus {:ref "<dir>" :default default-corpus-dir :desc "Corpus directory containing manifest.yaml"}
   :project {:ref "<dir>" :default default-project-dir :desc "Dogfooded citena project directory"}
   :report {:ref "<file>" :default default-report-path :desc "Deterministic benchmark-report.json snapshot path"}
   :format {:ref "<human|json|yaml>" :default "human" :desc "Output format"}
   :warmup {:coerce :long :default 1 :desc "Warm-up passes discarded before timing"}
   :iterations {:coerce :long :default 5 :desc "Interleaved measured timing passes"}
   :normalizer-cmd {:ref "<ID=CMD>" :coerce [:string] :desc "Allowlisted external normalizer command (repeatable)"}
   :require-rs-trafilatura {:coerce :boolean :default true :desc "Require cmd:rs-trafilatura in benchmark run"}
   :write {:coerce :boolean :default false :desc "Write deterministic benchmark-report.json atomically"}
   :check {:coerce :boolean :default false :desc "Verify 100% recall, committed report byte-identity, and ledger artifact_hashes"}
   :out-timings {:ref "<file>" :desc "Optional output path for full runtime payload including latency timings"}
   :help {:coerce :boolean :alias :h :desc "Show usage help"}})

(defn- format-payload
  [fmt report latency]
  (let [full {:deterministic_report report
              :latency latency}]
    (case fmt
      "json" (render-deterministic-json full)
      "yaml" (:value (yaml/emit-string (sort-keys-deep full)))
      (format-human-summary report latency))))

(defn run-cli
  "Pure-interface benchmark CLI runner returning `{:exit int :out str :err str}`."
  [args]
  (let [opts (cli/parse-opts args {:spec cli-spec})]
    (if (:help opts)
      {:exit 0
       :out (str "Usage: clojure -M tools/bench-web-normalizers.clj [OPTIONS]\n\n"
                 (cli/format-opts {:spec cli-spec}) "\n")
       :err ""}
      (let [res
            (result/let-ok [cli-pairs (result/collect
                                       (map normalizer-cmd/parse-cli-normalizer-cmd-spec
                                            (or (:normalizer-cmd opts) [])))
                            {:keys [registry strategies]}
                            (resolve-benchmark-normalizers
                             {:normalizer-cmds (into {} cli-pairs)
                              :require-rs-trafilatura? (boolean (:require-rs-trafilatura opts))})
                            corpus (load-corpus (:corpus opts))
                            :let [report (evaluate-corpus corpus registry strategies)
                                  latency (measure-latencies corpus strategies registry
                                                             {:warmup (:warmup opts)
                                                              :iterations (:iterations opts)})
                                  report-json (render-deterministic-json report)
                                  invariant-errs (check-report-invariants report)]]
              (cond
                (seq invariant-errs)
                (result/err :bench/invariant-failed
                            (string/join "\n" invariant-errs))

                (:write opts)
                (let [rp (bfs/path (:report opts))
                      parent (or (some-> (bfs/parent rp) str) ".")
                      fname (str (bfs/file-name rp))]
                  (result/let-ok [_ (fs/write-outputs-atomically! parent {fname report-json})]
                    (when-let [tp (:out-timings opts)]
                      (spit tp (render-deterministic-json {:deterministic_report report
                                                           :latency latency})
                            :encoding "UTF-8"))
                    (result/ok {:report report :latency latency})))

                (:check opts)
                (let [report-path (:report opts)
                      bench-root (bfs/parent (bfs/absolutize (bfs/path (:project opts))))
                      report-rel (string/replace (str (bfs/relativize bench-root (bfs/absolutize (bfs/path report-path))))
                                                 "\\" "/")
                      expected-report-sha (hash/sha256-string report-json)]
                  (result/let-ok [committed-json (fs/read-utf8-file report-path)
                                  _ (if (= committed-json report-json)
                                      (result/ok nil)
                                      (result/err :bench/report-out-of-date
                                                  (str "Committed benchmark report " report-path
                                                       " differs from freshly computed metrics; re-run with --write")))
                                  ledger-eval (verify-ledger-artifact-hashes (:project opts))
                                  :let [summary (:summary ledger-eval)
                                        entries (:entries ledger-eval)
                                        hash-drifted (:hash_drifted summary 0)
                                        hash-missing (:hash_missing summary 0)
                                        changed (:changed summary 0)
                                        all-matched? (and (seq entries)
                                                          (every? #(= :matched (:hash_status %)) entries))
                                        raw-ledger (:value (fs/read-yaml-file (str (bfs/path (:project opts) "ledger.yaml"))))
                                        decoded-ledger (schema/decode :citena/Ledger raw-ledger)
                                        pinned-report? (boolean
                                                        (some #(= expected-report-sha
                                                                  (get-in % [:artifact_hashes report-rel]))
                                                              (:entries decoded-ledger)))]
                                  _ (if (and all-matched?
                                             pinned-report?
                                             (zero? hash-drifted)
                                             (zero? hash-missing)
                                             (zero? changed))
                                      (result/ok nil)
                                      (result/err :bench/ledger-mismatch
                                                  (str "Ledger artifact_hashes verification failed (all-matched?="
                                                       all-matched? ", pinned-report?=" pinned-report?
                                                       ", report-rel=" report-rel "): "
                                                       (pr-str summary))))]
                    (when-let [tp (:out-timings opts)]
                      (spit tp (render-deterministic-json {:deterministic_report report
                                                           :latency latency})
                            :encoding "UTF-8"))
                    (result/ok {:report report :latency latency :checked? true})))

                :else
                (do
                  (when-let [tp (:out-timings opts)]
                    (spit tp (render-deterministic-json {:deterministic_report report
                                                         :latency latency})
                          :encoding "UTF-8"))
                  (result/ok {:report report :latency latency}))))]
        (if (result/err? res)
          {:exit 1
           :out ""
           :err (str (string/join "\n" (map :message (:errors res))) "\n")}
          (let [{:keys [report latency checked?]} (:value res)
                rendered (format-payload (:format opts) report latency)]
            {:exit 0
             :out (if (and checked? (= "human" (:format opts)))
                    (str rendered "\nBenchmark --check: OK (100% semantic recall, deterministic report matched, ledger artifact_hashes verified)\n")
                    rendered)
             :err ""}))))))

(defn -main
  [& args]
  (let [{:keys [exit out err]} (run-cli args)]
    (when (seq out)
      (print out)
      (flush))
    (when (seq err)
      (binding [*out* *err*]
        (print err)
        (flush)))
    (shutdown-agents)
    (System/exit exit)))

(when-not (= "true" (System/getProperty "citena.bench.no-main"))
  (apply -main *command-line-args*))
