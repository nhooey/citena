(ns citena.snapshot
  "Pure offline snapshot refresh gate comparing caller-supplied candidate UTF-8
  bytes for `(source_id, path)` against all pinned citations (or source-level
  default `container` / `output_scope` when zero citations yet reference that
  file) under the effective volatility policy.

  Performs zero filesystem mutation and zero network I/O, reusing
  `citena.source-cache`, `citena.policy`, and `citena.drift`."
  (:require
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.source-cache :as source-cache]
   [medley.core :as medley]))

(def ^:private snapshot-witness-kinds
  #{:web_doc :local_cli})

(defn- witness-summary
  [witness]
  (when (map? witness)
    (select-keys witness [:witness_id :kind :path :visibility :private :copyrighted])))

(defn- citation-effective-path
  [citation source-entry]
  (or (:path citation)
      (:path source-entry)
      (get-in source-entry [:witness :path])))

(defn- level2-kernel-digest
  [level2-val has-container?]
  (if has-container?
    (:container-exact-sha256 level2-val)
    (:scoped-exact-sha256 level2-val)))

(defn- level2-kernel-text
  [level2-val has-container?]
  (if has-container?
    (let [cn (:container-node level2-val)]
      (if (= :html_element (:kind cn))
        (:rendered-text cn)
        (:text cn)))
    (:scoped-text level2-val)))

(defn- extract-baseline-kernel
  [baseline-bytes source-id target-path anchor-spec extraction-pol cache-opts]
  (when (some? baseline-bytes)
    (let [base-cache (source-cache/new-cache cache-opts)
          [_ res] (source-cache/resolve-container-level
                   base-cache source-id target-path baseline-bytes anchor-spec extraction-pol)]
      res)))

(defn- maybe-attach-context-diff
  [item overlay candidate-bytes baseline-bytes source-id target-path cache-opts show-private]
  (if (or (not= :context-drift (:status item))
          (some? (:diff item)))
    item
    (let [anchor-spec {:output_scope (:output_scope overlay)
                       :container (:container overlay)}
          extraction-pol (:extraction_policy overlay)
          has-container? (some? (:container overlay))
          expected-text (or (:pinned_container_text overlay)
                            (when-let [base-res (extract-baseline-kernel
                                                 baseline-bytes source-id target-path
                                                 anchor-spec extraction-pol cache-opts)]
                              (when (result/ok? base-res)
                                (level2-kernel-text (:value base-res) has-container?))))
          cand-res (extract-baseline-kernel
                    candidate-bytes source-id target-path
                    anchor-spec extraction-pol cache-opts)
          actual-text (when (and (some? cand-res) (result/ok? cand-res))
                        (level2-kernel-text (:value cand-res) has-container?))]
      (if (and (string? expected-text) (string? actual-text))
        (let [diff (drift/unified-diff (or target-path source-id) expected-text actual-text)]
          (privacy/redact-diff (assoc item :diff diff) {:show-private show-private}))
        item))))

(defn- load-mounted-baseline-bytes
  [source-store source-id target-path source-entry max-file-bytes]
  (when (and source-store (some? target-path))
    (when-let [raw (source-store source-id target-path source-entry)]
      (let [b-res (markdown/->utf8-bytes raw)]
        (when (result/ok? b-res)
          (let [d-res (markdown/decode-utf8 (:value b-res) {:max-file-bytes max-file-bytes})]
            (when (result/ok? d-res)
              (:value b-res))))))))

(defn- evaluate-zero-citation-snapshot
  [{:keys [source-id target-path source-entry witness snapshot-sha
           source-effective-policy candidate-bytes observed-file-sha
           mounted-baseline-bytes kernel-only? show-private cache-opts
           citations-checked results]}]
  (let [source-outer-churn (:outer_churn source-effective-policy)
        mounted-baseline-sha (when (some? mounted-baseline-bytes)
                               (hash/sha256-bytes mounted-baseline-bytes))
        baseline-file-sha (or snapshot-sha
                              (get-in source-entry [:hashes :file_sha256])
                              mounted-baseline-sha)
        cand-store (fn [sid p _overlay]
                     (when (and (= sid source-id) (= p target-path))
                       candidate-bytes))
        cache0 (source-cache/new-cache cache-opts)
        [cache1 _] (source-cache/load-source cache0 cand-store source-id target-path source-entry)
        base-report (medley/assoc-some {:schema_version 1
                                        :source_id source-id
                                        :outer_churn source-outer-churn
                                        :kernel_only (boolean kernel-only?)
                                        :observed_file_sha256 observed-file-sha
                                        :citations_checked citations-checked
                                        :affected_citation_ids []
                                        :results (vec results)}
                                       :path target-path
                                       :baseline_file_sha256 baseline-file-sha
                                       :witness (when (some? witness) (witness-summary witness)))]
    (if (and (some? baseline-file-sha) (= observed-file-sha baseline-file-sha))
      (let [cache2 (source-cache/record-stat cache1 :short_circuited_file)
            report (assoc base-report
                          :verdict :identical
                          :raw_changed false
                          :kernel_changed false
                          :should_update false
                          :message "Candidate matches baseline file digest"
                          :stats (source-cache/stats cache2))]
        (privacy/redact-provenance report {:show-private show-private}))
      (let [declared-container (:container source-entry)
            effective-container (policy/effective-container declared-container source-effective-policy)
            output-scope (or (:output_scope source-entry) (:output_scope witness))
            has-container? (some? effective-container)
            has-level2? (or has-container? (some? output-scope))]
        (if-not has-level2?
          (let [report (assoc base-report
                              :verdict :kernel-changed
                              :raw_changed true
                              :kernel_changed true
                              :should_update true
                              :message "Source declares no Level 2 container or output_scope boundary for kernel comparison"
                              :stats (source-cache/stats cache1))]
            (privacy/redact-provenance report {:show-private show-private}))
          (let [extraction-pol (policy/extraction-policy declared-container source-effective-policy)
                anchor-spec {:output_scope output-scope :container effective-container}
                [cache2 cand-l2-res] (source-cache/resolve-container-level
                                      cache1 source-id target-path candidate-bytes anchor-spec extraction-pol)
                base-l2-res (extract-baseline-kernel
                             mounted-baseline-bytes source-id target-path anchor-spec extraction-pol cache-opts)
                base-kernel-sha (cond
                                  (and (some? base-l2-res) (result/ok? base-l2-res))
                                  (level2-kernel-digest (:value base-l2-res) has-container?)

                                  (and (nil? mounted-baseline-bytes) (some? (:hashes source-entry)))
                                  (cond
                                    has-container?
                                    (get-in source-entry [:hashes :container_exact_sha256])

                                    (nil? (:span source-entry))
                                    (get-in source-entry [:hashes :quote_sha256])

                                    :else nil)

                                  :else nil)
                cand-kernel-sha (when (result/ok? cand-l2-res)
                                  (level2-kernel-digest (:value cand-l2-res) has-container?))]
            (cond
              (nil? base-kernel-sha)
              (let [report (medley/assoc-some (assoc base-report
                                                     :verdict :kernel-changed
                                                     :raw_changed true
                                                     :kernel_changed true
                                                     :should_update true
                                                     :message "No mounted baseline snapshot kernel available for comparison"
                                                     :stats (source-cache/stats cache2))
                                              :observed_kernel_sha256 cand-kernel-sha)]
                (privacy/redact-provenance report {:show-private show-private}))

              (result/err? cand-l2-res)
              (let [report (assoc base-report
                                  :verdict :kernel-changed
                                  :raw_changed true
                                  :kernel_changed true
                                  :should_update true
                                  :baseline_kernel_sha256 base-kernel-sha
                                  :message (or (-> cand-l2-res :errors first :message)
                                               "Candidate failed Level 2 kernel extraction")
                                  :stats (source-cache/stats cache2))]
                (privacy/redact-provenance report {:show-private show-private}))

              (= base-kernel-sha cand-kernel-sha)
              (let [cache3 (source-cache/record-stat cache2 :short_circuited_container)
                    should-update? (and (not kernel-only?)
                                        (= :report source-outer-churn))
                    report (assoc base-report
                                  :verdict :outer-churn-only
                                  :raw_changed true
                                  :kernel_changed false
                                  :should_update should-update?
                                  :baseline_kernel_sha256 base-kernel-sha
                                  :observed_kernel_sha256 cand-kernel-sha
                                  :message "Outer bytes changed while source Level 2 kernel digest remained identical"
                                  :stats (source-cache/stats cache3))]
                (privacy/redact-provenance report {:show-private show-private}))

              :else
              (let [report (assoc base-report
                                  :verdict :kernel-changed
                                  :raw_changed true
                                  :kernel_changed true
                                  :should_update true
                                  :baseline_kernel_sha256 base-kernel-sha
                                  :observed_kernel_sha256 cand-kernel-sha
                                  :message "Source Level 2 kernel digest changed"
                                  :stats (source-cache/stats cache2))]
                (privacy/redact-provenance report {:show-private show-private})))))))))

(defn check-snapshot
  "Compares caller-supplied `candidate-input` (UTF-8 bytes or string) for
  `(source-id, path)` against all matching citations in `citations` (or the
  source's default `container` / `output_scope` when zero citations reference
  that file) under the effective volatility policy.

  Returns a `citena.result` holding a validated `:citena/SnapshotCheckReport`:
  - `:identical` (`raw_changed: false`, `kernel_changed: false`, `should_update: false`)
  - `:outer-churn-only` (`raw_changed: true`, `kernel_changed: false`,
    `should_update: false` when effective `outer_churn` is `:suppress` or
    `:kernel-only? true`, else `true`)
  - `:kernel-changed` (`raw_changed: true`, `kernel_changed: true`, `should_update: true`)"
  ([project-spec candidate-input]
   (check-snapshot project-spec candidate-input {}))
  ([{:keys [sources citations profiles base-profiles all-profiles]} candidate-input opts]
   (let [limits-cfg (defaults/section :limits)
         privacy-cfg (defaults/section :privacy)
         source-id (:source-id opts)
         kernel-only? (boolean (:kernel-only? opts))
         show-private (true? (if (contains? opts :show-private)
                               (:show-private opts)
                               (:show_private privacy-cfg)))
         max-file-bytes (long (or (:max-file-bytes opts) (:max_file_bytes limits-cfg)))
         max-ast-nodes (or (:max-ast-nodes opts) (:max_ast_nodes limits-cfg))
         max-ignore-span-chars (or (:max-ignore-span-chars opts) (:max_ignore_span_chars limits-cfg))
         parser (or (:parser opts) (commonmark/parser))
         source-store (:source-store opts)
         sources-map (or sources {})]
     (cond
       (not (and (string? source-id) (pos? (count source-id))))
       (result/err :snapshot/missing-source-id
                   "Snapshot check requires a non-empty :source-id"
                   [:source_id])

       (not (contains? sources-map source-id))
       (result/err :snapshot/unknown-source
                   (str "Unknown source_id: " source-id)
                   [:source_id])

       :else
       (let [source-entry (get sources-map source-id)
             witness (:witness source-entry)
             combined-profiles (or all-profiles (policy/combine-profiles base-profiles profiles))
             source-pol-res (policy/resolve-effective-policy
                             {:all-profiles combined-profiles
                              :source-entry source-entry
                              :citation nil
                              :max-ignore-span-chars max-ignore-span-chars})]
         (result/bind
          source-pol-res
          (fn [source-effective-policy]
            (result/bind
             (markdown/->utf8-bytes candidate-input)
             (fn [^bytes candidate-bytes]
               (result/bind
                (markdown/decode-utf8 candidate-bytes {:max-file-bytes max-file-bytes})
                (fn [_decoded]
                  (let [observed-file-sha (hash/sha256-bytes candidate-bytes)
                        source-default-path (or (:path source-entry) (:path witness))
                        explicit-path (:path opts)
                        prelim-path (or explicit-path source-default-path)
                        same-source-cits (filterv #(= source-id (:source_id %)) (or citations []))
                        path-res (if (some? prelim-path)
                                   (result/ok {:target-path prelim-path
                                               :matching (filterv #(= prelim-path (citation-effective-path % source-entry))
                                                                  same-source-cits)})
                                   (let [distinct-paths (vec (distinct (keep #(citation-effective-path % source-entry)
                                                                             same-source-cits)))]
                                     (cond
                                       (> (count distinct-paths) 1)
                                       (result/err :snapshot/ambiguous-path
                                                   (str "Source " source-id " has citations across multiple paths; specify --path")
                                                   [:path])

                                       (= 1 (count distinct-paths))
                                       (result/ok {:target-path (first distinct-paths)
                                                   :matching same-source-cits})

                                       :else
                                       (result/ok {:target-path nil
                                                   :matching same-source-cits}))))]
                    (result/bind
                     path-res
                     (fn [{:keys [target-path matching]}]
                       (let [snapshot-sha (when (contains? snapshot-witness-kinds (:kind witness))
                                            (:snapshot_sha256 witness))
                             cache-opts {:parser parser
                                         :max-file-bytes max-file-bytes
                                         :max-ast-nodes max-ast-nodes
                                         :max-ignore-span-chars max-ignore-span-chars}
                             mounted-baseline-bytes (load-mounted-baseline-bytes
                                                     source-store source-id target-path source-entry max-file-bytes)
                             report-res
                             (if (empty? matching)
                               (result/ok
                                (evaluate-zero-citation-snapshot
                                 {:source-id source-id
                                  :target-path target-path
                                  :source-entry source-entry
                                  :witness witness
                                  :snapshot-sha snapshot-sha
                                  :source-effective-policy source-effective-policy
                                  :candidate-bytes candidate-bytes
                                  :observed-file-sha observed-file-sha
                                  :mounted-baseline-bytes mounted-baseline-bytes
                                  :kernel-only? kernel-only?
                                  :show-private show-private
                                  :cache-opts cache-opts
                                  :citations-checked 0
                                  :results []}))
                               (let [overlay-opts {:all-profiles combined-profiles
                                                   :profiles profiles
                                                   :base-profiles base-profiles
                                                   :max-ignore-span-chars max-ignore-span-chars}
                                     overlays-res (result/collect
                                                   (map #(drift/merge-source-overlay sources-map % overlay-opts)
                                                        matching))]
                                 (result/bind
                                  overlays-res
                                  (fn [overlays]
                                    (let [cand-store (fn [sid p _overlay]
                                                       (when (and (= sid source-id) (= p target-path))
                                                         candidate-bytes))
                                          drift-report (drift/evaluate-drift
                                                        matching
                                                        {:sources sources-map
                                                         :all-profiles combined-profiles
                                                         :profiles profiles
                                                         :base-profiles base-profiles
                                                         :source-store cand-store
                                                         :watch-gaps? false
                                                         :strict? false
                                                         :check-mode :layered
                                                         :no-suppress? false
                                                         :show-private show-private
                                                         :max-ignore-span-chars max-ignore-span-chars
                                                         :parser parser})
                                          raw-items (:results drift-report)]
                                      (if (every? #(= :unanchored (:status %)) raw-items)
                                        (result/ok
                                         (evaluate-zero-citation-snapshot
                                          {:source-id source-id
                                           :target-path target-path
                                           :source-entry source-entry
                                           :witness witness
                                           :snapshot-sha snapshot-sha
                                           :source-effective-policy source-effective-policy
                                           :candidate-bytes candidate-bytes
                                           :observed-file-sha observed-file-sha
                                           :mounted-baseline-bytes mounted-baseline-bytes
                                           :kernel-only? kernel-only?
                                           :show-private show-private
                                           :cache-opts cache-opts
                                           :citations-checked (count matching)
                                           :results raw-items}))
                                        (let [enriched-items
                                              (vec (map (fn [overlay item]
                                                          (maybe-attach-context-diff
                                                           item overlay candidate-bytes mounted-baseline-bytes
                                                           source-id target-path cache-opts show-private))
                                                        overlays
                                                        raw-items))
                                              raw-changed? (boolean
                                                            (or (and (some? snapshot-sha)
                                                                     (not= snapshot-sha observed-file-sha))
                                                                (some (fn [ov]
                                                                        (when-let [pinned-sha (get-in ov [:hashes :file_sha256])]
                                                                          (not= pinned-sha observed-file-sha)))
                                                                      overlays)))
                                              baseline-file-sha (or snapshot-sha
                                                                    (some #(get-in % [:hashes :file_sha256]) overlays)
                                                                    (when (some? mounted-baseline-bytes)
                                                                      (hash/sha256-bytes mounted-baseline-bytes)))
                                              affected-ids
                                              (into []
                                                    (keep-indexed
                                                     (fn [idx [ov item]]
                                                       (let [anchored? (or (some? (:span ov))
                                                                           (some? (:hashes ov)))
                                                             has-verified-l2? (policy/hash-verified-level2-boundary? ov)
                                                             drifted? (contains? #{:context-drift :quote-drift} (:status item))
                                                             unverified-l2-changed? (and raw-changed? anchored? (not has-verified-l2?))]
                                                         (when (or drifted? unverified-l2-changed?)
                                                           (or (:citation_id item)
                                                               (str source-id "#" idx))))))
                                                    (map vector overlays enriched-items))
                                              any-report-outer? (boolean
                                                                 (some #(= :report (get-in % [:effective_policy :outer_churn]))
                                                                       overlays))
                                              effective-outer-churn (if any-report-outer? :report :suppress)
                                              [verdict kernel-changed? should-update? msg]
                                              (cond
                                                (seq affected-ids)
                                                [:kernel-changed true true
                                                 (str (count affected-ids) " citation(s) affected by candidate kernel change")]

                                                (not raw-changed?)
                                                [:identical false false
                                                 "Candidate matches all pinned file digests"]

                                                :else
                                                [:outer-churn-only false
                                                 (and (not kernel-only?) any-report-outer?)
                                                 "Outer bytes changed while all scoped Level 2 kernels remained identical"])
                                              report (medley/assoc-some {:schema_version 1
                                                                         :source_id source-id
                                                                         :verdict verdict
                                                                         :raw_changed raw-changed?
                                                                         :kernel_changed kernel-changed?
                                                                         :should_update should-update?
                                                                         :outer_churn effective-outer-churn
                                                                         :kernel_only kernel-only?
                                                                         :observed_file_sha256 observed-file-sha
                                                                         :citations_checked (count matching)
                                                                         :affected_citation_ids affected-ids
                                                                         :message msg
                                                                         :stats (:stats drift-report)
                                                                         :results enriched-items}
                                                                        :path target-path
                                                                        :baseline_file_sha256 baseline-file-sha
                                                                        :witness (when (some? witness) (witness-summary witness)))]
                                          (result/ok
                                           (privacy/redact-provenance report {:show-private show-private})))))))))]
                         (result/bind
                          report-res
                          #(schema/validate :citena/SnapshotCheckReport %)))))))))))))))))
