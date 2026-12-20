(ns citena.drift
  "Strictly deterministic 4-state drift classifier, rejected-passage revision
  detector, `:watch` gap checker, and unified diff generator.

  This namespace operates strictly offline over a caller-supplied
  `:source-store` function and never imports or invokes fuzzy recovery
  (`citena.recovery`)."
  (:require
   [citena.anchor :as anchor]
   [citena.cli-scope :as cli-scope]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [clojure.string :as string])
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
   :html/ast-too-large :invalid-anchor
   :html/file-too-large :invalid-anchor
   :html/invalid-utf8 :missing-file
   :html/invalid-input :invalid-anchor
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

(defn- resolve-drift-opts
  [opts]
  (let [cfg (defaults/section :drift)
        privacy-cfg (defaults/section :privacy)
        raw-fail-on (if (contains? opts :fail-on)
                      (:fail-on opts)
                      (:fail_on cfg))]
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
     :parser (or (:parser opts) (commonmark/parser))}))

(defn merge-source-overlay
  "Resolves a citation map against an optional `sources` catalog map
  (`source_id` -> entry), merging claim-level `:path`, `:output_scope`,
  `:container`, `:span`, and `:hashes` overlays over base source defaults."
  [sources-map citation]
  (let [source-id (:source_id citation)
        entry (get sources-map source-id)]
    (if (and (some? sources-map) (nil? entry))
      (result/err :drift/source-missing
                  (str "Unknown source_id: " source-id)
                  [:source_id])
      (let [witness (:witness entry)
            merged-path (or (:path citation)
                            (:path entry)
                            (:path witness))
            merged-output-scope (cond
                                  (contains? citation :output_scope) (:output_scope citation)
                                  (contains? entry :output_scope) (:output_scope entry)
                                  :else (:output_scope witness))
            merged-container (if (contains? citation :container)
                               (:container citation)
                               (:container entry))
            merged-span (if (contains? citation :span)
                          (:span citation)
                          (:span entry))
            merged-hashes (if (contains? citation :hashes)
                            (:hashes citation)
                            (:hashes entry))]
        (result/ok
         (cond-> {:source_id source-id
                  :disposition (:disposition citation)
                  :citation_id (:citation_id citation)
                  :pinned_text (:pinned_text citation)
                  :pinned_container_text (:pinned_container_text citation)}
           (some? witness) (assoc :witness witness)
           (some? merged-path) (assoc :path merged-path)
           (some? merged-output-scope) (assoc :output_scope merged-output-scope)
           (some? merged-container) (assoc :container merged-container)
           (some? merged-span) (assoc :span merged-span)
           (some? merged-hashes) (assoc :hashes merged-hashes)))))))

(defn- failed-item?
  [status {:keys [strict? fail-on]}]
  (boolean (or (contains? fail-on status)
               (and strict? (= status :context-drift)))))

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
           status reason rewrap-only? message pinned-hashes observed-hashes diff]}
   {:keys [show-private] :as opts}]
  (let [base (cond-> {:source_id source_id
                      :status status
                      :reason reason
                      :failed (failed-item? status opts)}
               (some? citation_id) (assoc :citation_id citation_id)
               (some? path) (assoc :path path)
               (some? disposition) (assoc :disposition disposition)
               (some? witness) (assoc :witness (witness-summary witness))
               (some? rewrap-only?) (assoc :rewrap_only rewrap-only?)
               (some? whole-file?) (assoc :whole_file whole-file?)
               (rejected-alert? disposition status) (assoc :rejected_alert true)
               (some? message) (assoc :message message)
               (some? pinned-hashes) (assoc :pinned_hashes pinned-hashes)
               (seq observed-hashes) (assoc :observed_hashes observed-hashes)
               (some? diff) (assoc :diff diff))]
    (maybe-redact-item base show-private)))

