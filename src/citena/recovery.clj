(ns citena.recovery
  "Isolated interactive heuristic re-anchoring powered by
  `org.bitbucket.cowwoc/diff-match-patch` (Bitap `matchMain`) and
  `io.github.java-diff-utils/java-diff-utils`.

  This namespace never mutates files and MUST NEVER be required by
  `citena.drift` or offline `verify`."
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.kernel.overlay :as overlay]
   [citena.parser :as parser]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)
   (org.bitbucket.cowwoc.diffmatchpatch DiffMatchPatch DiffMatchPatch$Diff DiffMatchPatch$Operation)))

(def ^:private bitap-max-bits 32)
(def ^:private context-chars 16)

(defn- new-dmp
  [threshold distance]
  (let [dmp (DiffMatchPatch.)]
    (set! (.matchThreshold dmp) (float threshold))
    (set! (.matchDistance dmp) (int distance))
    dmp))

(defn- pattern-for-recovery
  [anchor-spec]
  (let [span (anchor/effective-span anchor-spec)]
    (or (:pinned_quote anchor-spec)
        (:exact span)
        (when (and (get-in span [:startSelector :exact])
                   (get-in span [:endSelector :exact]))
          (str (get-in span [:startSelector :exact])
               (get-in span [:endSelector :exact]))))))

(defn- bitap-probe
  [^String pattern]
  (if (> (.length pattern) bitap-max-bits)
    (subs pattern 0 (utf8/snap-end-back pattern bitap-max-bits))
    pattern))

(defn- similarity-score
  [^DiffMatchPatch dmp ^String expected ^String candidate]
  (let [diffs (.diffMain dmp expected candidate)
        dist (.diffLevenshtein dmp diffs)
        denom (double (max 1 (.length expected) (.length candidate)))]
    (max 0.0 (- 1.0 (/ (double dist) denom)))))

(defn- trimmed-equal-end
  [^DiffMatchPatch dmp ^String pattern ^String window]
  (let [diffs (.diffMain dmp pattern window)]
    (loop [remaining diffs
           pos 0
           last-equal-end 0]
      (if-let [^DiffMatchPatch$Diff d (first remaining)]
        (let [op (.operation d)
              seg-len (.length (.text d))]
          (cond
            (= op DiffMatchPatch$Operation/EQUAL)
            (recur (rest remaining) (+ pos seg-len) (+ pos seg-len))

            (= op DiffMatchPatch$Operation/INSERT)
            (recur (rest remaining) (+ pos seg-len) last-equal-end)

            :else
            (recur (rest remaining) pos last-equal-end)))
        last-equal-end))))

(defn- extract-candidate-quote
  [^DiffMatchPatch dmp ^String text match-idx ^String pattern]
  (let [text-len (.length text)
        pat-len (.length pattern)
        start-idx (utf8/snap-start-forward text match-idx)
        fixed-end (utf8/snap-end-back text (min text-len (+ start-idx pat-len)))
        fixed-quote (subs text start-idx fixed-end)
        fixed-score (similarity-score dmp pattern fixed-quote)
        window-end (utf8/snap-end-back text (min text-len (+ start-idx pat-len context-chars)))
        window (subs text start-idx window-end)
        rel-end (trimmed-equal-end dmp pattern window)
        cand-end (if (pos? rel-end)
                   (utf8/snap-end-back text (min text-len (+ start-idx rel-end)))
                   fixed-end)
        cand-quote (subs text start-idx cand-end)
        cand-score (similarity-score dmp pattern cand-quote)]
    (if (> cand-score fixed-score)
      [start-idx cand-end cand-quote cand-score]
      [start-idx fixed-end fixed-quote fixed-score])))

(defn- propose-span
  [^String text match-idx end-idx ^String candidate-quote match-mode]
  (let [{:keys [prefix suffix]} (anchor/span-context text match-idx end-idx context-chars)
        hits (utf8/find-all-indices text candidate-quote)
        occ (when (> (count hits) 1)
              (some (fn [[i pos]] (when (== pos match-idx) (inc i)))
                    (map-indexed vector hits)))]
    (medley/assoc-some {:type "TextQuoteSelector"
                        :exact candidate-quote
                        :match_mode match-mode}
                       :prefix (when (seq prefix) prefix)
                       :suffix (when (seq suffix) suffix)
                       :occurrence occ)))

