(ns citena.drift
  "Strictly deterministic 4-state drift classifier, rejected-passage revision
  detector, `:watch` gap checker, and unified diff generator.

  This namespace operates strictly offline over a caller-supplied
  `:source-store` function and never imports or invokes fuzzy recovery
  (`citena.recovery`)."
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.kernel.overlay :as overlay]
   [citena.normalizer :as normalizer]
   [citena.parser :as parser]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.source-cache :as source-cache]
   [citena.watch :as watch]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (com.github.difflib DiffUtils UnifiedDiffUtils)))

(def classification-table
  "Maps `[file-match? container-exact-match? container-norm-match? quote-match?]`
  to `{:status :reason :rewrap_only}`."
  {[true  true  true  true]  {:status :fresh          :reason :unchanged     :rewrap_only false}
   [false true  true  true]  {:status :ambient_update :reason :ambient_edit  :rewrap_only false}
   [true  false true  true]  {:status :context_drift  :reason :rewrap_only   :rewrap_only true}
   [false false true  true]  {:status :context_drift  :reason :rewrap_only   :rewrap_only true}
   [true  false false true]  {:status :context_drift  :reason :semantic_edit :rewrap_only false}
   [false false false true]  {:status :context_drift  :reason :semantic_edit :rewrap_only false}
   [true  true  false true]  {:status :context_drift  :reason :semantic_edit :rewrap_only false}
   [false true  false true]  {:status :context_drift  :reason :semantic_edit :rewrap_only false}
   [true  true  true  false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [false true  true  false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [true  false true  false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [false false true  false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [true  false false false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [false false false false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [true  true  false false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}
   [false true  false false] {:status :quote_drift    :reason :quote_changed :rewrap_only false}})

(def ^:private anchor-error->reason
  {:anchor/missing-container :missing_container
   :anchor/ambiguous-container :ambiguous_container
   :anchor/missing-span :missing_span
   :anchor/ambiguous-span :ambiguous_span
   :anchor/border-mismatch :border_mismatch
   :anchor/unsupported-container :invalid_anchor
   :anchor/invalid-container :invalid_anchor
   :anchor/invalid-span :invalid_anchor
   :anchor/invalid-match-mode :invalid_anchor
   :policy/ignore-span-max-chars-exceeded :invalid_anchor
   :html/ast-too-large :invalid_anchor
   :html/file-too-large :invalid_anchor
   :html/invalid-utf8 :missing_file
   :html/invalid-input :invalid_anchor
   :markdown/file-too-large :invalid_anchor
   :markdown/invalid-utf8 :missing_file
   :markdown/invalid-input :invalid_anchor
   :json/invalid-json :invalid_anchor
   :json/invalid-utf8 :missing_file
   :json/invalid-input :invalid_anchor
   :json/file-too-large :invalid_anchor
   :json/ast-too-large :invalid_anchor
   :parser/unsupported-format :invalid_anchor
   :parser/invalid-parser :invalid_anchor
   :normalizer/no-plugin :invalid_anchor
   :normalizer/unknown-normalizer :invalid_anchor
   :normalizer/invalid-normalizer :invalid_anchor
   :normalizer/unsupported-media-type :invalid_anchor
   :normalizer/invalid-config :invalid_anchor
   :normalizer/invalid-command :invalid_anchor
   :normalizer/untrusted-command :invalid_anchor
   :normalizer/command-failed :invalid_anchor
   :normalizer/timeout :invalid_anchor
   :normalizer/stdout-limit-exceeded :invalid_anchor
   :normalizer/io-error :invalid_anchor
   :normalizer/invalid-utf8 :invalid_anchor
   :normalizer/invalid-json :invalid_anchor
   :normalizer/invalid-output :invalid_anchor
   :scope/missing-border :missing_span
   :scope/ambiguous-border :ambiguous_span
   :scope/border-mismatch :border_mismatch
   :scope/invalid-scope :invalid_anchor
   :scope/invalid-json :invalid_anchor
   :scope/invalid-json-pointer :invalid_anchor
   :scope/json-pointer-not-found :invalid_anchor
   :scope/column-out-of-range :invalid_anchor
   :scope/missing-header-row :invalid_anchor
   :scope/missing-header-column :invalid_anchor
   :scope/duplicate-header-column :invalid_anchor
   :scope/row-not-found :invalid_anchor
   :scope/empty-projection :invalid_anchor})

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
         raw-fail-on (if (contains? opts :fail-on)
                       (:fail-on opts)
                       (:fail_on cfg))
         base-profiles (:base-profiles opts)
         catalog-profiles (:profiles opts)
         all-profiles (or (:all-profiles opts)
                          (policy/combine-profiles base-profiles catalog-profiles))
         providers-res (provider/resolve-providers (select-keys opts [:providers :user-providers :project-providers]))
         providers-map (if (result/ok? providers-res)
                         (:value providers-res)
                         (provider/shipped-provider-descriptors))]
     {:strict? (boolean (if (contains? opts :strict?)
                          (:strict? opts)
                          (:strict cfg)))
      :fail-on (into #{} (map keyword) raw-fail-on)
      :watch-gaps? (boolean (if (contains? opts :watch-gaps?)
                              (:watch-gaps? opts)
                              (:watch_gaps cfg)))
      :show-private (privacy/show-private? opts)
      :no-suppress? (boolean (:no-suppress? opts))
      :check-mode (resolve-check-mode cfg opts default-check-mode)
      :max-ignore-span-chars (or (:max-ignore-span-chars opts)
                                 (:max_ignore_span_chars limits-cfg))
      :profiles catalog-profiles
      :base-profiles base-profiles
      :all-profiles all-profiles
      :parsers (parser/resolve-parsers opts)
      :normalizers (:normalizers opts)
      :source-providers (:source-providers opts)
      :providers (:providers opts)
      :providers-map providers-map})))

(defn merge-source-overlay
  "Resolves a citation map against an optional `sources` catalog map
  (`source_id` -> entry) and optional volatility profile options via
  `citena.kernel.overlay/merge-source-overlay`."
  ([sources-map citation]
   (overlay/merge-source-overlay sources-map citation))
  ([sources-map citation opts]
   (overlay/merge-source-overlay sources-map citation opts)))

(defn- apply-outer-churn-policy
  [{:keys [status] :as classification} {:keys [effective_policy] :as overlay} {:keys [no-suppress?]}]
  (let [suppress? (and (= :ambient_update status)
                       (policy/hash-verified-level2-boundary? overlay)
                       (not no-suppress?)
                       (= :suppress (:outer_churn effective_policy)))]
    (if suppress?
      {:status :fresh
       :reason :outer_churn_suppressed
       :rewrap_only false
       :outer_churn_suppressed true}
      classification)))

(defn- failed-item?
  [status outer-churn-suppressed? {:keys [strict? fail-on]}]
  (if outer-churn-suppressed?
    false
    (boolean (or (contains? fail-on status)
                 (and strict? (= status :context_drift))))))

(defn- rejected-alert?
  [disposition status]
  (boolean (and (= disposition :rejected)
                (#{:context_drift :quote_drift} status))))

(defn- maybe-redact-item
  [item {:keys [show-private providers]}]
  (privacy/redact-diff item (cond-> {:show-private show-private}
                              (seq providers) (assoc :providers providers))))

(defn- build-drift-item
  [{:keys [citation_id source_id path disposition witness whole-file?
           status reason evaluated-to short-circuited? outer-churn-suppressed? rewrap-only?
           message pinned-hashes observed-hashes diff]}
   opts]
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
                                :witness (when (some? witness) (privacy/witness-summary witness))
                                :outer_churn_suppressed (when suppressed? true)
                                :rewrap_only rewrap-only?
                                :whole_file whole-file?
                                :rejected_alert (when (rejected-alert? disposition status) true)
                                :message message
                                :pinned_hashes pinned-hashes
                                :observed_hashes (when (seq observed-hashes) observed-hashes)
                                :diff diff)]
    (maybe-redact-item base opts)))

(def ^:private redacted-anchor-messages
  {:missing_container "Anchor container not found"
   :ambiguous_container "Anchor container matched multiple candidates"
   :missing_span "Anchor span not found"
   :ambiguous_span "Anchor span matched multiple occurrences"
   :border_mismatch "Anchor span borders did not match"
   :normalizer_mismatch "Active normalizer does not match pinned normalizer"
   :invalid_anchor "Anchor specification is invalid"})

(defn- normalizer-mismatch-details
  [overlay hashes snapshot]
  (let [explicit-norm (normalizer/explicit-normalizer-id overlay)
        default-norm (normalizer/default-normalizer-id-for-overlay overlay)
        active-norm (or explicit-norm default-norm)
        pinned-norm (:normalizer hashes)
        snap-norm (:normalizer snapshot)]
    (cond
      (and (some? pinned-norm) (some? active-norm) (not= pinned-norm active-norm))
      {:active active-norm
       :expected pinned-norm
       :message (str "Active normalizer " active-norm
                     " does not match pinned hashes.normalizer " pinned-norm
                     "; re-pin hashes after changing normalizers")}

      (and (nil? pinned-norm)
           (some? hashes)
           (some? explicit-norm)
           (some? default-norm)
           (not= explicit-norm default-norm))
      {:active active-norm
       :expected default-norm
       :message (str "Active normalizer " explicit-norm
                     " differs from default canonicalizer " default-norm
                     " for hashes without recorded normalizer; re-pin hashes after changing normalizers")}

      (and (some? snap-norm) (some? active-norm) (not= snap-norm active-norm))
      {:active active-norm
       :expected snap-norm
       :message (str "Active normalizer " active-norm
                     " does not match snapshot.normalizer " snap-norm
                     "; refresh and re-pin snapshot after changing normalizers")}

      :else nil)))

(defn- drifted-quote-item
  [common whole-file? hashes reason message opts
   & {:keys [evaluated-to observed-hashes diff] :or {evaluated-to :none}}]
  (build-drift-item
   (merge common
          {:whole-file? whole-file?
           :status :quote_drift
           :reason reason
           :evaluated-to evaluated-to
           :short-circuited? false
           :message message
           :pinned-hashes hashes
           :observed-hashes observed-hashes
           :diff diff})
   opts))

(defn- err-result->drift-item
  [common whole-file? hashes err-res evaluated-to redact? opts
   & {:keys [fallback-reason fixed-reason redacted-msg observed-hashes diff]
      :or {fallback-reason :invalid_anchor}}]
  (let [err-info (first (:errors err-res))
        reason (or fixed-reason (get anchor-error->reason (:code err-info) fallback-reason))
        msg (if redact?
              (or redacted-msg (get redacted-anchor-messages reason "Anchor resolution failed"))
              (:message err-info))]
    (drifted-quote-item common whole-file? hashes reason msg opts
                        :evaluated-to evaluated-to
                        :observed-hashes observed-hashes
                        :diff diff)))

(defn- expected-text-for-diff
  [overlay]
  (or (:pinned_container_text overlay)
      (:pinned_text overlay)
      (get-in overlay [:span :exact])
      (get-in overlay [:container :refinedBy :exact])
      ""))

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
                     :no_local_snapshot
                     :unanchored_witness)]
        [cache1
         (build-drift-item
          (merge common
                 {:status :unanchored
                  :reason reason
                  :evaluated-to :none
                  :short-circuited? false
                  :message (if (= reason :no_local_snapshot)
                             (str "No local snapshot mounted for " (name witness-kind) " witness " source_id)
                             (str "Unanchored " (name witness-kind) " witness " source_id))})
          opts)])

      (some? snapshot-sha)
      (if (= :invalid-input (:status src-entry))
        [cache1
         (drifted-quote-item common true nil :missing_file
                             (if redact?
                               "Source document encoding is invalid"
                               (get-in src-entry [:error :message]))
                             opts)]
        (let [observed-file-sha (:file-sha256 src-entry)
              norm-mismatch (normalizer-mismatch-details overlay nil (:snapshot overlay))
              active-norm (or (normalizer/explicit-normalizer-id overlay)
                              (when (some? (get-in overlay [:snapshot :normalizer]))
                                (normalizer/default-normalizer-id-for-overlay overlay)))]
          (cond
            (some? norm-mismatch)
            [cache1
             (build-drift-item
              (merge common
                     {:whole-file? true
                      :status :quote_drift
                      :reason :normalizer_mismatch
                      :evaluated-to :file
                      :short-circuited? false
                      :rewrap-only? false
                      :message (if redact?
                                 (get redacted-anchor-messages :normalizer_mismatch)
                                 (:message norm-mismatch))
                      :observed-hashes (cond-> {:file_sha256 observed-file-sha}
                                         (some? (:active norm-mismatch))
                                         (assoc :normalizer (:active norm-mismatch)))})
              opts)]

            (= snapshot-sha observed-file-sha)
            [cache1
             (build-drift-item
              (merge common
                     {:whole-file? true
                      :status :fresh
                      :reason :unchanged
                      :evaluated-to :file
                      :short-circuited? false
                      :rewrap-only? false
                      :observed-hashes (cond-> {:file_sha256 observed-file-sha}
                                         (some? active-norm) (assoc :normalizer active-norm))})
              opts)]

            :else
            [cache1
             (build-drift-item
              (merge common
                     {:whole-file? true
                      :status :quote_drift
                      :reason :snapshot_mismatch
                      :evaluated-to :file
                      :short-circuited? false
                      :rewrap-only? false
                      :message (if redact?
                                 (str "Snapshot digest mismatch for " source_id)
                                 (str "Snapshot digest mismatch for " source_id (when path (str ":" path))))
                      :observed-hashes (cond-> {:file_sha256 observed-file-sha}
                                         (some? active-norm) (assoc :normalizer active-norm))})
              opts)])))

      :else
      [cache1
       (build-drift-item
        (merge common
               {:status :unanchored
                :reason :unanchored_witness
                :evaluated-to :none
                :short-circuited? false
                :message (str "Mounted " (name witness-kind) " witness " source_id
                              " has neither snapshot.sha256 nor local anchor hashes")})
        opts)])))

