(ns citena.recovery
  "Isolated interactive heuristic re-anchoring powered by
  `org.bitbucket.cowwoc/diff-match-patch` (Bitap `matchMain`) and
  `io.github.java-diff-utils/java-diff-utils`.

  This namespace never mutates files and MUST NEVER be required by
  `citena.drift` or offline `verify`."
  (:require
   [citena.cli-scope :as cli-scope]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.policy :as policy]
   [citena.privacy :as privacy]
   [citena.result :as result])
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
  (let [span (:span anchor-spec)]
    (or (:pinned_quote anchor-spec)
        (:exact span)
        (when (and (:start span) (:end span))
          (str (:start span) (:end span))))))

(defn- snap-end-back
  [^String s idx]
  (let [i (int idx)]
    (if (and (pos? i)
             (< i (.length s))
             (Character/isLowSurrogate (.charAt s i))
             (Character/isHighSurrogate (.charAt s (dec i))))
      (dec i)
      i)))

(defn- snap-start-forward
  [^String s idx]
  (let [i (int idx)]
    (if (and (pos? i)
             (< i (.length s))
             (Character/isLowSurrogate (.charAt s i))
             (Character/isHighSurrogate (.charAt s (dec i))))
      (inc i)
      i)))

(defn- bitap-probe
  [^String pattern]
  (if (> (.length pattern) bitap-max-bits)
    (subs pattern 0 (snap-end-back pattern bitap-max-bits))
    pattern))

(defn- similarity-score
  [^DiffMatchPatch dmp ^String expected ^String candidate]
  (let [diffs (.diffMain dmp expected candidate)
        dist (.diffLevenshtein dmp diffs)
        denom (double (max 1 (.length expected) (.length candidate)))]
    (max 0.0 (- 1.0 (/ (double dist) denom)))))

(defn- occurrence-index-of
  [^String text ^String needle target-start]
  (loop [pos 0
         occ 0]
    (let [hit (.indexOf text needle (int pos))]
      (cond
        (neg? hit) nil
        (== hit target-start) (inc occ)
        :else (recur (inc hit) (inc occ))))))

(defn- count-occurrences
  [^String text ^String needle]
  (if (empty? needle)
    0
    (loop [pos 0
           total 0]
      (let [hit (.indexOf text needle (int pos))]
        (if (neg? hit)
          total
          (recur (inc hit) (inc total)))))))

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
        start-idx (snap-start-forward text match-idx)
        fixed-end (snap-end-back text (min text-len (+ start-idx pat-len)))
        fixed-quote (subs text start-idx fixed-end)
        fixed-score (similarity-score dmp pattern fixed-quote)
        window-end (snap-end-back text (min text-len (+ start-idx pat-len context-chars)))
        window (subs text start-idx window-end)
        rel-end (trimmed-equal-end dmp pattern window)
        cand-end (if (pos? rel-end)
                   (snap-end-back text (min text-len (+ start-idx rel-end)))
                   fixed-end)
        cand-quote (subs text start-idx cand-end)
        cand-score (similarity-score dmp pattern cand-quote)]
    (if (> cand-score fixed-score)
      [start-idx cand-end cand-quote cand-score]
      [start-idx fixed-end fixed-quote fixed-score])))

(defn- propose-span
  [^String text match-idx end-idx ^String candidate-quote match-mode]
  (let [prefix-start (snap-start-forward text (max 0 (- match-idx context-chars)))
        suffix-end (snap-end-back text (min (.length text) (+ end-idx context-chars)))
        prefix (when (< prefix-start match-idx)
                 (subs text prefix-start match-idx))
        suffix (when (< end-idx suffix-end)
                 (subs text end-idx suffix-end))
        total-hits (count-occurrences text candidate-quote)
        occ (when (> total-hits 1)
              (occurrence-index-of text candidate-quote match-idx))]
    (cond-> {:exact candidate-quote
             :match_mode match-mode}
      (seq prefix) (assoc :prefix prefix)
      (seq suffix) (assoc :suffix suffix)
      (some? occ) (assoc :occurrence occ))))

(defn- evaluate-candidate
  [threshold explicit-distance raw-bytes file-sha label pattern match-mode witness show-private container-node ^String search-text]
  (when (seq search-text)
    (let [effective-distance (if (some? explicit-distance)
                               explicit-distance
                               (max 1000 (* 2 (.length search-text))))
          dmp (new-dmp threshold effective-distance)
          probe (bitap-probe pattern)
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
                      (some? witness) (assoc :witness witness))]
          (privacy/redact-diff entry {:show-private show-private}))))))