(defn- current-container-text
  [parser raw-bytes container]
  (when (some? container)
    (let [parsed (if (= :html_element (:kind container))
                   (html/resolve-container raw-bytes container)
                   (result/bind (markdown/parse-containers parser raw-bytes)
                                #(anchor/locate-container % container)))]
      (when (result/ok? parsed)
        (:text (:value parsed))))))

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

(defn- evaluate-unanchored-non-local
  [overlay common raw-source snapshot-capable? snapshot-sha redact? opts]
  (let [{:keys [source_id path witness]} overlay
        witness-kind (:kind witness)]
    (cond
      (nil? raw-source)
      (let [reason (if (or snapshot-capable? (some? path) (some? snapshot-sha))
                     :no-local-snapshot
                     :unanchored-witness)]
        (build-drift-item
         (merge common
                {:status :unanchored
                 :reason reason
                 :message (if (= reason :no-local-snapshot)
                            (str "No local snapshot mounted for " (name witness-kind) " witness " source_id)
                            (str "Unanchored " (name witness-kind) " witness " source_id))})
         opts))

      (some? snapshot-sha)
      (let [bytes-res (markdown/->utf8-bytes raw-source)]
        (if (result/err? bytes-res)
          (build-drift-item
           (merge common
                  {:whole-file? true
                   :status :quote-drift
                   :reason :missing-file
                   :message (if redact?
                              "Source document encoding is invalid"
                              (-> bytes-res :errors first :message))})
           opts)
          (let [^bytes raw-bytes (:value bytes-res)
                observed-file-sha (hash/sha256-bytes raw-bytes)]
            (if (= snapshot-sha observed-file-sha)
              (build-drift-item
               (merge common
                      {:whole-file? true
                       :status :fresh
                       :reason :unchanged
                       :rewrap-only? false
                       :observed-hashes {:file_sha256 observed-file-sha}})
               opts)
              (build-drift-item
               (merge common
                      {:whole-file? true
                       :status :quote-drift
                       :reason :snapshot-mismatch
                       :rewrap-only? false
                       :message (if redact?
                                  (str "Snapshot digest mismatch for " source_id)
                                  (str "Snapshot digest mismatch for " source_id (when path (str ":" path))))
                       :observed-hashes {:file_sha256 observed-file-sha}})
               opts)))))

      :else
      (build-drift-item
       (merge common
              {:status :unanchored
               :reason :unanchored-witness
               :message (str "Mounted " (name witness-kind) " witness " source_id
                             " has neither snapshot_sha256 nor local anchor hashes")})
       opts))))

(defn- actual-text-for-failed-anchor
  [parser ^bytes raw-bytes output-scope container]
  (let [scoped-res (when (some? output-scope)
                     (cli-scope/project-bytes raw-bytes output-scope))
        scoped-text (when (and scoped-res (result/ok? scoped-res))
                      (:text (:value scoped-res)))
        ^bytes effective-bytes (if (some? scoped-text)
                                 (.getBytes ^String scoped-text StandardCharsets/UTF_8)
                                 raw-bytes)]
    (or (current-container-text parser effective-bytes container)
        scoped-text
        (when (= :html_element (:kind container))
          (result/unwrap-or (html/render-document-text effective-bytes) nil))
        (result/unwrap-or (markdown/decode-utf8 raw-bytes) ""))))

(defn- evaluate-resolved-overlay
  [overlay source-store opts]
  (let [{:keys [source_id path output_scope container span hashes witness]} overlay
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
        raw-source (when source-store (source-store source_id path overlay))]
    (cond
      (and non-local? (not has-anchor?) (not partial-anchor?))
      (evaluate-unanchored-non-local overlay common raw-source snapshot-capable? snapshot-sha redact? opts)

      (and non-local? partial-anchor?)
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :invalid-anchor
               :message (cond
                          (and (nil? span) (nil? output_scope))
                          "Citation anchor is missing required :span selector"
                          (nil? hashes) "Citation anchor is missing required :hashes"
                          :else "Citation anchor specification is incomplete")
               :pinned-hashes hashes})
       opts)

      (nil? raw-source)
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :missing-file
               :message (if redact?
                          (str "Source document unavailable for " source_id)
                          (str "Source document unavailable for " source_id (when path (str ":" path))))
               :pinned-hashes hashes})
       opts)

      (and (nil? span) (nil? output_scope))
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :invalid-anchor
               :message "Citation anchor is missing required :span selector"
               :pinned-hashes hashes})
       opts)

      (nil? hashes)
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :invalid-anchor
               :message "Citation anchor is missing required :hashes"
               :pinned-hashes hashes})
       opts)

      :else
      (let [bytes-res (markdown/->utf8-bytes raw-source)]
        (if (result/err? bytes-res)
          (build-drift-item
           (merge common
                  {:whole-file? whole-file?
                   :status :quote-drift
                   :reason :missing-file
                   :message (if redact?
                              "Source document encoding is invalid"
                              (-> bytes-res :errors first :message))
                   :pinned-hashes hashes})
           opts)
          (let [^bytes raw-bytes (:value bytes-res)
                observed-file-sha (hash/sha256-bytes raw-bytes)
                anchor-res (anchor/resolve-anchor raw-bytes
                                                  {:output_scope output_scope
                                                   :container container
                                                   :span span}
                                                  {:parser (:parser opts)})]
            (if (result/err? anchor-res)
              (let [err-info (first (:errors anchor-res))
                    reason (get anchor-error->reason (:code err-info) :invalid-anchor)
                    actual-text (actual-text-for-failed-anchor (:parser opts) raw-bytes output_scope container)
                    diff (unified-diff (or path source_id)
                                       (expected-text-for-diff overlay)
                                       actual-text)]
                (build-drift-item
                 (merge common
                        {:whole-file? whole-file?
                         :status :quote-drift
                         :reason reason
                         :message (if redact?
                                    (get redacted-anchor-messages reason "Anchor resolution failed")
                                    (:message err-info))
                         :pinned-hashes hashes
                         :observed-hashes {:file_sha256 observed-file-sha}
                         :diff diff})
                 opts))
              (let [{:keys [hashes container quote] :as resolved} (:value anchor-res)
                    observed-hashes hashes
                    pinned-hashes (:hashes overlay)
                    file-match? (and (= (:file_sha256 pinned-hashes)
                                        (:file_sha256 observed-hashes))
                                     (or (nil? snapshot-sha)
                                         (= snapshot-sha (:file_sha256 observed-hashes))))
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
                    {:keys [status reason rewrap_only]}
                    (classify-hashes file-match?
                                     container-exact-match?
                                     container-norm-match?
                                     quote-match?)
                    diff (when (= status :quote-drift)
                           (let [expected (or (:pinned_container_text overlay)
                                              (:pinned_text overlay)
                                              (get-in overlay [:span :exact])
                                              "")
                                 actual (if (some? (:pinned_container_text overlay))
                                          (or (:text container) (:target_text resolved))
                                          quote)]
                             (unified-diff (or path source_id) expected actual)))]
                (build-drift-item
                 (merge common
                        {:whole-file? whole-file?
                         :status status
                         :reason reason
                         :rewrap-only? rewrap_only
                         :pinned-hashes pinned-hashes
                         :observed-hashes observed-hashes
                         :diff diff})
                 opts)))))))))