(defn- evaluate-candidate
  [threshold explicit-distance raw-bytes file-sha label pattern match-mode witness show-private container-node ^String search-text ignore-span-counts]
  (when (seq search-text)
    (let [effective-distance (if (some? explicit-distance)
                               explicit-distance
                               (max 1000 (* 2 (.length search-text))))
          ^DiffMatchPatch dmp (new-dmp threshold effective-distance)
          ^String probe (bitap-probe pattern)
          match-idx (.matchMain dmp search-text probe 0)]
      (when (>= match-idx 0)
        (let [[start-idx end-idx candidate-quote score]
              (extract-candidate-quote dmp search-text match-idx pattern)
              proposed-span (propose-span search-text start-idx end-idx candidate-quote match-mode)
              quote-sha (hash/sha256-string candidate-quote)
              hashes (cond-> {:file_sha256 file-sha
                              :quote_sha256 quote-sha}
                       (some? container-node)
                       (assoc :container_exact_sha256 (hash/sha256-bytes (:raw-bytes container-node))
                              :container_norm_sha256 (hash/container-norm-sha256
                                                      (:kind container-node)
                                                      (:text container-node))))
              diff (drift/unified-diff label pattern candidate-quote)
              entry (cond-> {:score score
                             :span proposed-span
                             :hashes hashes
                             :diff diff}
                      (some? container-node) (assoc :container (:address container-node)
                                                    :byte_start (:byte-start container-node)
                                                    :byte_end (:byte-end container-node))
                      (nil? container-node) (assoc :byte_start 0
                                                   :byte_end (alength ^bytes raw-bytes))
                      (seq ignore-span-counts) (assoc :ignore_span_counts ignore-span-counts)
                      (some? witness) (assoc :witness witness))]
          (privacy/redact-diff entry {:show-private show-private}))))))

(defn- rank-container-candidates
  [containers match-mode ignore-spans scrub-opts max-candidates eval-fn]
  (let [scored (into []
                     (keep (fn [c]
                             (let [s-res (anchor/scrub-container-node c ignore-spans scrub-opts)]
                               (when (result/ok? s-res)
                                 (let [sc (:value s-res)
                                       rendered? (= match-mode :rendered_text)
                                       search-text (if rendered? (:rendered-text sc) (:text sc))
                                       counts (if (and rendered? (not= :css (:kind sc)))
                                                (:rendered-ignore-span-counts sc)
                                                (:ignore-span-counts sc))]
                                   (eval-fn match-mode sc search-text counts))))))
                     containers)]
    {:mutated false
     :candidates (->> scored
                      (sort-by (fn [cand] [(- (double (:score cand)))
                                           (- (long (:byte_end cand))
                                              (long (:byte_start cand)))
                                           (long (:byte_start cand))]))
                      (take max-candidates)
                      (vec))}))