(defn propose-candidates
  "Proposes ranked human-reviewable candidate re-anchors for a drifted citation
  without mutating any files.

  Options:
  - `:parser` — `citena.markdown/MarkdownParser` (default `commonmark/parser`)
  - `:max-candidates` — cap on returned candidates (default from `defaults.yaml`)
  - `:match-threshold` — Bitap threshold in `[0.0, 1.0]` (default `0.5`)
  - `:match-distance` — Bitap distance window (default `1000`)
  - `:show-private` — disable private-witness redaction only when boolean `true`"
  ([doc-input anchor-spec]
   (propose-candidates doc-input anchor-spec {}))
  ([doc-input {:keys [path witness output_scope container span] :as anchor-spec} opts]
   (let [limits (defaults/section :limits)
         privacy-cfg (defaults/section :privacy)
         parser (or (:parser opts) (commonmark/parser))
         max-candidates (or (:max-candidates opts) (:max_recovery_candidates limits))
         threshold (or (:match-threshold opts) 0.5)
         explicit-distance (:match-distance opts)
         show-private (true? (if (contains? opts :show-private)
                               (:show-private opts)
                               (:show_private privacy-cfg)))
         policy-res (cond
                      (some? (:effective-policy opts))
                      (result/ok (:effective-policy opts))

                      (or (some? (:source-entry opts))
                          (some? (:profiles opts))
                          (some? (:base-profiles opts))
                          (some? (:check_policy anchor-spec)))
                      (policy/resolve-effective-policy
                       {:profiles (:profiles opts)
                        :base-profiles (:base-profiles opts)
                        :source-entry (:source-entry opts)
                        :citation anchor-spec})

                      :else
                      (result/ok nil))]
     (result/bind
      policy-res
      (fn [effective-policy]
        (let [effective-container (if (some? effective-policy)
                                    (policy/effective-container container effective-policy)
                                    container)
              html-container? (and (map? effective-container)
                                   (= :html_element (:kind effective-container)))
              match-mode (or (:match_mode span)
                             (if html-container? :rendered_text :raw_markdown))
              pattern (pattern-for-recovery anchor-spec)]
          (cond
            (empty? pattern)
            (result/err :recovery/missing-pattern
                        "Recovery requires a pinned quote, :span.exact, or :span.start/:span.end"
                        [:span])

            (and html-container? (not= :rendered_text match-mode))
            (result/err :anchor/invalid-match-mode
                        "html_element containers require match_mode :rendered_text (raw_markdown is forbidden)"
                        [:span :match_mode])

            :else
            (result/bind
             (markdown/->utf8-bytes doc-input)
             (fn [^bytes raw-bytes]
               (let [file-sha (hash/sha256-bytes raw-bytes)
                     label (or path "document")
                     scope-res (if (some? output_scope)
                                 (cli-scope/project-bytes raw-bytes output_scope)
                                 (result/ok nil))]
                 (result/bind
                  scope-res
                  (fn [scoped]
                    (let [^String scoped-text (:text scoped)
                          ^bytes effective-bytes (if (some? scoped-text)
                                                   (.getBytes scoped-text StandardCharsets/UTF_8)
                                                   raw-bytes)]
                      (cond
                        (nil? effective-container)
                        (result/map-ok
                         (cond
                           (and (some? scoped-text) (= match-mode :raw_markdown))
                           (result/ok scoped-text)

                           (= match-mode :rendered_text)
                           (markdown/render-plain-text parser effective-bytes)

                           :else
                           (markdown/decode-utf8 effective-bytes))
                         (fn [text]
                           (let [cand (evaluate-candidate threshold explicit-distance effective-bytes file-sha label pattern
                                                          match-mode witness show-private nil text)]
                             {:mutated false
                              :candidates (if cand [cand] [])})))

                        html-container?
                        (result/map-ok
                         (html/inspect-containers effective-bytes
                                                  effective-container
                                                  (select-keys opts [:max-file-bytes :max-ast-nodes]))
                         (fn [{:keys [occurrences]}]
                           (let [valid-containers (filterv :valid? occurrences)
                                 scored
                                 (into []
                                       (keep (fn [c]
                                               (evaluate-candidate threshold explicit-distance effective-bytes file-sha label pattern
                                                                   :rendered_text witness show-private c (:rendered-text c))))
                                       valid-containers)
                                 ranked (->> scored
                                             (sort-by (fn [cand] [(- (double (:score cand)))
                                                                  (- (long (:byte_end cand))
                                                                     (long (:byte_start cand)))
                                                                  (long (:byte_start cand))]))
                                             (take max-candidates)
                                             (vec))]
                             {:mutated false
                              :candidates ranked})))

                        :else
                        (result/map-ok
                         (markdown/parse-containers parser effective-bytes)
                         (fn [containers]
                           (let [scored
                                 (into []
                                       (keep (fn [c]
                                               (let [search-text (if (= match-mode :rendered_text)
                                                                   (:rendered-text c)
                                                                   (:text c))]
                                                 (evaluate-candidate threshold explicit-distance effective-bytes file-sha label pattern
                                                                     match-mode witness show-private c search-text))))
                                       containers)
                                 ranked (->> scored
                                             (sort-by (fn [cand] [(- (double (:score cand)))
                                                                  (- (long (:byte_end cand))
                                                                     (long (:byte_start cand)))
                                                                  (long (:byte_start cand))]))
                                             (take max-candidates)
                                             (vec))]
                             {:mutated false
                              :candidates ranked})))))))))))))))))
