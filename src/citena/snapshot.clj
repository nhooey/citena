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
   [citena.parser :as parser]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.source-cache :as source-cache]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(defn- split-normalized-lines
  [^String text]
  (let [norm (-> text
                 (string/replace "\r\n" "\n")
                 (string/replace "\r" "\n"))]
    (if (empty? norm)
      []
      (let [trimmed (if (string/ends-with? norm "\n")
                      (subs norm 0 (dec (count norm)))
                      norm)]
        (vec (string/split trimmed #"\n" -1))))))

(defn extract-excerpt
  "Purely slices candidate upstream UTF-8 bytes or string deterministically
  according to a `:citena/SnapshotDescriptor` or `:citena/SnapshotExcerpt` spec.

  - Verbatim mode (`:mode` nil or `:verbatim`, no `:excerpt`): returns the exact
    raw UTF-8 bytes with `:sha256` equal to `:upstream_sha256`.
  - Excerpt mode (`:lines [start end]` inclusive 1-based line range with CRLF/CR
    normalized to LF, or `:container` delegated through
    `citena.parser/extract-container-for`): returns `{:bytes :text :sha256 :upstream_sha256 :mode}`."
  ([upstream-input spec]
   (extract-excerpt upstream-input spec {}))
  ([upstream-input spec opts]
   (let [limits-cfg (defaults/section :limits)
         max-file-bytes (long (or (:max-file-bytes opts) (:max_file_bytes limits-cfg)))
         max-ast-nodes (or (:max-ast-nodes opts) (:max_ast_nodes limits-cfg))
         parsers (parser/resolve-parsers opts)
         excerpt-spec (cond
                        (and (map? spec) (contains? spec :excerpt)) (:excerpt spec)
                        (and (map? spec) (or (contains? spec :lines) (contains? spec :container))) spec
                        :else nil)
         mode (cond
                (some? excerpt-spec) :excerpt
                (and (map? spec) (some? (:mode spec))) (:mode spec)
                :else :verbatim)]
     (result/let-ok [{:keys [^bytes raw-bytes text]}
                     (utf8/decode-input upstream-input {:max-file-bytes max-file-bytes})
                     :let [upstream-sha (hash/sha256-bytes raw-bytes)]]
       (cond
         (= :verbatim mode)
         (result/ok {:bytes raw-bytes
                     :text text
                     :sha256 upstream-sha
                     :upstream_sha256 upstream-sha
                     :mode :verbatim})

         (nil? excerpt-spec)
         (result/err :snapshot/missing-excerpt
                     "Snapshot mode 'excerpt' requires an excerpt spec (lines or container)"
                     [:snapshot :excerpt])

         :else
         (result/bind
          (schema/validate :citena/SnapshotExcerpt excerpt-spec)
          (fn [valid-ex]
            (cond
              (contains? valid-ex :lines)
              (let [[start-line end-line] (:lines valid-ex)
                    lines (split-normalized-lines text)
                    total (count lines)]
                (if (> end-line total)
                  (result/err :snapshot/excerpt-out-of-bounds
                              (str "Excerpt line range [" start-line ", " end-line
                                   "] exceeds document line count (" total ")")
                              [:snapshot :excerpt :lines])
                  (let [sliced (str (string/join "\n" (subvec lines (dec start-line) end-line)) "\n")
                        ^bytes sliced-bytes (.getBytes sliced StandardCharsets/UTF_8)]
                    (result/ok {:bytes sliced-bytes
                                :text sliced
                                :sha256 (hash/sha256-bytes sliced-bytes)
                                :upstream_sha256 upstream-sha
                                :mode :excerpt}))))

              (contains? valid-ex :container)
              (result/let-ok [node (parser/extract-container-for
                                    parsers
                                    (:container valid-ex)
                                    raw-bytes
                                    {:max-file-bytes max-file-bytes
                                     :max-ast-nodes max-ast-nodes})]
                (let [^bytes bs (or (:raw-bytes node)
                                    (.getBytes ^String (:text node) StandardCharsets/UTF_8))]
                  (result/ok {:bytes bs
                              :text (String. bs StandardCharsets/UTF_8)
                              :sha256 (hash/sha256-bytes bs)
                              :upstream_sha256 upstream-sha
                              :mode :excerpt})))

              :else
              (result/err :snapshot/invalid-excerpt
                          "Snapshot excerpt must specify lines or container"
                          [:snapshot :excerpt])))))))))

(defn- citation-effective-path
  [citation source-entry]
  (or (:path citation)
      (:path source-entry)
      (get-in source-entry [:witness :path])
      (get-in source-entry [:snapshot :path])))

(defn- level2-kernel-digest
  [level2-val has-container?]
  (if has-container?
    (:container-exact-sha256 level2-val)
    (:scoped-exact-sha256 level2-val)))

(defn- level2-kernel-text
  [level2-val has-container?]
  (if has-container?
    (let [cn (:container-node level2-val)]
      (if (= :css (:kind cn))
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
  (if (or (not= :context_drift (:status item))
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
    (when-let [raw (source-cache/fetch-source source-store {:source-id source-id
                                                            :path target-path
                                                            :overlay source-entry})]
      (let [b-res (utf8/->utf8-bytes raw)]
        (when (result/ok? b-res)
          (let [d-res (utf8/decode-utf8 (:value b-res) {:max-file-bytes max-file-bytes})]
            (when (result/ok? d-res)
              (:value b-res))))))))

(defn- evaluate-zero-citation-snapshot
  [{:keys [source-id target-path source-entry witness snapshot-sha
           source-effective-policy candidate-bytes observed-file-sha
           mounted-baseline-bytes kernel-only? show-private cache-opts
           cand-store citations-checked results]}]
  (let [source-outer-churn (:outer_churn source-effective-policy)
        mounted-baseline-sha (when (some? mounted-baseline-bytes)
                               (hash/sha256-bytes mounted-baseline-bytes))
        baseline-file-sha (or snapshot-sha
                              (get-in source-entry [:hashes :file_sha256])
                              mounted-baseline-sha)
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
                                       :witness (when (some? witness) (privacy/witness-summary witness)))
        finish-report (fn [verdict raw-changed? kernel-changed? should-update? msg stats-cache
                           & {:keys [baseline-kernel observed-kernel]}]
                        (-> (medley/assoc-some (assoc base-report
                                                      :verdict verdict
                                                      :raw_changed raw-changed?
                                                      :kernel_changed kernel-changed?
                                                      :should_update should-update?
                                                      :message msg
                                                      :stats (source-cache/stats stats-cache))
                                               :baseline_kernel_sha256 baseline-kernel
                                               :observed_kernel_sha256 observed-kernel)
                            (privacy/redact-provenance {:show-private show-private})))]
    (if (and (some? baseline-file-sha) (= observed-file-sha baseline-file-sha))
      (finish-report :identical false false false
                     "Candidate matches baseline file digest"
                     (source-cache/record-stat cache1 :short_circuited_file))
      (let [declared-container (:container source-entry)
            effective-container (policy/effective-container declared-container source-effective-policy)
            output-scope (:output_scope source-entry)
            has-container? (some? effective-container)
            has-level2? (or has-container? (some? output-scope))
            thread-snapshot? (boolean (provider/thread-snapshot-provider? source-entry cache-opts))]
        (cond
          (and (not has-level2?) thread-snapshot?)
          (let [ts-opts (assoc cache-opts :projection-mode :thread-snapshot)
                cand-proj (provider/project-source source-entry candidate-bytes ts-opts)
                base-proj (when (some? mounted-baseline-bytes)
                            (provider/project-source source-entry mounted-baseline-bytes ts-opts))
                base-kernel-sha (cond
                                  (and (some? base-proj) (result/ok? base-proj))
                                  (hash/sha256-bytes (:bytes (:value base-proj)))

                                  (and (nil? mounted-baseline-bytes) (some? (:hashes source-entry)))
                                  (get-in source-entry [:hashes :container_exact_sha256])

                                  :else nil)
                cand-kernel-sha (when (result/ok? cand-proj)
                                  (hash/sha256-bytes (:bytes (:value cand-proj))))]
            (cond
              (nil? base-kernel-sha)
              (finish-report :kernel_changed true true true
                             "No mounted baseline thread snapshot available for kernel comparison"
                             cache1
                             :observed-kernel cand-kernel-sha)

              (result/err? cand-proj)
              (finish-report :kernel_changed true true true
                             (or (-> cand-proj :errors first :message)
                                 "Candidate failed canonical thread snapshot normalization")
                             cache1
                             :baseline-kernel base-kernel-sha)

              (= base-kernel-sha cand-kernel-sha)
              (finish-report :outer_churn_only true false
                             (and (not kernel-only?) (= :report source-outer-churn))
                             "Outer bytes changed while canonical thread snapshot kernel remained identical"
                             (source-cache/record-stat cache1 :short_circuited_container)
                             :baseline-kernel base-kernel-sha
                             :observed-kernel cand-kernel-sha)

              :else
              (finish-report :kernel_changed true true true
                             "Canonical thread snapshot kernel changed"
                             cache1
                             :baseline-kernel base-kernel-sha
                             :observed-kernel cand-kernel-sha)))

          (not has-level2?)
          (finish-report :kernel_changed true true true
                         "Source declares no Level 2 container or output_scope boundary for kernel comparison"
                         cache1)

          :else
          (let [extraction-pol (policy/extraction-policy declared-container source-effective-policy)
                anchor-spec {:output_scope output-scope :container effective-container}
                project-for-l2? (provider/should-project-overlay? source-entry cache-opts)
                cand-proj-res (if project-for-l2?
                                (provider/project-source source-entry candidate-bytes cache-opts)
                                (result/ok {:bytes candidate-bytes}))
                base-proj-res (when (some? mounted-baseline-bytes)
                                (if project-for-l2?
                                  (provider/project-source source-entry mounted-baseline-bytes cache-opts)
                                  (result/ok {:bytes mounted-baseline-bytes})))
                [cache2 cand-l2-res] (if (result/err? cand-proj-res)
                                       [cache1 cand-proj-res]
                                       (source-cache/resolve-container-level
                                        cache1 source-id target-path (:bytes (:value cand-proj-res))
                                        anchor-spec extraction-pol))
                base-l2-res (when (and (some? base-proj-res) (result/ok? base-proj-res))
                              (extract-baseline-kernel
                               (:bytes (:value base-proj-res)) source-id target-path
                               anchor-spec extraction-pol cache-opts))
                base-kernel-sha (cond
                                  (and (some? base-l2-res) (result/ok? base-l2-res))
                                  (level2-kernel-digest (:value base-l2-res) has-container?)

                                  (and (nil? mounted-baseline-bytes) (some? (:hashes source-entry)))
                                  (cond
                                    has-container?
                                    (get-in source-entry [:hashes :container_exact_sha256])

                                    (nil? (or (:span source-entry)
                                              (get-in source-entry [:container :refinedBy])))
                                    (get-in source-entry [:hashes :quote_sha256])

                                    :else nil)

                                  :else nil)
                cand-kernel-sha (when (result/ok? cand-l2-res)
                                  (level2-kernel-digest (:value cand-l2-res) has-container?))]
            (cond
              (nil? base-kernel-sha)
              (finish-report :kernel_changed true true true
                             "No mounted baseline snapshot kernel available for comparison"
                             cache2
                             :observed-kernel cand-kernel-sha)

              (result/err? cand-l2-res)
              (finish-report :kernel_changed true true true
                             (or (-> cand-l2-res :errors first :message)
                                 "Candidate failed Level 2 kernel extraction")
                             cache2
                             :baseline-kernel base-kernel-sha)

              (= base-kernel-sha cand-kernel-sha)
              (finish-report :outer_churn_only true false
                             (and (not kernel-only?) (= :report source-outer-churn))
                             "Outer bytes changed while source Level 2 kernel digest remained identical"
                             (source-cache/record-stat cache2 :short_circuited_container)
                             :baseline-kernel base-kernel-sha
                             :observed-kernel cand-kernel-sha)

              :else
              (finish-report :kernel_changed true true true
                             "Source Level 2 kernel digest changed"
                             cache2
                             :baseline-kernel base-kernel-sha
                             :observed-kernel cand-kernel-sha))))))))

(defn- resolve-ancestry-fields
  [witness opts]
  (let [raw-status (:ancestry-status opts)
        ancestry-status (if (string? raw-status) (keyword raw-status) raw-status)
        observed-rev (:observed-rev opts)
        previous-rev (or (:previous-rev opts)
                         (when (or (some? observed-rev) (some? ancestry-status))
                           (:rev witness)))]
    (medley/assoc-some {}
                       :ancestry_status ancestry-status
                       :previous_rev previous-rev
                       :observed_rev observed-rev)))

(defn check-snapshot
  "Compares caller-supplied `candidate-input` (UTF-8 bytes or string) for
  `(source-id, path)` against all matching citations in `citations` (or the
  source's default `container` / `output_scope` when zero citations reference
  that file) under the effective volatility policy.

  Returns a `citena.result` holding a validated `:citena/SnapshotCheckReport`:
  - `:identical` (`raw_changed: false`, `kernel_changed: false`, `should_update: false`)
  - `:outer_churn_only` (`raw_changed: true`, `kernel_changed: false`,
    `should_update: false` when effective `outer_churn` is `:suppress` or
    `:kernel-only? true`, else `true`)
  - `:kernel_changed` (`raw_changed: true`, `kernel_changed: true`, `should_update: true`)"
  ([project-spec candidate-input]
   (check-snapshot project-spec candidate-input {}))
  ([{:keys [sources citations profiles base-profiles all-profiles]} candidate-input opts]
   (let [limits-cfg (defaults/section :limits)
         source-id (:source-id opts)
         kernel-only? (boolean (:kernel-only? opts))
         show-private (privacy/show-private? opts)
         max-file-bytes (long (or (:max-file-bytes opts) (:max_file_bytes limits-cfg)))
         max-ast-nodes (or (:max-ast-nodes opts) (:max_ast_nodes limits-cfg))
         max-ignore-span-chars (or (:max-ignore-span-chars opts) (:max_ignore_span_chars limits-cfg))
         parsers (parser/resolve-parsers opts)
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
             raw-witness (:witness source-entry)
             witness (if (and (map? raw-witness) (not (contains? raw-witness :witness_id)))
                       (assoc raw-witness :witness_id source-id)
                       raw-witness)
             combined-profiles (or all-profiles (policy/combine-profiles base-profiles profiles))]
         (result/let-ok [source-effective-policy
                         (policy/resolve-effective-policy
                          {:all-profiles combined-profiles
                           :source-entry source-entry
                           :citation nil
                           :max-ignore-span-chars max-ignore-span-chars})
                         {:keys [^bytes raw-bytes]}
                         (utf8/decode-input candidate-input {:max-file-bytes max-file-bytes})
                         {:keys [^bytes candidate-bytes]}
                         (if (and (= :excerpt (get-in source-entry [:snapshot :mode]))
                                  (some? (get-in source-entry [:snapshot :excerpt])))
                           (result/map-ok
                            (extract-excerpt raw-bytes
                                             (:snapshot source-entry)
                                             {:parsers parsers
                                              :max-file-bytes max-file-bytes
                                              :max-ast-nodes max-ast-nodes})
                            (fn [{:keys [bytes]}]
                              {:candidate-bytes bytes}))
                           (result/ok {:candidate-bytes raw-bytes}))
                         :let [observed-file-sha (hash/sha256-bytes candidate-bytes)
                               source-default-path (or (:path source-entry)
                                                       (:path witness)
                                                       (get-in source-entry [:snapshot :path]))
                               prelim-path (or (:path opts) source-default-path)
                               same-source-cits (filterv #(= source-id (:source_id %)) (or citations []))]
                         {:keys [target-path matching]}
                         (if (some? prelim-path)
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
                                           :matching same-source-cits}))))
                         :let [snapshot-sha (get-in source-entry [:snapshot :sha256])
                               provider-opts (select-keys opts [:providers :user-providers :project-providers :source-providers])
                               cache-opts (merge {:parsers parsers
                                                  :max-file-bytes max-file-bytes
                                                  :max-ast-nodes max-ast-nodes
                                                  :max-ignore-span-chars max-ignore-span-chars}
                                                 provider-opts)
                               mounted-baseline-bytes (load-mounted-baseline-bytes
                                                       source-store source-id target-path source-entry max-file-bytes)
                               cand-store (fn [{sid :source-id p :path}]
                                            (when (and (= sid source-id) (= p target-path))
                                              candidate-bytes))
                               zero-cit-base {:source-id source-id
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
                                              :cand-store cand-store}]
                         report
                         (if (empty? matching)
                           (result/ok
                            (evaluate-zero-citation-snapshot
                             (assoc zero-cit-base :citations-checked 0 :results [])))
                           (let [overlay-opts {:all-profiles combined-profiles
                                               :profiles profiles
                                               :base-profiles base-profiles
                                               :max-ignore-span-chars max-ignore-span-chars}]
                             (result/let-ok [overlays (result/collect
                                                       (map #(drift/merge-source-overlay sources-map % overlay-opts)
                                                            matching))]
                               (let [drift-report (drift/evaluate-drift
                                                   matching
                                                   (merge {:sources sources-map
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
                                                           :parsers parsers}
                                                          provider-opts))
                                     raw-items (:results drift-report)]
                                 (if (every? #(= :unanchored (:status %)) raw-items)
                                   (result/ok
                                    (evaluate-zero-citation-snapshot
                                     (assoc zero-cit-base
                                            :citations-checked (count matching)
                                            :results raw-items)))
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
                                                        drifted? (contains? #{:context_drift :quote_drift} (:status item))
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
                                           [:kernel_changed true true
                                            (str (count affected-ids) " citation(s) affected by candidate kernel change")]

                                           (not raw-changed?)
                                           [:identical false false
                                            "Candidate matches all pinned file digests"]

                                           :else
                                           [:outer_churn_only false
                                            (and (not kernel-only?) any-report-outer?)
                                            "Outer bytes changed while all scoped Level 2 kernels remained identical"])
                                         built (medley/assoc-some {:schema_version 1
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
                                                                  :witness (when (some? witness) (privacy/witness-summary witness)))]
                                     (result/ok
                                      (privacy/redact-provenance built {:show-private show-private}))))))))]
           (schema/validate :citena/SnapshotCheckReport
                            (merge report (resolve-ancestry-fields witness opts)))))))))