(defn evaluate-citation
  "Evaluates a single citation against `sources-map` (may be nil for
  self-contained citations) and offline `source-store` `(fn [source-id path overlay])`."
  ([citation sources-map source-store]
   (evaluate-citation citation sources-map source-store {}))
  ([citation sources-map source-store opts]
   (let [resolved-opts (resolve-drift-opts opts)
         overlay-res (merge-source-overlay sources-map citation)]
     (if (result/err? overlay-res)
       (let [err-info (first (:errors overlay-res))]
         (build-drift-item
          (cond-> {:source_id (:source_id citation)
                   :status :quote-drift
                   :reason :source-missing
                   :message (:message err-info)}
            (some? (:citation_id citation)) (assoc :citation_id (:citation_id citation))
            (some? (:path citation)) (assoc :path (:path citation))
            (some? (:disposition citation)) (assoc :disposition (:disposition citation))
            (some? (:hashes citation)) (assoc :pinned_hashes (:hashes citation)))
          resolved-opts))
       (evaluate-resolved-overlay (:value overlay-res) source-store resolved-opts)))))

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
                     (cond-> {:path path
                              :pattern pattern
                              :change change}
                       (some? source_id) (assoc :source_id source_id))))))
       (distinct)
       (sort-by (juxt #(or (:source_id %) "") :path :pattern))
       (vec)))

(defn- build-summary
  [items watch-gaps]
  (let [counts (frequencies (map :status items))]
    {:total (count items)
     :fresh (get counts :fresh 0)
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
  returning a DriftReport map conforming to `:citena/DriftReport`."
  ([citations opts]
   (let [resolved-opts (resolve-drift-opts opts)
         sources-map (:sources opts)
         source-store (:source-store opts)
         items (mapv #(evaluate-citation % sources-map source-store resolved-opts)
                     citations)
         watch-gaps (if (:watch-gaps? resolved-opts)
                      (detect-watch-gaps (or (:watch opts) [])
                                         (or (:source-inventory opts) {}))
                      [])]
     {:schema_version 1
      :strict (:strict? resolved-opts)
      :summary (build-summary items watch-gaps)
      :results items
      :watch_gaps watch-gaps})))