(defn propose-candidates
  "Proposes ranked human-reviewable candidate re-anchors for a drifted citation
  without mutating any files.

  Options:
  - `:parsers` — format-indexed `citena.parser/ContentParser` map
  - `:max-candidates` — cap on returned candidates (default from `defaults.yaml`)
  - `:match-threshold` — Bitap threshold in `[0.0, 1.0]` (default `0.5`)
  - `:match-distance` — Bitap distance window (default `1000`)
  - `:show-private` — disable private-witness redaction only when boolean `true`"
  ([doc-input anchor-spec]
   (propose-candidates doc-input anchor-spec {}))
  ([doc-input {:keys [path witness output_scope container span] :as anchor-spec} opts]
   (let [limits (defaults/section :limits)
         parsers (parser/resolve-parsers opts)
         max-candidates (or (:max-candidates opts) (:max_recovery_candidates limits))
         threshold (or (:match-threshold opts) 0.5)
         explicit-distance (:match-distance opts)
         show-private (privacy/show-private? opts)
         max-ignore-span-chars (:max-ignore-span-chars opts)
         scrub-opts (when (some? max-ignore-span-chars)
                      {:max-ignore-span-chars max-ignore-span-chars})]
     (result/let-ok [effective-policy
                     (cond
                       (some? (:effective-policy opts))
                       (result/ok (:effective-policy opts))

                       (or (some? (:source-entry opts))
                           (some? (:profiles opts))
                           (some? (:base-profiles opts))
                           (some? (:check_policy anchor-spec)))
                       (policy/resolve-effective-policy
                        (medley/assoc-some {:profiles (:profiles opts)
                                            :base-profiles (:base-profiles opts)
                                            :source-entry (:source-entry opts)
                                            :citation anchor-spec}
                                           :max-ignore-span-chars max-ignore-span-chars))

                       :else
                       (result/ok nil))
                     :let [effective-container (if (some? effective-policy)
                                                 (policy/effective-container container effective-policy)
                                                 container)
                           ignore-spans (:ignore_spans effective-policy)
                           is-html? (anchor/html-container? effective-container)
                           eff-span (anchor/effective-span {:span span :container effective-container})
                           match-mode (or (:match_mode eff-span)
                                          (if is-html? :rendered_text :raw_markdown))
                           pattern (pattern-for-recovery anchor-spec)]
                     _ (cond
                         (empty? pattern)
                         (result/err :recovery/missing-pattern
                                     "Recovery requires a pinned quote, :span.exact, or :span.startSelector/:span.endSelector"
                                     [:span])

                         is-html?
                         (anchor/validate-match-mode match-mode true)

                         :else (result/ok nil))
                     ^bytes raw-bytes (utf8/->utf8-bytes doc-input)
                     scoped (if (some? output_scope)
                              (result/bind (parser/lookup-parser parsers :cli)
                                           #(parser/extract-container % raw-bytes output_scope opts))
                              (result/ok nil))]
       (let [file-sha (hash/sha256-bytes raw-bytes)
             label (or path "document")
             scoped-text (:text scoped)
             ^bytes effective-bytes (anchor/scoped->effective-bytes raw-bytes scoped-text)
             eval-fn (fn [mm sc search-text counts]
                       (evaluate-candidate threshold explicit-distance effective-bytes file-sha label pattern
                                           mm witness show-private sc search-text counts))]
         (cond
           (nil? effective-container)
           (let [text-res (cond
                            (and (some? scoped-text) (= match-mode :raw_markdown))
                            (if (seq ignore-spans)
                              (policy/scrub-volatile-spans scoped-text ignore-spans scrub-opts)
                              (result/ok {:text scoped-text :rule-counts []}))

                            (= match-mode :rendered_text)
                            (if (and (some? scoped-text) (seq ignore-spans))
                              (result/let-ok [{scrubbed-scoped :text rule-counts :rule-counts}
                                              (policy/scrub-volatile-spans scoped-text ignore-spans scrub-opts)
                                              rendered (parser/render-plain-text-for
                                                        parsers :markdown
                                                        (.getBytes ^String scrubbed-scoped StandardCharsets/UTF_8)
                                                        nil opts)]
                                (result/ok {:text rendered :rule-counts rule-counts}))
                              (result/map-ok
                               (parser/render-plain-text-for parsers :markdown effective-bytes nil opts)
                               (fn [rendered] {:text rendered :rule-counts []})))

                            :else
                            (result/map-ok
                             (utf8/decode-utf8 effective-bytes)
                             (fn [decoded] {:text decoded :rule-counts []})))]
             (result/map-ok
              text-res
              (fn [{:keys [text rule-counts]}]
                (let [cand (eval-fn match-mode nil text rule-counts)]
                  {:mutated false
                   :candidates (if cand [cand] [])}))))

           is-html?
           (result/map-ok
            (parser/list-containers-for parsers :html effective-bytes
                                        (merge (select-keys opts [:max-file-bytes :max-ast-nodes])
                                               {:selector effective-container}))
            (fn [occurrences]
              (rank-container-candidates (filterv :valid? occurrences)
                                         :rendered_text ignore-spans scrub-opts max-candidates eval-fn)))

           :else
           (result/map-ok
            (parser/list-containers-for parsers effective-container effective-bytes opts)
            (fn [containers]
              (rank-container-candidates containers
                                         match-mode ignore-spans scrub-opts max-candidates eval-fn)))))))))

(defn- empty-project-proposal
  [cit item overlay default-reason show-private]
  (privacy/redact-provenance
   (medley/assoc-some {:citation_id (:citation_id cit)
                       :source_id (or (:source_id overlay) (:source_id cit))
                       :status (:status item)
                       :reason (or (:reason item) default-reason)
                       :mutated false
                       :candidates []}
                      :witness (:witness overlay))
   {:show-private show-private}))

(defn- recover-citation
  [sources store parsers policy-opts show-private max-ignore-span-chars opts [cit item]]
  (let [overlay-res (overlay/merge-source-overlay (when (seq sources) sources) cit policy-opts)]
    (if (result/err? overlay-res)
      (result/ok (empty-project-proposal cit item nil (:reason item) show-private))
      (let [overlay (:value overlay-res)
            raw-source (when store
                         (store {:source-id (:source_id overlay)
                                 :path (:path overlay)
                                 :overlay overlay}))
            span (anchor/effective-span overlay)
            has-pattern? (boolean (or (seq (:pinned_text cit))
                                      (seq (:exact span))
                                      (and (seq (get-in span [:startSelector :exact]))
                                           (seq (get-in span [:endSelector :exact])))))]
        (cond
          (nil? raw-source)
          (result/ok (empty-project-proposal cit item overlay :missing_file show-private))

          (not has-pattern?)
          (result/ok (empty-project-proposal cit item overlay (:reason item) show-private))

          :else
          (let [prop-res
                (propose-candidates
                 raw-source
                 (medley/assoc-some {:path (:path overlay)
                                     :witness (:witness overlay)
                                     :container (:container overlay)
                                     :span (:span overlay)}
                                    :output_scope (:output_scope overlay)
                                    :pinned_quote (:pinned_text cit))
                 (medley/assoc-some {:parsers parsers
                                     :show-private show-private
                                     :effective-policy (:effective_policy overlay)
                                     :max-ignore-span-chars max-ignore-span-chars}
                                    :max-candidates (:max-candidates opts)
                                    :match-threshold (:match-threshold opts)
                                    :match-distance (:match-distance opts)))]
            (if (and (result/err? prop-res)
                     (= "scope" (some-> prop-res :errors first :code namespace)))
              (result/ok (empty-project-proposal cit item overlay (:reason item) show-private))
              (result/map-ok
               prop-res
               (fn [prop-val]
                 (privacy/redact-provenance
                  (medley/assoc-some {:citation_id (:citation_id cit)
                                      :source_id (:source_id overlay)
                                      :status (:status item)
                                      :reason (:reason item)
                                      :mutated false
                                      :candidates (:candidates prop-val)}
                                     :witness (:witness overlay))
                  {:show-private show-private}))))))))))

(defn recover-project
  "Orchestrates isolated, non-mutating heuristic re-anchor proposals across all
  selected drifted citations in a loaded project, returning
  `{:ok true :value {:mutated false :proposals [...]}}`."
  [proj drift-report {:keys [store parsers show-private] :as opts}]
  (let [config (:config proj)
        sources (:sources proj)
        max-ignore-span-chars (get-in config [:limits :max_ignore_span_chars])
        policy-opts {:profiles (:profiles proj)
                     :base-profiles (get-in config [:drift :profiles])
                     :max-ignore-span-chars max-ignore-span-chars}
        include-all? (true? (:all? opts))
        target-source (:source-id opts)
        target-citation (:citation-id opts)
        selected (->> (map vector (:all-citations proj) (:results drift-report))
                      (filter (fn [[cit item]]
                                (and (or include-all?
                                         (= :quote_drift (:status item)))
                                     (or (nil? target-source)
                                         (= target-source (:source_id cit)))
                                     (or (nil? target-citation)
                                         (= target-citation (:citation_id cit)))))))]
    (result/map-ok
     (result/collect
      (map #(recover-citation sources store parsers policy-opts show-private max-ignore-span-chars opts %)
           selected))
     (fn [proposals]
       {:mutated false
        :proposals proposals}))))