(defn- actual-text-for-level2-failure
  [cache source_id path ^bytes raw-bytes decoded-res output-scope container]
  (let [[cache1 scope-res] (if (some? output-scope)
                             (source-cache/project-scope cache source_id path raw-bytes output-scope)
                             [cache (result/ok nil)])
        scoped-text (when (result/ok? scope-res) (:text (:value scope-res)))
        ^bytes effective-bytes (anchor/scoped->effective-bytes raw-bytes scoped-text)]
    (if (anchor/html-container? container)
      (let [[cache2 html-text] (source-cache/render-html-doc-text cache1 source_id path effective-bytes output-scope)]
        [cache2 (or html-text scoped-text (result/unwrap-or decoded-res ""))])
      [cache1 (or scoped-text (result/unwrap-or decoded-res ""))])))

(defn- level2-exact-short-circuit-sound?
  [container output-scope span match-mode]
  (cond
    (anchor/html-container? container) true
    (some? container) (= :raw_markdown match-mode)
    (and (some? output-scope) (nil? span)) true
    :else false))

(defn- evaluate-resolved-overlay
  [cache overlay source-store opts]
  (let [{:keys [source_id path output_scope container span hashes witness snapshot extraction_policy]} overlay
        witness-kind (:kind witness)
        providers-map (:providers-map opts)
        non-local? (and (some? witness-kind)
                        (not= :local_file witness-kind)
                        (not (provider/code-ref-target? witness providers-map)))
        snapshot-sha (:sha256 snapshot)
        snapshot-capable? (or (some? snapshot-sha)
                              (boolean (provider/snapshot-backed? witness providers-map)))
        has-output-scope? (some? output_scope)
        has-container? (some? container)
        eff-span (anchor/effective-span overlay)
        has-span? (some? eff-span)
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
      (and (or non-local? (some? snapshot-sha)) (not has-anchor?) (not partial-anchor?))
      (evaluate-unanchored-non-local cache overlay common source-store snapshot-capable? snapshot-sha redact? opts)

      (and non-local? partial-anchor?)
      [cache
       (drifted-quote-item common whole-file? hashes :invalid_anchor
                           (cond
                             (and (nil? eff-span) (nil? output_scope))
                             "Citation anchor is missing required :span selector"
                             (nil? hashes) "Citation anchor is missing required :hashes"
                             :else "Citation anchor specification is incomplete")
                           opts)]

      :else
      (let [[cache1 src-entry] (source-cache/load-source cache source-store source_id path overlay)]
        (cond
          (= :missing (:status src-entry))
          [cache1
           (drifted-quote-item common whole-file? hashes :missing_file
                               (if redact?
                                 (str "Source document unavailable for " source_id)
                                 (str "Source document unavailable for " source_id (when path (str ":" path))))
                               opts)]

          (= :invalid-input (:status src-entry))
          [cache1
           (drifted-quote-item common whole-file? hashes :missing_file
                               (if redact?
                                 "Source document encoding is invalid"
                                 (get-in src-entry [:error :message]))
                               opts)]

          (and (nil? eff-span) (nil? output_scope))
          [cache1
           (drifted-quote-item common whole-file? hashes :invalid_anchor
                               "Citation anchor is missing required :span selector"
                               opts)]

          (nil? hashes)
          [cache1
           (drifted-quote-item common whole-file? hashes :invalid_anchor
                               "Citation anchor is missing required :hashes"
                               opts)]

          (result/err? (:decoded-res src-entry))
          [cache1
           (err-result->drift-item common whole-file? hashes (:decoded-res src-entry)
                                   :none redact? opts
                                   :fallback-reason :missing_file
                                   :redacted-msg "Source document encoding is invalid")]

          :else
          (let [^bytes raw-bytes (:raw-bytes src-entry)
                observed-file-sha (:file-sha256 src-entry)
                decoded-res (:decoded-res src-entry)
                anchor-spec {:output_scope output_scope
                             :container container
                             :span span}
                spec-res (anchor/validate-anchor-spec anchor-spec)
                hash-res (when (result/ok? spec-res)
                           (validate-pinned-hashes hashes has-container?))
                norm-mismatch (when (and (result/ok? spec-res) (result/ok? hash-res))
                                (normalizer-mismatch-details overlay hashes snapshot))
                explicit-norm (normalizer/explicit-normalizer-id overlay)
                active-norm (or explicit-norm
                                (when (or (contains? hashes :normalizer)
                                          (contains? snapshot :normalizer))
                                  (normalizer/default-normalizer-id-for-overlay overlay)))
                file-observed (cond-> {:file_sha256 observed-file-sha}
                                (some? active-norm) (assoc :normalizer active-norm))]
            (cond
              (result/err? spec-res)
              [cache1
               (err-result->drift-item common whole-file? hashes spec-res
                                       :none redact? opts
                                       :observed-hashes file-observed)]

              (result/err? hash-res)
              [cache1
               (err-result->drift-item common whole-file? hashes hash-res
                                       :none redact? opts
                                       :fixed-reason :invalid_anchor
                                       :redacted-msg (get redacted-anchor-messages :invalid_anchor)
                                       :observed-hashes file-observed)]

              (some? norm-mismatch)
              [cache1
               (drifted-quote-item common whole-file? hashes :normalizer_mismatch
                                   (if redact?
                                     (get redacted-anchor-messages :normalizer_mismatch)
                                     (:message norm-mismatch))
                                   opts
                                   :evaluated-to :file
                                   :observed-hashes (assoc file-observed :normalizer (:active norm-mismatch)))]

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
                            :observed-hashes file-observed})
                    opts)]
                  ;; Level 2: resolve cached container / output_scope
                  (let [[cache2 level2-res]
                        (source-cache/resolve-container-level
                         cache1 source_id path raw-bytes anchor-spec extraction_policy)]
                    (if (result/err? level2-res)
                      (let [[cache3 actual-text] (actual-text-for-level2-failure
                                                  cache2 source_id path raw-bytes decoded-res
                                                  output_scope container)
                            diff (unified-diff (or path source_id)
                                               (expected-text-for-diff overlay)
                                               actual-text)]
                        [cache3
                         (err-result->drift-item common whole-file? hashes level2-res
                                                 :container redact? opts
                                                 :observed-hashes file-observed
                                                 :diff diff)])
                      (let [{:keys [effective-bytes container-node scoped-text
                                    container-exact-sha256 container-norm-sha256
                                    scoped-exact-sha256]
                             :as level2-val} (:value level2-res)
                            can-l2-short-circuit?
                            (and layered?
                                 (level2-exact-short-circuit-sound? container output_scope eff-span match-mode)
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
                                partial-observed (cond-> (if has-container?
                                                           {:file_sha256 observed-file-sha
                                                            :container_exact_sha256 container-exact-sha256}
                                                           {:file_sha256 observed-file-sha
                                                            :quote_sha256 scoped-exact-sha256})
                                                   (some? active-norm) (assoc :normalizer active-norm))]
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
                              [cache4
                               (err-result->drift-item common whole-file? hashes rendered-doc-res
                                                       :span redact? opts
                                                       :observed-hashes file-observed)]
                              (let [span-opts (cond-> {:parsers (:parsers opts)
                                                       :normalizers (:normalizers opts)}
                                                (some? active-norm)
                                                (assoc :normalizer active-norm)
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
                                  (let [actual-text (or (:text container-node)
                                                        scoped-text
                                                        (result/unwrap-or decoded-res ""))
                                        diff (unified-diff (or path source_id)
                                                           (expected-text-for-diff overlay)
                                                           actual-text)
                                        observed-partial (cond-> file-observed
                                                           (some? container-node)
                                                           (assoc :container_exact_sha256 container-exact-sha256
                                                                  :container_norm_sha256 container-norm-sha256))]
                                    [cache4
                                     (err-result->drift-item common whole-file? hashes span-res
                                                             :span redact? opts
                                                             :observed-hashes observed-partial
                                                             :diff diff)])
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
                                        diff (when (contains? #{:quote_drift :context_drift} status)
                                               (let [expected (expected-text-for-diff overlay)
                                                     actual (if (or (= status :context_drift)
                                                                    (some? (:pinned_container_text overlay)))
                                                              (or (:text container) (:target_text resolved) quote)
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

(defn- evaluate-code-ref
  [cache code-ref sources-map source-store _opts]
  (let [ref-source-id (:source_id code-ref)
        ref-entry (get sources-map ref-source-id)]
    (if (nil? ref-entry)
      [cache {:source_id ref-source-id
              :status :missing
              :reason :missing_source
              :message (str "code_ref references unknown source_id: " ref-source-id)}]
      (let [ref-witness (:witness ref-entry)
            pinned-rev (:rev code-ref)
            observed-rev (:rev ref-witness)
            ref-path (or (:path code-ref) (:path ref-entry) (:path ref-witness) (get-in ref-entry [:snapshot :path]))
            pinned-hashes (or (:hashes code-ref) (:hashes ref-entry))
            pinned-file-sha (or (:file_sha256 pinned-hashes)
                                (get-in ref-entry [:snapshot :sha256]))]
        (cond
          (and (some? pinned-rev) (some? observed-rev) (not= pinned-rev observed-rev))
          [cache (medley/assoc-some
                  {:source_id ref-source-id
                   :status :stale
                   :reason :rev_mismatch
                   :pinned_rev pinned-rev
                   :observed_rev observed-rev
                   :message (str "code_ref revision mismatch for " ref-source-id
                                 ": pinned " pinned-rev ", observed " observed-rev)}
                  :pinned_file_sha256 pinned-file-sha)]

          (some? pinned-file-sha)
          (let [ref-overlay (medley/assoc-some {:source_id ref-source-id
                                                :witness ref-witness}
                                               :snapshot (:snapshot ref-entry)
                                               :path ref-path)
                [cache1 src-entry] (source-cache/load-source
                                    cache source-store ref-source-id ref-path ref-overlay)]
            (cond
              (= :missing (:status src-entry))
              [cache1 (medley/assoc-some
                       {:source_id ref-source-id
                        :status :missing
                        :reason :missing_file
                        :pinned_file_sha256 pinned-file-sha
                        :message (str "code_ref source file unavailable for " ref-source-id)}
                       :pinned_rev pinned-rev
                       :observed_rev observed-rev)]

              (= :invalid-input (:status src-entry))
              [cache1 (medley/assoc-some
                       {:source_id ref-source-id
                        :status :stale
                        :reason :hash_mismatch
                        :pinned_file_sha256 pinned-file-sha
                        :message (str "code_ref source document invalid for " ref-source-id)}
                       :pinned_rev pinned-rev
                       :observed_rev observed-rev)]

              (not= pinned-file-sha (:file-sha256 src-entry))
              [cache1 (medley/assoc-some
                       {:source_id ref-source-id
                        :status :stale
                        :reason :hash_mismatch
                        :pinned_file_sha256 pinned-file-sha
                        :observed_file_sha256 (:file-sha256 src-entry)
                        :message (str "code_ref source " ref-source-id " changed since experiment was recorded")}
                       :pinned_rev pinned-rev
                       :observed_rev observed-rev)]

              :else
              [cache1 (medley/assoc-some
                       {:source_id ref-source-id
                        :status :fresh
                        :reason :unchanged
                        :pinned_file_sha256 pinned-file-sha
                        :observed_file_sha256 (:file-sha256 src-entry)}
                       :pinned_rev pinned-rev
                       :observed_rev observed-rev)]))

          :else
          [cache (medley/assoc-some
                  {:source_id ref-source-id
                   :status :fresh
                   :reason :unchanged}
                  :pinned_rev pinned-rev
                  :observed_rev observed-rev)])))))

(defn- evaluate-citation-with-cache
  [cache citation sources-map source-store resolved-opts]
  (let [overlay-res (merge-source-overlay sources-map citation resolved-opts)]
    (if (result/err? overlay-res)
      (let [err-info (first (:errors overlay-res))
            reason (if (= :drift/source-missing (:code err-info))
                     :source_missing
                     :invalid_anchor)]
        [cache
         (build-drift-item
          (medley/assoc-some {:source_id (:source_id citation)
                              :status :quote_drift
                              :reason reason
                              :evaluated-to :none
                              :short-circuited? false
                              :message (:message err-info)}
                             :citation_id (:citation_id citation)
                             :path (:path citation)
                             :disposition (:disposition citation)
                             :pinned_hashes (:hashes citation))
          resolved-opts)])
      (let [overlay (:value overlay-res)
            [cache1 item] (evaluate-resolved-overlay cache overlay source-store resolved-opts)]
        (if-let [code-ref (get-in overlay [:witness :code_ref])]
          (let [[cache2 cr-status] (evaluate-code-ref cache1 code-ref sources-map source-store resolved-opts)
                stale-or-missing? (contains? #{:stale :missing} (:status cr-status))
                item' (cond-> (assoc item :code_ref_status cr-status)
                        stale-or-missing? (assoc :failed true))]
            [cache2 (maybe-redact-item item' (:show-private resolved-opts))])
          [cache1 item])))))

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
         cache (source-cache/new-cache
                (select-keys resolved-opts [:parsers :normalizers :max-ignore-span-chars :source-providers :providers]))
         [_ item] (evaluate-citation-with-cache cache citation sources-map source-store resolved-opts)]
     item)))

(defn validate-glob-pattern
  "Validates a watch glob `pattern` against Java NIO `PathMatcher` syntax,
  returning `{:ok true :value pattern}` or a structured `:watch/invalid-glob`
  error on malformed glob syntax."
  [pattern]
  (watch/validate-glob-pattern pattern))

(defn detect-watch-gaps
  "Compares upstream inventories and structured snapshots against declared
  `:watch` rules across built-in watch kinds (`file_glob`, `vcs_refs`, `thread`,
  `json_collection`) and caller-registered `:watch-evaluators`."
  ([watch-entries inventories]
   (watch/detect-watch-gaps watch-entries inventories))
  ([watch-entries inventories opts]
   (watch/detect-watch-gaps watch-entries inventories opts)))

(defn- build-summary
  [items watch-gaps]
  (let [counts (frequencies (map :status items))
        stale-code-refs (count (filter #(contains? #{:stale :missing}
                                                   (get-in % [:code_ref_status :status]))
                                       items))]
    (cond-> {:total (count items)
             :fresh (get counts :fresh 0)
             :suppressed_outer_churn (count (filter :outer_churn_suppressed items))
             :ambient_update (get counts :ambient_update 0)
             :context_drift (get counts :context_drift 0)
             :quote_drift (get counts :quote_drift 0)
             :unanchored (get counts :unanchored 0)
             :failed (count (filter :failed items))
             :rejected_alerts (count (filter :rejected_alert items))
             :watch_gaps (count watch-gaps)}
      (pos? stale-code-refs) (assoc :stale_code_refs stale-code-refs))))

(defn evaluate-drift
  "Evaluates a collection of citations against an optional `sources` catalog,
  an offline `:source-store` function, and optional `:watch` gap rules,
  threading an immutable per-run `citena.source-cache` and returning a
  DriftReport map conforming to `:citena/DriftReport`."
  ([citations opts]
   (let [resolved-opts (resolve-drift-opts opts)
         sources-map (:sources opts)
         source-store (:source-store opts)
         init-cache (source-cache/new-cache
                     (select-keys resolved-opts [:parsers :normalizers :max-ignore-span-chars :source-providers :providers]))
         [final-cache items]
         (reduce (fn [[cache acc] citation]
                   (let [[cache' item] (evaluate-citation-with-cache
                                        cache citation sources-map source-store resolved-opts)]
                     [cache' (conj acc item)]))
                 [init-cache []]
                 citations)
         watch-gaps (if (:watch-gaps? resolved-opts)
                      (watch/detect-watch-gaps (or (:watch opts) [])
                                               (or (:source-inventory opts) {})
                                               (medley/assoc-some
                                                {:source-store source-store
                                                 :sources sources-map}
                                                :watch-evaluators (:watch-evaluators opts)
                                                :watch-observations (:watch-observations opts)
                                                :watch-lock (:watch-lock opts)))
                      [])]
     {:schema_version 1
      :strict (:strict? resolved-opts)
      :summary (build-summary items watch-gaps)
      :stats (source-cache/stats final-cache)
      :results items
      :watch_gaps watch-gaps})))
