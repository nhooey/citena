(ns citena.drift
  "Strictly deterministic 4-state drift classifier, rejected-passage revision
  detector, `:watch` gap checker, and unified diff generator.

  This namespace operates strictly offline over a caller-supplied
  `:source-store` function and never imports or invokes fuzzy recovery
  (`citena.recovery`)."
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.markdown.commonmark :as commonmark]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.source-cache :as source-cache]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (com.github.difflib DiffUtils UnifiedDiffUtils)
   (java.nio.charset StandardCharsets)
   (java.nio.file FileSystems Path PathMatcher)
   (java.util.regex PatternSyntaxException)))

(def classification-table
  "Maps `[file-match? container-exact-match? container-norm-match? quote-match?]`
  to `{:status :reason :rewrap_only}`."
  {[true  true  true  true]  {:status :fresh          :reason :unchanged     :rewrap_only false}
   [false true  true  true]  {:status :ambient-update :reason :ambient-edit  :rewrap_only false}
   [true  false true  true]  {:status :context-drift  :reason :rewrap-only   :rewrap_only true}
   [false false true  true]  {:status :context-drift  :reason :rewrap-only   :rewrap_only true}
   [true  false false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [false false false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [true  true  false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [false true  false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [true  true  true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false true  true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [true  false true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false false true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [true  false false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false false false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [true  true  false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false true  false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}})

(def ^:private non-local-witness-kinds
  #{:web_doc :local_cli :experiment :bibliographic})

(def ^:private snapshot-witness-kinds
  #{:web_doc :local_cli})

(def ^:private anchor-error->reason
  {:anchor/missing-container :missing-container
   :anchor/ambiguous-container :ambiguous-container
   :anchor/missing-span :missing-span
   :anchor/ambiguous-span :ambiguous-span
   :anchor/border-mismatch :border-mismatch
   :anchor/unsupported-container :invalid-anchor
   :anchor/invalid-container :invalid-anchor
   :anchor/invalid-span :invalid-anchor
   :anchor/invalid-match-mode :invalid-anchor
   :policy/ignore-span-max-chars-exceeded :invalid-anchor
   :html/ast-too-large :invalid-anchor
   :html/file-too-large :invalid-anchor
   :html/invalid-utf8 :missing-file
   :html/invalid-input :invalid-anchor
   :markdown/file-too-large :invalid-anchor
   :markdown/invalid-utf8 :missing-file
   :markdown/invalid-input :invalid-anchor
   :scope/missing-border :missing-span
   :scope/ambiguous-border :ambiguous-span
   :scope/border-mismatch :border-mismatch
   :scope/invalid-scope :invalid-anchor
   :scope/invalid-json :invalid-anchor
   :scope/invalid-json-pointer :invalid-anchor
   :scope/json-pointer-not-found :invalid-anchor
   :scope/column-out-of-range :invalid-anchor
   :scope/missing-header-row :invalid-anchor
   :scope/missing-header-column :invalid-anchor
   :scope/duplicate-header-column :invalid-anchor
   :scope/row-not-found :invalid-anchor
   :scope/empty-projection :invalid-anchor})

(defn classify-hashes
  "Pure lookup into `classification-table` for the 4-boolean hash match tuple."
  [file-match? container-exact-match? container-norm-match? quote-match?]
  (get classification-table
       [(boolean file-match?)
        (boolean container-exact-match?)
        (boolean container-norm-match?)
        (boolean quote-match?)]))

(defn unified-diff
  "Builds a unified diff map using `io.github.java-diff-utils/java-diff-utils`."
  [label expected-text actual-text]
  (let [orig-str (or expected-text "")
        new-str (or actual-text "")
        orig-lines (vec (string/split orig-str #"\r?\n" -1))
        new-lines (vec (string/split new-str #"\r?\n" -1))
        patch (DiffUtils/diff orig-lines new-lines)
        safe-label (or label "document")
        diff-lines (vec (UnifiedDiffUtils/generateUnifiedDiff
                         (str "pinned/" safe-label)
                         (str "current/" safe-label)
                         orig-lines
                         patch
                         3))]
    {:expected orig-str
     :actual new-str
     :diff (string/join "\n" diff-lines)
     :lines diff-lines}))

(defn- resolve-check-mode
  [cfg opts default-mode]
  (cond
    (true? (:full-audit opts)) :full
    (some? (:check-mode opts)) (keyword (:check-mode opts))
    (some? default-mode) default-mode
    :else (keyword (or (:check_mode cfg) :layered))))

(defn- resolve-drift-opts
  ([opts]
   (resolve-drift-opts opts nil))
  ([opts default-check-mode]
   (let [cfg (defaults/section :drift)
         limits-cfg (defaults/section :limits)
         privacy-cfg (defaults/section :privacy)
         raw-fail-on (if (contains? opts :fail-on)
                       (:fail-on opts)
                       (:fail_on cfg))
         base-profiles (:base-profiles opts)
         catalog-profiles (:profiles opts)
         all-profiles (or (:all-profiles opts)
                          (policy/combine-profiles base-profiles catalog-profiles))]
     {:strict? (boolean (if (contains? opts :strict?)
                          (:strict? opts)
                          (:strict cfg)))
      :fail-on (into #{} (map keyword) raw-fail-on)
      :watch-gaps? (boolean (if (contains? opts :watch-gaps?)
                              (:watch-gaps? opts)
                              (:watch_gaps cfg)))
      :show-private (true? (if (contains? opts :show-private)
                             (:show-private opts)
                             (:show_private privacy-cfg)))
      :no-suppress? (boolean (:no-suppress? opts))
      :check-mode (resolve-check-mode cfg opts default-check-mode)
      :max-ignore-span-chars (or (:max-ignore-span-chars opts)
                                 (:max_ignore_span_chars limits-cfg))
      :profiles catalog-profiles
      :base-profiles base-profiles
      :all-profiles all-profiles
      :parser (or (:parser opts) (commonmark/parser))})))

(defn merge-source-overlay
  "Resolves a citation map against an optional `sources` catalog map
  (`source_id` -> entry) and optional volatility profile options, merging
  claim-level `:path`, `:output_scope`, `:container`, `:span`, `:hashes`, and
  `:check_policy` overlays over base source defaults and applying effective
  HTML DOM exclusions."
  ([sources-map citation]
   (merge-source-overlay sources-map citation {}))
  ([sources-map citation opts]
   (let [source-id (:source_id citation)
         entry (get sources-map source-id)]
     (if (and (some? sources-map) (nil? entry))
       (result/err :drift/source-missing
                   (str "Unknown source_id: " source-id)
                   [:source_id])
       (let [policy-res (policy/resolve-effective-policy
                         {:all-profiles (:all-profiles opts)
                          :profiles (:profiles opts)
                          :base-profiles (:base-profiles opts)
                          :source-entry entry
                          :citation citation
                          :max-ignore-span-chars (:max-ignore-span-chars opts)})]
         (if (result/err? policy-res)
           policy-res
           (let [effective-policy (:value policy-res)
                 witness (:witness entry)
                 merged-path (or (:path citation)
                                 (:path entry)
                                 (:path witness))
                 merged-output-scope (cond
                                       (contains? citation :output_scope) (:output_scope citation)
                                       (contains? entry :output_scope) (:output_scope entry)
                                       :else (:output_scope witness))
                 declared-container (if (contains? citation :container)
                                      (:container citation)
                                      (:container entry))
                 effective-container (policy/effective-container declared-container effective-policy)
                 extraction-pol (policy/extraction-policy declared-container effective-policy)
                 merged-span (if (contains? citation :span)
                               (:span citation)
                               (:span entry))
                 merged-hashes (if (contains? citation :hashes)
                                 (:hashes citation)
                                 (:hashes entry))]
             (result/ok
              (medley/assoc-some {:source_id source-id
                                  :disposition (:disposition citation)
                                  :citation_id (:citation_id citation)
                                  :pinned_text (:pinned_text citation)
                                  :pinned_container_text (:pinned_container_text citation)
                                  :effective_policy effective-policy
                                  :extraction_policy extraction-pol}
                                 :witness witness
                                 :path merged-path
                                 :output_scope merged-output-scope
                                 :declared_container declared-container
                                 :container effective-container
                                 :span merged-span
                                 :hashes merged-hashes)))))))))

(defn- apply-outer-churn-policy
  [{:keys [status] :as classification} {:keys [effective_policy] :as overlay} {:keys [no-suppress?]}]
  (let [suppress? (and (= :ambient-update status)
                       (policy/hash-verified-level2-boundary? overlay)
                       (not no-suppress?)
                       (= :suppress (:outer_churn effective_policy)))]
    (if suppress?
      {:status :fresh
       :reason :outer-churn-suppressed
       :rewrap_only false
       :outer_churn_suppressed true}
      classification)))

(defn- failed-item?
  [status outer-churn-suppressed? {:keys [strict? fail-on]}]
  (if outer-churn-suppressed?
    false
    (boolean (or (contains? fail-on status)
                 (and strict? (= status :context-drift))))))

(defn- rejected-alert?
  [disposition status]
  (boolean (and (= disposition :rejected)
                (#{:context-drift :quote-drift} status))))

(defn- maybe-redact-item
  [item show-private]
  (privacy/redact-diff item {:show-private show-private}))

(defn- witness-summary
  [witness]
  (when (map? witness)
    (select-keys witness [:witness_id :kind :path :visibility :private :copyrighted])))

(defn- build-drift-item
  [{:keys [citation_id source_id path disposition witness whole-file?
           status reason evaluated-to short-circuited? outer-churn-suppressed? rewrap-only?
           message pinned-hashes observed-hashes diff]}
   {:keys [show-private] :as opts}]
  (let [suppressed? (true? outer-churn-suppressed?)
        base (medley/assoc-some {:source_id source_id
                                 :status status
                                 :reason reason
                                 :evaluated_to (or evaluated-to :none)
                                 :short_circuited (boolean short-circuited?)
                                 :failed (failed-item? status suppressed? opts)}
                                :citation_id citation_id
                                :path path
                                :disposition disposition
                                :witness (when (some? witness) (witness-summary witness))
                                :outer_churn_suppressed (when suppressed? true)
                                :rewrap_only rewrap-only?
                                :whole_file whole-file?
                                :rejected_alert (when (rejected-alert? disposition status) true)
                                :message message
                                :pinned_hashes pinned-hashes
                                :observed_hashes (when (seq observed-hashes) observed-hashes)
                                :diff diff)]
    (maybe-redact-item base show-private)))

(defn- expected-text-for-diff
  [overlay]
  (or (:pinned_container_text overlay)
      (:pinned_text overlay)
      (get-in overlay [:span :exact])
      ""))

(def ^:private redacted-anchor-messages
  {:missing-container "Anchor container not found"
   :ambiguous-container "Anchor container matched multiple candidates"
   :missing-span "Anchor span not found"
   :ambiguous-span "Anchor span matched multiple occurrences"
   :border-mismatch "Anchor span borders did not match"
   :invalid-anchor "Anchor specification is invalid"})

(defn- private-redacted?
  [overlay opts]
  (and (not (:show-private opts))
       (privacy/private-witness? (:witness overlay))))

(defn- validate-pinned-hashes
  [hashes has-container?]
  (cond
    (not (map? hashes))
    (result/err :anchor/invalid-anchor "Citation anchor :hashes must be a map" [:hashes])

    (not (and (string? (:file_sha256 hashes)) (pos? (count (:file_sha256 hashes)))))
    (result/err :anchor/invalid-anchor "Citation anchor :hashes is missing :file_sha256" [:hashes :file_sha256])

    (not (and (string? (:quote_sha256 hashes)) (pos? (count (:quote_sha256 hashes)))))
    (result/err :anchor/invalid-anchor "Citation anchor :hashes is missing :quote_sha256" [:hashes :quote_sha256])

    :else
    (let [has-exact? (contains? hashes :container_exact_sha256)
          has-norm? (contains? hashes :container_norm_sha256)]
      (cond
        (not= has-exact? has-norm?)
        (result/err :anchor/invalid-anchor
                    "container_exact_sha256 and container_norm_sha256 must either both be present or both be omitted"
                    [:hashes])

        (and has-container? (not has-exact?))
        (result/err :anchor/invalid-anchor
                    "Anchors with a container must include both container_exact_sha256 and container_norm_sha256"
                    [:hashes])

        (and (not has-container?) has-exact?)
        (result/err :anchor/invalid-anchor
                    "Whole-file anchors without a container must omit container_exact_sha256 and container_norm_sha256"
                    [:hashes])

        :else
        (result/ok hashes)))))

(defn- evaluate-unanchored-non-local
  [cache overlay common source-store snapshot-capable? snapshot-sha redact? opts]
  (let [{:keys [source_id path witness]} overlay
        witness-kind (:kind witness)
        [cache1 src-entry] (source-cache/load-source cache source-store source_id path overlay)]
    (cond
      (= :missing (:status src-entry))
      (let [reason (if (or snapshot-capable? (some? path) (some? snapshot-sha))
                     :no-local-snapshot
                     :unanchored-witness)]
        [cache1
         (build-drift-item
          (merge common
                 {:status :unanchored
                  :reason reason
                  :evaluated-to :none
                  :short-circuited? false
                  :message (if (= reason :no-local-snapshot)
                             (str "No local snapshot mounted for " (name witness-kind) " witness " source_id)
                             (str "Unanchored " (name witness-kind) " witness " source_id))})
          opts)])

      (some? snapshot-sha)
      (if (= :invalid-input (:status src-entry))
        [cache1
         (build-drift-item
          (merge common
                 {:whole-file? true
                  :status :quote-drift
                  :reason :missing-file
                  :evaluated-to :none
                  :short-circuited? false
                  :message (if redact?
                             "Source document encoding is invalid"
                             (get-in src-entry [:error :message]))})
          opts)]
        (let [observed-file-sha (:file-sha256 src-entry)]
          (if (= snapshot-sha observed-file-sha)
            [cache1
             (build-drift-item
              (merge common
                     {:whole-file? true
                      :status :fresh
                      :reason :unchanged
                      :evaluated-to :file
                      :short-circuited? false
                      :rewrap-only? false
                      :observed-hashes {:file_sha256 observed-file-sha}})
              opts)]
            [cache1
             (build-drift-item
              (merge common
                     {:whole-file? true
                      :status :quote-drift
                      :reason :snapshot-mismatch
                      :evaluated-to :file
                      :short-circuited? false
                      :rewrap-only? false
                      :message (if redact?
                                 (str "Snapshot digest mismatch for " source_id)
                                 (str "Snapshot digest mismatch for " source_id (when path (str ":" path))))
                      :observed-hashes {:file_sha256 observed-file-sha}})
              opts)])))

      :else
      [cache1
       (build-drift-item
        (merge common
               {:status :unanchored
                :reason :unanchored-witness
                :evaluated-to :none
                :short-circuited? false
                :message (str "Mounted " (name witness-kind) " witness " source_id
                              " has neither snapshot_sha256 nor local anchor hashes")})
        opts)])))

(defn- actual-text-for-level2-failure
  [cache source_id path ^bytes raw-bytes decoded-res output-scope container]
  (let [[cache1 scope-res] (if (some? output-scope)
                             (source-cache/project-scope cache source_id path raw-bytes output-scope)
                             [cache (result/ok nil)])
        scoped-text (when (result/ok? scope-res) (:text (:value scope-res)))
        ^bytes effective-bytes (if (some? scoped-text)
                                 (.getBytes ^String scoped-text StandardCharsets/UTF_8)
                                 raw-bytes)]
    (if (= :html_element (:kind container))
      (let [[cache2 html-text] (source-cache/render-html-doc-text cache1 source_id path effective-bytes output-scope)]
        [cache2 (or html-text scoped-text (result/unwrap-or decoded-res ""))])
      [cache1 (or scoped-text (result/unwrap-or decoded-res ""))])))

(defn- level2-exact-short-circuit-sound?
  [container output-scope span match-mode]
  (let [has-container? (some? container)
        html-container? (and (map? container) (= :html_element (:kind container)))]
    (cond
      html-container? true
      has-container? (= :raw_markdown match-mode)
      (and (some? output-scope) (nil? span)) true
      :else false)))

(defn- evaluate-resolved-overlay
  [cache overlay source-store opts]
  (let [{:keys [source_id path output_scope container span hashes witness extraction_policy]} overlay
        witness-kind (:kind witness)
        non-local? (contains? non-local-witness-kinds witness-kind)
        snapshot-capable? (contains? snapshot-witness-kinds witness-kind)
        snapshot-sha (when snapshot-capable? (:snapshot_sha256 witness))
        has-output-scope? (some? output_scope)
        has-container? (some? container)
        has-span? (some? span)
        has-hashes? (some? hashes)
        has-anchor? (and has-hashes? (or has-span? has-output-scope?))
        partial-anchor? (or (and has-container? (not has-anchor?))
                            (and has-span? (not has-hashes?))
                            (and has-hashes? (not has-span?) (not has-output-scope?)))
        whole-file? (nil? container)
        common (select-keys overlay [:citation_id :source_id :path :disposition :witness])
        redact? (private-redacted? overlay opts)
        layered? (= :layered (:check-mode opts))]
    (cond
      (and non-local? (not has-anchor?) (not partial-anchor?))
      (evaluate-unanchored-non-local cache overlay common source-store snapshot-capable? snapshot-sha redact? opts)

      (and non-local? partial-anchor?)
      [cache
       (build-drift-item
        (merge common
               {:whole-file? whole-file?
                :status :quote-drift
                :reason :invalid-anchor
                :evaluated-to :none
                :short-circuited? false
                :message (cond
                           (and (nil? span) (nil? output_scope))
                           "Citation anchor is missing required :span selector"
                           (nil? hashes) "Citation anchor is missing required :hashes"
                           :else "Citation anchor specification is incomplete")
                :pinned-hashes hashes})
        opts)]

      :else
      (let [[cache1 src-entry] (source-cache/load-source cache source-store source_id path overlay)]
        (cond
          (= :missing (:status src-entry))
          [cache1
           (build-drift-item
            (merge common
                   {:whole-file? whole-file?
                    :status :quote-drift
                    :reason :missing-file
                    :evaluated-to :none
                    :short-circuited? false
                    :message (if redact?
                               (str "Source document unavailable for " source_id)
                               (str "Source document unavailable for " source_id (when path (str ":" path))))
                    :pinned-hashes hashes})
            opts)]

          (= :invalid-input (:status src-entry))
          [cache1
           (build-drift-item
            (merge common
                   {:whole-file? whole-file?
                    :status :quote-drift
                    :reason :missing-file
                    :evaluated-to :none
                    :short-circuited? false
                    :message (if redact?
                               "Source document encoding is invalid"
                               (get-in src-entry [:error :message]))
                    :pinned-hashes hashes})
            opts)]

          (and (nil? span) (nil? output_scope))
          [cache1
           (build-drift-item
            (merge common
                   {:whole-file? whole-file?
                    :status :quote-drift
                    :reason :invalid-anchor
                    :evaluated-to :none
                    :short-circuited? false
                    :message "Citation anchor is missing required :span selector"
                    :pinned-hashes hashes})
            opts)]

          (nil? hashes)
          [cache1
           (build-drift-item
            (merge common
                   {:whole-file? whole-file?
                    :status :quote-drift
                    :reason :invalid-anchor
                    :evaluated-to :none
                    :short-circuited? false
                    :message "Citation anchor is missing required :hashes"
                    :pinned-hashes hashes})
            opts)]

          (result/err? (:decoded-res src-entry))
          (let [err-info (first (:errors (:decoded-res src-entry)))
                reason (get anchor-error->reason (:code err-info) :missing-file)]
            [cache1
             (build-drift-item
              (merge common
                     {:whole-file? whole-file?
                      :status :quote-drift
                      :reason reason
                      :evaluated-to :none
                      :short-circuited? false
                      :message (if redact?
                                 "Source document encoding is invalid"
                                 (:message err-info))
                      :pinned-hashes hashes})
              opts)])

          :else
          (let [^bytes raw-bytes (:raw-bytes src-entry)
                observed-file-sha (:file-sha256 src-entry)
                decoded-res (:decoded-res src-entry)
                anchor-spec {:output_scope output_scope
                             :container container
                             :span span}
                spec-res (anchor/validate-anchor-spec anchor-spec)
                hash-res (when (result/ok? spec-res)
                           (validate-pinned-hashes hashes has-container?))]
            (cond
              (result/err? spec-res)
              (let [err-info (first (:errors spec-res))
                    reason (get anchor-error->reason (:code err-info) :invalid-anchor)]
                [cache1
                 (build-drift-item
                  (merge common
                         {:whole-file? whole-file?
                          :status :quote-drift
                          :reason reason
                          :evaluated-to :none
                          :short-circuited? false
                          :message (if redact?
                                     (get redacted-anchor-messages reason "Anchor resolution failed")
                                     (:message err-info))
                          :pinned-hashes hashes
                          :observed-hashes {:file_sha256 observed-file-sha}})
                  opts)])

              (result/err? hash-res)
              (let [err-info (first (:errors hash-res))]
                [cache1
                 (build-drift-item
                  (merge common
                         {:whole-file? whole-file?
                          :status :quote-drift
                          :reason :invalid-anchor
                          :evaluated-to :none
                          :short-circuited? false
                          :message (if redact?
                                     (get redacted-anchor-messages :invalid-anchor)
                                     (:message err-info))
                          :pinned-hashes hashes
                          :observed-hashes {:file_sha256 observed-file-sha}})
                  opts)])

              :else
              (let [{:keys [match-mode]} (:value spec-res)
                    file-match? (and (= (:file_sha256 hashes) observed-file-sha)
                                     (or (nil? snapshot-sha)
                                         (= snapshot-sha observed-file-sha)))]
                ;; Level 1 -> Level 2 short-circuit
                (if (and layered? file-match?)
                  [(source-cache/record-stat cache1 :short_circuited_file)
                   (build-drift-item
                    (merge common
                           {:whole-file? whole-file?
                            :status :fresh
                            :reason :unchanged
                            :evaluated-to :file
                            :short-circuited? true
                            :rewrap-only? false
                            :pinned-hashes hashes
                            :observed-hashes {:file_sha256 observed-file-sha}})
                    opts)]
                  ;; Level 2: resolve cached container / output_scope
                  (let [[cache2 level2-res]
                        (source-cache/resolve-container-level
                         cache1 source_id path raw-bytes anchor-spec extraction_policy)]
                    (if (result/err? level2-res)
                      (let [err-info (first (:errors level2-res))
                            reason (get anchor-error->reason (:code err-info) :invalid-anchor)
                            [cache3 actual-text] (actual-text-for-level2-failure
                                                  cache2 source_id path raw-bytes decoded-res
                                                  output_scope container)
                            diff (unified-diff (or path source_id)
                                               (expected-text-for-diff overlay)
                                               actual-text)]
                        [cache3
                         (build-drift-item
                          (merge common
                                 {:whole-file? whole-file?
                                  :status :quote-drift
                                  :reason reason
                                  :evaluated-to :container
                                  :short-circuited? false
                                  :message (if redact?
                                             (get redacted-anchor-messages reason "Anchor resolution failed")
                                             (:message err-info))
                                  :pinned-hashes hashes
                                  :observed-hashes {:file_sha256 observed-file-sha}
                                  :diff diff})
                          opts)])
                      (let [{:keys [effective-bytes container-node scoped-text
                                    container-exact-sha256 container-norm-sha256
                                    scoped-exact-sha256]
                             :as level2-val} (:value level2-res)
                            can-l2-short-circuit?
                            (and layered?
                                 (level2-exact-short-circuit-sound? container output_scope span match-mode)
                                 (if has-container?
                                   (= container-exact-sha256 (:container_exact_sha256 hashes))
                                   (and has-output-scope?
                                        (not has-span?)
                                        (= scoped-exact-sha256 (:quote_sha256 hashes)))))]
                        (if can-l2-short-circuit?
                          (let [{:keys [status reason rewrap_only outer_churn_suppressed]}
                                (apply-outer-churn-policy
                                 (classify-hashes file-match? true true true)
                                 overlay
                                 opts)
                                partial-observed (if has-container?
                                                   {:file_sha256 observed-file-sha
                                                    :container_exact_sha256 container-exact-sha256}
                                                   {:file_sha256 observed-file-sha
                                                    :quote_sha256 scoped-exact-sha256})]
                            [(source-cache/record-stat cache2 :short_circuited_container)
                             (build-drift-item
                              (merge common
                                     {:whole-file? whole-file?
                                      :status status
                                      :reason reason
                                      :evaluated-to :container
                                      :short-circuited? true
                                      :outer-churn-suppressed? outer_churn_suppressed
                                      :rewrap-only? rewrap_only
                                      :pinned-hashes hashes
                                      :observed-hashes partial-observed})
                              opts)])
                          ;; Level 3: full span resolution
                          (let [cache3 (source-cache/record-stat cache2 :full_span_evaluations)
                                [cache4 rendered-doc-res]
                                (if (and (nil? container-node) (= :rendered_text match-mode))
                                  (source-cache/render-markdown-plain-text
                                   cache3 source_id path effective-bytes output_scope)
                                  [cache3 nil])]
                            (if (and (some? rendered-doc-res) (result/err? rendered-doc-res))
                              (let [err-info (first (:errors rendered-doc-res))
                                    reason (get anchor-error->reason (:code err-info) :invalid-anchor)]
                                [cache4
                                 (build-drift-item
                                  (merge common
                                         {:whole-file? whole-file?
                                          :status :quote-drift
                                          :reason reason
                                          :evaluated-to :span
                                          :short-circuited? false
                                          :message (if redact?
                                                     (get redacted-anchor-messages reason "Anchor resolution failed")
                                                     (:message err-info))
                                          :pinned-hashes hashes
                                          :observed-hashes {:file_sha256 observed-file-sha}})
                                  opts)])
                              (let [span-opts (cond-> {:parser (:parser opts)}
                                                (and (nil? container-node) (not has-output-scope?) (= :raw_markdown match-mode))
                                                (assoc :decoded-text (:value decoded-res))
                                                (some? rendered-doc-res)
                                                (assoc :rendered-doc-text (:value rendered-doc-res)))
                                    span-res (anchor/resolve-span-level
                                              observed-file-sha
                                              level2-val
                                              anchor-spec
                                              span-opts)]
                                (if (result/err? span-res)
                                  (let [err-info (first (:errors span-res))
                                        reason (get anchor-error->reason (:code err-info) :invalid-anchor)
                                        actual-text (or (:text container-node)
                                                        scoped-text
                                                        (result/unwrap-or decoded-res ""))
                                        diff (unified-diff (or path source_id)
                                                           (expected-text-for-diff overlay)
                                                           actual-text)
                                        observed-partial (cond-> {:file_sha256 observed-file-sha}
                                                           (some? container-node)
                                                           (assoc :container_exact_sha256 container-exact-sha256
                                                                  :container_norm_sha256 container-norm-sha256))]
                                    [cache4
                                     (build-drift-item
                                      (merge common
                                             {:whole-file? whole-file?
                                              :status :quote-drift
                                              :reason reason
                                              :evaluated-to :span
                                              :short-circuited? false
                                              :message (if redact?
                                                         (get redacted-anchor-messages reason "Anchor resolution failed")
                                                         (:message err-info))
                                              :pinned-hashes hashes
                                              :observed-hashes observed-partial
                                              :diff diff})
                                      opts)])
                                  (let [{:keys [hashes container quote] :as resolved} (:value span-res)
                                        observed-hashes hashes
                                        pinned-hashes (:hashes overlay)
                                        quote-match? (= (:quote_sha256 pinned-hashes)
                                                        (:quote_sha256 observed-hashes))
                                        container-exact-match? (if whole-file?
                                                                 true
                                                                 (= (:container_exact_sha256 pinned-hashes)
                                                                    (:container_exact_sha256 observed-hashes)))
                                        container-norm-match? (if whole-file?
                                                                true
                                                                (= (:container_norm_sha256 pinned-hashes)
                                                                   (:container_norm_sha256 observed-hashes)))
                                        {:keys [status reason rewrap_only outer_churn_suppressed]}
                                        (apply-outer-churn-policy
                                         (classify-hashes file-match?
                                                          container-exact-match?
                                                          container-norm-match?
                                                          quote-match?)
                                         overlay
                                         opts)
                                        diff (when (= status :quote-drift)
                                               (let [expected (or (:pinned_container_text overlay)
                                                                  (:pinned_text overlay)
                                                                  (get-in overlay [:span :exact])
                                                                  "")
                                                     actual (if (some? (:pinned_container_text overlay))
                                                              (or (:text container) (:target_text resolved))
                                                              quote)]
                                                 (unified-diff (or path source_id) expected actual)))]
                                    [cache4
                                     (build-drift-item
                                      (merge common
                                             {:whole-file? whole-file?
                                              :status status
                                              :reason reason
                                              :evaluated-to :span
                                              :short-circuited? false
                                              :outer-churn-suppressed? outer_churn_suppressed
                                              :rewrap-only? rewrap_only
                                              :pinned-hashes pinned-hashes
                                              :observed-hashes observed-hashes
                                              :diff diff})
                                      opts)]))))))))))))))))))

(defn- evaluate-citation-with-cache
  [cache citation sources-map source-store resolved-opts]
  (let [overlay-res (merge-source-overlay sources-map citation resolved-opts)]
    (if (result/err? overlay-res)
      (let [err-info (first (:errors overlay-res))
            reason (if (= :drift/source-missing (:code err-info))
                     :source-missing
                     :invalid-anchor)]
        [cache
         (build-drift-item
          (medley/assoc-some {:source_id (:source_id citation)
                              :status :quote-drift
                              :reason reason
                              :evaluated-to :none
                              :short-circuited? false
                              :message (:message err-info)}
                             :citation_id (:citation_id citation)
                             :path (:path citation)
                             :disposition (:disposition citation)
                             :pinned_hashes (:hashes citation))
          resolved-opts)])
      (evaluate-resolved-overlay cache (:value overlay-res) source-store resolved-opts))))

(defn evaluate-citation
  "Evaluates a single citation against `sources-map` (may be nil for
  self-contained citations) and offline `source-store` `(fn [source-id path overlay])`.

  Defaults `:check-mode` to `:full` when omitted so single-citation callers
  (including `citena.pin` round-trip verification) remain exhaustive unless
  explicitly opting into `:layered`."
  ([citation sources-map source-store]
   (evaluate-citation citation sources-map source-store {}))
  ([citation sources-map source-store opts]
   (let [resolved-opts (resolve-drift-opts opts :full)
         cache (source-cache/new-cache (select-keys resolved-opts [:parser :max-ignore-span-chars]))
         [_ item] (evaluate-citation-with-cache cache citation sources-map source-store resolved-opts)]
     item)))

(defn- normalize-glob-path
  ^Path [^String p]
  (.getPath (FileSystems/getDefault) (string/replace p "\\" "/") (into-array String [])))

(def ^:private max-glob-variants 32)

(defn- collapse-repeated-globstars
  [^String pattern]
  (-> pattern
      (string/replace #"^(\*\*/){2,}" "**/")
      (string/replace #"(/\*\*){2,}/" "/**/")))

(defn- rewrite-top-level-globstars
  "Rewrites `**/` segments outside `{...}` brace groups into Java NIO `{**/,}`
  alternations so zero-or-more directories compile to a single `PathMatcher`."
  [^String pattern]
  (let [len (.length pattern)
        sb (StringBuilder. (+ len 16))]
    (loop [idx 0
           brace-depth 0
           in-class? false]
      (if (< idx len)
        (let [ch (.charAt pattern idx)]
          (cond
            (and (= ch \\) (< (inc idx) len))
            (do
              (.append sb ch)
              (.append sb (.charAt pattern (inc idx)))
              (recur (+ idx 2) brace-depth in-class?))

            in-class?
            (do
              (.append sb ch)
              (recur (inc idx) brace-depth (not= ch \])))

            (= ch \[)
            (do
              (.append sb ch)
              (recur (inc idx) brace-depth true))

            (= ch \{)
            (do
              (.append sb ch)
              (recur (inc idx) (inc brace-depth) false))

            (= ch \})
            (do
              (.append sb ch)
              (recur (inc idx) (max 0 (dec brace-depth)) false))

            (and (zero? brace-depth)
                 (.startsWith pattern "**/" idx)
                 (or (zero? idx)
                     (= \/ (.charAt pattern (dec idx)))))
            (do
              (.append sb "{**/,}")
              (recur (+ idx 3) brace-depth false))

            :else
            (do
              (.append sb ch)
              (recur (inc idx) brace-depth false))))
        (.toString sb)))))

(defn- single-step-brace-nested-globstars
  "Emits single-step variants dropping each `**/` segment strictly inside a
  `{...}` brace group (`brace-depth > 0`), ignoring backslash escapes, `[...]`
  character classes, and top-level (`brace-depth == 0`) `**/` segments."
  [^String cur]
  (let [len (.length cur)]
    (loop [idx 0
           brace-depth 0
           in-class? false
           acc []]
      (if (< idx len)
        (let [ch (.charAt cur idx)]
          (cond
            (and (= ch \\) (< (inc idx) len))
            (recur (+ idx 2) brace-depth in-class? acc)

            in-class?
            (recur (inc idx) brace-depth (not= ch \]) acc)

            (= ch \[)
            (recur (inc idx) brace-depth true acc)

            (= ch \{)
            (recur (inc idx) (inc brace-depth) false acc)

            (= ch \})
            (recur (inc idx) (max 0 (dec brace-depth)) false acc)

            (and (pos? brace-depth)
                 (.startsWith cur "**/" idx)
                 (pos? idx)
                 (#{\/ \{ \,} (.charAt cur (dec idx))))
            (recur (+ idx 3)
                   brace-depth
                   false
                   (conj acc (str (subs cur 0 idx) (subs cur (+ idx 3)))))

            :else
            (recur (inc idx) brace-depth false acc)))
        acc))))

(defn- expand-brace-nested-globstars
  [^String pattern]
  (loop [pending [pattern]
         seen #{pattern}]
    (if (or (empty? pending) (>= (count seen) max-glob-variants))
      (vec seen)
      (let [cur (first pending)
            budget (- max-glob-variants (count seen))
            fresh (take budget (remove seen (single-step-brace-nested-globstars cur)))]
        (recur (into (subvec pending 1) fresh)
               (into seen fresh))))))

(defn- compile-glob-matchers
  [^String pattern]
  (let [fs (FileSystems/getDefault)
        collapsed (collapse-repeated-globstars pattern)
        expanded (expand-brace-nested-globstars collapsed)
        variants (mapv rewrite-top-level-globstars expanded)]
    (mapv #(.getPathMatcher fs (str "glob:" %)) variants)))

(defn validate-glob-pattern
  "Validates a watch glob `pattern` against Java NIO `PathMatcher` syntax,
  returning `{:ok true :value pattern}` or a structured `:watch/invalid-glob`
  error on malformed glob syntax."
  [pattern]
  (if-not (and (string? pattern) (pos? (count pattern)))
    (result/err :watch/invalid-glob "Watch glob pattern must be a non-empty string")
    (try
      (compile-glob-matchers pattern)
      (result/ok pattern)
      (catch PatternSyntaxException ex
        (result/err :watch/invalid-glob
                    (str "Invalid watch glob pattern " (pr-str pattern) ": " (.getMessage ex)))))))

(defn- compile-glob
  [^String pattern]
  (try
    (let [matchers (compile-glob-matchers pattern)]
      (fn [^Path normalized-path]
        (boolean (some #(.matches ^PathMatcher % normalized-path) matchers))))
    (catch PatternSyntaxException _
      (constantly false))))

(defn- entry-sha256
  [v]
  (cond
    (and (string? v) (re-matches #"^sha256:[0-9a-f]{64}$" v)) v
    (bytes? v) (hash/sha256-bytes v)
    (string? v) (hash/sha256-string v)
    :else nil))

(defn detect-watch-gaps
  "Compares upstream file inventories against declared `:watch` rules to surface
  untriaged `:added` and `:modified` files not yet pinned.

  Each watch entry is `{:source_id ... :patterns [\"docs/**/*.md\"]
  :pinned_paths [\"docs/a.md\"] :pinned_hashes {\"docs/a.md\" \"sha256:...\"}}`
  (also accepting Clojure-idiomatic `:pinned-paths` and `:pinned-hashes` keys).
  `inventories` maps `source_id` -> `{path bytes-or-string-or-sha256}`."
  [watch-entries inventories]
  (->> watch-entries
       (mapcat (fn [entry]
                 (let [source_id (:source_id entry)
                       patterns (:patterns entry)
                       pinned-paths (or (:pinned_paths entry) (:pinned-paths entry))
                       pinned-hashes (or (:pinned_hashes entry) (:pinned-hashes entry))
                       inv (get inventories source_id {})
                       pinned-set (set (if (seq pinned-paths)
                                         pinned-paths
                                         (keys pinned-hashes)))
                       compiled (mapv (fn [pat] [pat (compile-glob pat)]) patterns)]
                   (for [[path content] inv
                         :let [norm-path (normalize-glob-path path)]
                         [pattern matcher] compiled
                         :when (matcher norm-path)
                         :let [current-sha (entry-sha256 content)
                               pinned-sha (get pinned-hashes path)
                               change (cond
                                        (not (contains? pinned-set path)) :added
                                        (and (some? pinned-sha)
                                             (some? current-sha)
                                             (not= pinned-sha current-sha)) :modified
                                        :else nil)]
                         :when (some? change)]
                     (medley/assoc-some {:path path
                                         :pattern pattern
                                         :change change}
                                        :source_id source_id)))))
       (distinct)
       (sort-by (juxt #(or (:source_id %) "") :path :pattern))
       (vec)))

(defn- build-summary
  [items watch-gaps]
  (let [counts (frequencies (map :status items))]
    {:total (count items)
     :fresh (get counts :fresh 0)
     :suppressed_outer_churn (count (filter :outer_churn_suppressed items))
     :ambient-update (get counts :ambient-update 0)
     :context-drift (get counts :context-drift 0)
     :quote-drift (get counts :quote-drift 0)
     :unanchored (get counts :unanchored 0)
     :failed (count (filter :failed items))
     :rejected_alerts (count (filter :rejected_alert items))
     :watch_gaps (count watch-gaps)}))

(defn evaluate-drift
  "Evaluates a collection of citations against an optional `sources` catalog,
  an offline `:source-store` function, and optional `:watch` gap rules,
  threading an immutable per-run `citena.source-cache` and returning a
  DriftReport map conforming to `:citena/DriftReport`."
  ([citations opts]
   (let [resolved-opts (resolve-drift-opts opts)
         sources-map (:sources opts)
         source-store (:source-store opts)
         init-cache (source-cache/new-cache (select-keys resolved-opts [:parser :max-ignore-span-chars]))
         [final-cache items]
         (reduce (fn [[cache acc] citation]
                   (let [[cache' item] (evaluate-citation-with-cache
                                        cache citation sources-map source-store resolved-opts)]
                     [cache' (conj acc item)]))
                 [init-cache []]
                 citations)
         watch-gaps (if (:watch-gaps? resolved-opts)
                      (detect-watch-gaps (or (:watch opts) [])
                                         (or (:source-inventory opts) {}))
                      [])]
     {:schema_version 1
      :strict (:strict? resolved-opts)
      :summary (build-summary items watch-gaps)
      :stats (source-cache/stats final-cache)
      :results items
      :watch_gaps watch-gaps})))
