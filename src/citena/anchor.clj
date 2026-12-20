(ns citena.anchor
  "Strictly deterministic 3-level nested-envelope anchor resolver over raw
  UTF-8 document bytes and a `citena.markdown` adapter.

  Supports logical Markdown AST containers and whole-file anchors (`:container`
  omitted), returning structured `citena.result` errors with zero fuzzy
  guessing and zero `line_range` fallback."
  (:require
   [citena.cli-scope :as cli-scope]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.policy :as policy]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(def ^:private valid-match-modes
  #{:raw_markdown :rendered_text})

(defn html-container?
  "Returns true when `container` is a map selecting an `:html_element` container."
  [container]
  (and (map? container) (= :html_element (:kind container))))

(defn validate-match-mode
  "Validates `match-mode` (`:raw_markdown` or `:rendered_text`) and enforces
  that `:html_element` containers always use `:rendered_text`."
  ([match-mode html-container?]
   (validate-match-mode match-mode html-container? [:span :match_mode]))
  ([match-mode html-container? error-path]
   (cond
     (not (contains? valid-match-modes match-mode))
     (result/err :anchor/invalid-match-mode
                 (str "Anchor :match_mode must be :raw_markdown or :rendered_text, got " (pr-str match-mode))
                 error-path)

     (and html-container? (not= :rendered_text match-mode))
     (result/err :anchor/invalid-match-mode
                 "html_element containers require match_mode :rendered_text (raw_markdown is forbidden)"
                 error-path)

     :else
     (result/ok match-mode))))

(defn scoped->effective-bytes
  "Returns UTF-8 bytes of `scoped-text` when non-nil, otherwise `raw-bytes`."
  ^bytes [^bytes raw-bytes ^String scoped-text]
  (if (some? scoped-text)
    (.getBytes scoped-text StandardCharsets/UTF_8)
    raw-bytes))

(defn- normalize-heading-path
  [heading-path]
  (mapv markdown/slugify-heading heading-path))

(defn locate-container
  "Locates a single logical Markdown AST container inside parsed `containers`
  matching structural address `selector`, returning a `citena.result`."
  [containers {:keys [kind heading_path index lang occurrence] :as selector}]
  (cond
    (not (contains? markdown/container-kinds kind))
    (result/err :anchor/unsupported-container
                (str "Unsupported container kind: " (pr-str kind))
                [:container :kind])

    (and (= kind :heading_section) (empty? heading_path))
    (result/err :anchor/invalid-container
                "heading_section container requires a non-empty heading_path"
                [:container :heading_path])

    :else
    (let [query-path (when (some? heading_path)
                       (normalize-heading-path heading_path))
          candidates
          (case kind
            :heading_section
            (if (some? occurrence)
              (filterv #(and (= :heading_section (:kind %))
                             (= query-path (:base-slug-path %)))
                       containers)
              (filterv #(and (= :heading_section (:kind %))
                             (= query-path (:heading-path %)))
                       containers))

            (let [of-kind (filterv #(= kind (:kind %)) containers)
                  by-heading (cond
                               (nil? query-path) of-kind
                               (empty? query-path) (filterv #(empty? (:heading-path %)) of-kind)
                               :else (filterv #(or (= query-path (:heading-path %))
                                                   (and (some? occurrence)
                                                        (= query-path (:base-slug-path %))))
                                              of-kind))
                  by-lang (if (and (= kind :fenced_code) (some? lang))
                            (filterv #(= lang (:lang %)) by-heading)
                            by-heading)]
              (if (some? index)
                (if (nil? query-path)
                  (if (and (integer? index) (<= 0 index) (< index (count by-lang)))
                    [(nth by-lang index)]
                    [])
                  (filterv #(= index (:index %)) by-lang))
                by-lang)))]
      (cond
        (empty? candidates)
        (result/err :anchor/missing-container
                    (str "No container matched selector " (pr-str selector))
                    [:container])

        (some? occurrence)
        (if (and (integer? occurrence) (<= 1 occurrence (count candidates)))
          (result/ok (nth candidates (dec occurrence)))
          (result/err :anchor/missing-container
                      (str "Container occurrence " occurrence " out of range (found " (count candidates) ")")
                      [:container :occurrence]))

        (> (count candidates) 1)
        (result/err :anchor/ambiguous-container
                    (str "Container selector matched " (count candidates) " containers without occurrence index")
                    [:container])

        :else
        (result/ok (first candidates))))))

(def ^:private diagnostic-context-chars 24)

(defn span-context
  "Extracts surrogate-safe surrounding `:prefix` and `:suffix` context strings
  (up to `context-chars` UTF-16 code units each) around `[start, end)`."
  ([^String target-text start end]
   (span-context target-text start end diagnostic-context-chars))
  ([^String target-text start end context-chars]
   (let [p-start (utf8/snap-start-forward target-text (- (int start) (int context-chars)))
         s-end (utf8/snap-end-back target-text (+ (int end) (int context-chars)))]
     {:prefix (subs target-text p-start start)
      :suffix (subs target-text end s-end)})))

(defn- validate-span-shape
  [{:keys [exact start end] :as span-spec}]
  (cond
    (and (some? exact) (or (some? start) (some? end)))
    (result/err :anchor/invalid-span
                "Span selector must specify either :exact or :start/:end, not both"
                [:span])

    (some? exact)
    (if (and (string? exact) (pos? (count exact)))
      (result/ok span-spec)
      (result/err :anchor/invalid-span "Span :exact must be a non-empty string" [:span :exact]))

    (and (some? start) (some? end))
    (if (and (string? start) (pos? (count start))
             (string? end) (pos? (count end)))
      (result/ok span-spec)
      (result/err :anchor/invalid-span
                  "Span :start and :end must be non-empty strings"
                  [:span]))

    :else
    (result/err :anchor/invalid-span
                "Span selector must provide :exact or both :start and :end"
                [:span])))

(defn find-span-matches
  "Finds all deterministic matches of `span-spec` (`:exact` or `:start` + `:end`
  with optional `:prefix` and `:suffix`) inside `target-text`, attaching 1-based
  `:occurrence`, `:start`, `:end`, `:quote`, and surrogate-safe surrounding
  `:prefix`/`:suffix` context diagnostics to every candidate match."
  ([^String target-text span-spec]
   (find-span-matches target-text span-spec {}))
  ([^String target-text {:keys [exact start end prefix suffix] :as span-spec}
    {:keys [context-chars] :or {context-chars diagnostic-context-chars}}]
   (result/let-ok [_ (validate-span-shape span-spec)]
     (let [format-matches (fn [candidates kind-label unbordered-count]
                            (let [filtered (into []
                                                 (keep (fn [{:keys [start end quote]}]
                                                         (when (and (utf8/prefix-matches? target-text start prefix)
                                                                    (utf8/suffix-matches? target-text end suffix))
                                                           (merge {:start start
                                                                   :end end
                                                                   :quote quote}
                                                                  (span-context target-text start end context-chars)))))
                                                 candidates)]
                              (result/ok {:kind-label kind-label
                                          :unbordered-count unbordered-count
                                          :matches (vec (map-indexed (fn [i m] (assoc m :occurrence (inc i))) filtered))})))]
       (if (some? exact)
         (let [raw-hits (utf8/find-all-indices target-text exact 0)
               elen (.length ^String exact)]
           (format-matches (map (fn [pos] {:start pos :end (+ pos elen) :quote exact}) raw-hits)
                           "exact text"
                           (count raw-hits)))
         (let [start-hits (utf8/find-all-indices target-text start 0)
               slen (.length ^String start)
               elen (.length ^String end)
               unbordered-pairs
               (into []
                     (keep (fn [s-pos]
                             (let [e-pos (.indexOf target-text ^String end (int (+ s-pos slen)))]
                               (when (not (neg? e-pos))
                                 (let [end-pos (+ e-pos elen)]
                                   {:start s-pos
                                    :end end-pos
                                    :quote (subs target-text s-pos end-pos)})))))
                     start-hits)]
           (format-matches unbordered-pairs
                           "start/end borders"
                           (count unbordered-pairs))))))))

(defn select-occurrence
  "Selects a single unambiguous match from `matches` using optional 1-based
  `occurrence`, returning structured `:anchor/border-mismatch`,
  `:anchor/missing-span`, or `:anchor/ambiguous-span` errors on failure."
  [matches occurrence match-count-when-unbordered kind-label]
  (cond
    (empty? matches)
    (if (pos? match-count-when-unbordered)
      (result/err :anchor/border-mismatch
                  (str "Span " kind-label " existed but did not satisfy prefix/suffix borders")
                  [:span])
      (result/err :anchor/missing-span
                  (str "Span " kind-label " not found inside target text")
                  [:span]))

    (some? occurrence)
    (if (and (integer? occurrence) (<= 1 occurrence (count matches)))
      (result/ok (nth matches (dec occurrence)))
      (result/err :anchor/missing-span
                  (str "Span occurrence " occurrence " out of range (found " (count matches) ")")
                  [:span :occurrence]))

    (> (count matches) 1)
    (result/errors
     [(assoc (result/error :anchor/ambiguous-span
                           (str "Span selector matched " (count matches) " occurrences; specify :occurrence or tighter borders")
                           [:span])
             :candidates matches)])

    :else
    (result/ok (first matches))))

(defn resolve-span
  "Extracts a quoted substring deterministically from `target-text` using
  border selectors (`:exact` or `:start` + `:end`, optional `:prefix`,
  `:suffix`, and 1-based `:occurrence`)."
  [^String target-text {:keys [occurrence] :as span-spec}]
  (result/let-ok [{:keys [kind-label unbordered-count matches]}
                  (find-span-matches target-text span-spec)]
    (select-occurrence matches occurrence unbordered-count kind-label)))

(defn resolve-level2-target-text
  "Resolves the target text string for `match-mode` (`:raw_markdown` or
  `:rendered_text`) from a Level 2 map returned by `resolve-container-level`."
  [{:keys [effective-bytes container-node scoped-text]} match-mode
   {:keys [parser decoded-text rendered-doc-text] :as opts}]
  (cond
    (some? container-node)
    (result/ok (if (= :rendered_text match-mode)
                 (:rendered-text container-node)
                 (:text container-node)))

    (and (some? scoped-text) (= :raw_markdown match-mode))
    (result/ok scoped-text)

    (and (= :raw_markdown match-mode) (some? decoded-text))
    (result/ok decoded-text)

    (and (= :rendered_text match-mode) (some? rendered-doc-text))
    (result/ok rendered-doc-text)

    (= :rendered_text match-mode)
    (markdown/render-plain-text (or parser (commonmark/parser)) effective-bytes)

    :else
    (markdown/decode-utf8 effective-bytes (select-keys opts [:max-file-bytes]))))

(defn validate-span-spec
  "Validates the structural shape of a `:span` selector (including optional
  `:prefix`, `:suffix`, and `:occurrence` types) before parsing or
  short-circuiting."
  [{:keys [prefix suffix occurrence] :as span-spec}]
  (cond
    (not (map? span-spec))
    (result/err :anchor/invalid-span "Anchor :span must be a map" [:span])

    (and (some? prefix) (not (string? prefix)))
    (result/err :anchor/invalid-span "Span :prefix must be a string" [:span :prefix])

    (and (some? suffix) (not (string? suffix)))
    (result/err :anchor/invalid-span "Span :suffix must be a string" [:span :suffix])

    (and (some? occurrence) (not (and (integer? occurrence) (pos? occurrence))))
    (result/err :anchor/invalid-span
                "Span :occurrence must be a 1-based positive integer"
                [:span :occurrence])

    :else
    (validate-span-shape span-spec)))

(defn validate-container-selector
  "Validates structural container selector invariants (supported `:kind`,
  non-empty `heading_path` for `:heading_section`, or standard CSS subset for
  `:html_element`) without parsing the document."
  [container]
  (cond
    (nil? container)
    (result/ok nil)

    (not (map? container))
    (result/err :anchor/invalid-container "Container selector must be a map" [:container])

    (= :html_element (:kind container))
    (html/validate-container-spec container)

    (not (contains? markdown/container-kinds (:kind container)))
    (result/err :anchor/unsupported-container
                (str "Unsupported container kind: " (pr-str (:kind container)))
                [:container :kind])

    (and (= :heading_section (:kind container)) (empty? (:heading_path container)))
    (result/err :anchor/invalid-container
                "heading_section container requires a non-empty heading_path"
                [:container :heading_path])

    :else
    (result/ok container)))

(defn validate-anchor-spec
  "Validates `{:output_scope :container :span}` pre-parse invariants (required
  `:span` or `:output_scope`, valid `:match_mode`, `:html_element` requiring
  `:rendered_text`, valid span shape, and valid container selector)."
  [{:keys [output_scope container span]}]
  (let [has-scope? (some? output_scope)
        has-span? (some? span)
        is-html? (html-container? container)
        match-mode (if has-span?
                     (when (map? span) (:match_mode span))
                     (if is-html? :rendered_text :raw_markdown))]
    (if (or (and (not has-scope?) (not (map? span)))
            (and has-span? (not (map? span))))
      (result/err :anchor/invalid-span "Anchor :span must be a map" [:span])
      (result/let-ok [_ (if (or has-span? is-html?)
                          (validate-match-mode match-mode is-html?)
                          (result/ok match-mode))
                      _ (if has-scope?
                          (cli-scope/validate-output-scope output_scope)
                          (result/ok nil))
                      _ (if has-span?
                          (validate-span-spec span)
                          (result/ok nil))
                      _ (validate-container-selector container)]
        (result/ok {:has-scope? has-scope?
                    :has-span? has-span?
                    :html-container? is-html?
                    :match-mode match-mode})))))

(defn parse-document
  "Parses raw UTF-8 document bytes into a reusable, immutable parsed
  representation for `doc-kind` (`:html`, `:markdown`, or
  `:markdown-plain-text`)."
  ([doc-kind ^bytes raw-bytes]
   (parse-document doc-kind raw-bytes {}))
  ([doc-kind ^bytes raw-bytes {:keys [parser] :or {parser (commonmark/parser)} :as opts}]
   (case doc-kind
     :html
     (result/map-ok
      (html/parse-document raw-bytes (select-keys opts [:max-file-bytes :max-ast-nodes]))
      (fn [parsed] {:kind :html :parsed parsed}))

     :markdown
     (result/map-ok
      (markdown/parse-containers parser raw-bytes)
      (fn [containers] {:kind :markdown :containers containers}))

     :markdown-plain-text
     (result/map-ok
      (markdown/render-plain-text parser raw-bytes)
      (fn [rendered] {:kind :markdown-plain-text :rendered-text rendered}))

     (result/err :anchor/invalid-container
                 (str "Unsupported parse document kind: " (pr-str doc-kind))))))

(defn scrub-container-node
  "Applies bounded `ignore-spans` scrubbing to a resolved HTML or Markdown
  `container-node`, updating `:text`, `:rendered-text`, `:raw-bytes`, and
  `:ignore-span-counts` / `:rendered-ignore-span-counts`."
  [container-node ignore-spans scrub-opts]
  (cond
    (or (nil? container-node) (empty? ignore-spans))
    (result/ok container-node)

    (= :html_element (:kind container-node))
    (result/map-ok
     (policy/scrub-volatile-spans (:rendered-text container-node) ignore-spans scrub-opts)
     (fn [{:keys [text rule-counts]}]
       (assoc container-node
              :text text
              :rendered-text text
              :raw-bytes (.getBytes ^String text StandardCharsets/UTF_8)
              :ignore-span-counts rule-counts)))

    :else
    (result/let-ok [{raw-text :text raw-counts :rule-counts}
                    (policy/scrub-volatile-spans (:text container-node) ignore-spans scrub-opts)
                    :let [orig-rendered (:rendered-text container-node)]
                    {rendered-text :text rendered-counts :rule-counts}
                    (if (string/blank? orig-rendered)
                      (result/ok {:text orig-rendered :rule-counts raw-counts})
                      (policy/scrub-volatile-spans orig-rendered ignore-spans scrub-opts))]
      (result/ok
       (assoc container-node
              :text raw-text
              :rendered-text rendered-text
              :raw-bytes (.getBytes ^String raw-text StandardCharsets/UTF_8)
              :ignore-span-counts raw-counts
              :rendered-ignore-span-counts rendered-counts)))))

(defn resolve-container-level
  "Resolves Level 2 projection (`:output_scope`) and/or container
  (`:container`) against `raw-bytes`, reusing pre-projected `:scoped` and/or
  pre-parsed `:parsed-doc` from `opts` when provided, and applying bounded
  `:ignore-spans` scrubbing to the extracted Level 2 text kernel prior to
  computing `container_exact_sha256`, `container_norm_sha256`, and Level 3
  spans.

  Returns `{:ok true :value {:scoped-text ... :effective-bytes ...
  :container-node ... :container-exact-sha256 ... :container-norm-sha256 ...
  :scoped-exact-sha256 ... :ignore-span-counts ...}}`."
  ([^bytes raw-bytes spec]
   (resolve-container-level raw-bytes spec {}))
  ([^bytes raw-bytes {:keys [output_scope container]}
    {:keys [parser parsed-doc scoped ignore-spans max-ignore-span-chars]
     :or {parser (commonmark/parser)} :as opts}]
   (let [has-scope? (some? output_scope)
         is-html? (html-container? container)
         scrub-opts (when (some? max-ignore-span-chars)
                      {:max-ignore-span-chars max-ignore-span-chars})]
     (result/let-ok [scoped-val (cond
                                  (not has-scope?) (result/ok nil)
                                  (some? scoped) (result/ok scoped)
                                  :else (cli-scope/project-bytes raw-bytes output_scope))
                     :let [^String raw-scoped-text (:text scoped-val)
                           ^bytes effective-bytes (scoped->effective-bytes raw-bytes raw-scoped-text)]
                     raw-container-node (cond
                                          is-html?
                                          (if (and (= :html (:kind parsed-doc)) (some? (:parsed parsed-doc)))
                                            (html/resolve-container-from-doc (:parsed parsed-doc) container)
                                            (html/resolve-container effective-bytes
                                                                    container
                                                                    (select-keys opts [:max-file-bytes :max-ast-nodes])))

                                          (some? container)
                                          (if (and (= :markdown (:kind parsed-doc)) (some? (:containers parsed-doc)))
                                            (locate-container (:containers parsed-doc) container)
                                            (result/bind (markdown/parse-containers parser effective-bytes)
                                                         #(locate-container % container)))

                                          :else
                                          (result/ok nil))]
       (cond
         (some? raw-container-node)
         (result/map-ok
          (scrub-container-node raw-container-node ignore-spans scrub-opts)
          (fn [container-node]
            (cond-> {:effective-bytes effective-bytes
                     :container-node container-node
                     :container-exact-sha256 (hash/sha256-bytes (:raw-bytes container-node))
                     :container-norm-sha256 (hash/container-norm-sha256
                                             (:kind container-node)
                                             (:text container-node))}
              has-scope?
              (assoc :scoped-text raw-scoped-text
                     :scoped-exact-sha256 (hash/sha256-string raw-scoped-text))
              (seq (:ignore-span-counts container-node))
              (assoc :ignore-span-counts (:ignore-span-counts container-node)))))

         (and has-scope? (seq ignore-spans))
         (result/map-ok
          (policy/scrub-volatile-spans raw-scoped-text ignore-spans scrub-opts)
          (fn [{:keys [text rule-counts]}]
            {:effective-bytes (.getBytes ^String text StandardCharsets/UTF_8)
             :container-node nil
             :scoped-text text
             :scoped-exact-sha256 (hash/sha256-string text)
             :ignore-span-counts rule-counts}))

         :else
         (result/ok
          (cond-> {:effective-bytes effective-bytes
                   :container-node nil}
            has-scope?
            (assoc :scoped-text raw-scoped-text
                   :scoped-exact-sha256 (hash/sha256-string raw-scoped-text)))))))))

(defn resolve-span-level
  "Resolves Level 3 span extraction against a resolved Level 2 map from
  `resolve-container-level`, returning the complete resolved anchor map with
  `hashes` (`file_sha256`, optional `container_exact_sha256` and
  `container_norm_sha256`, and `quote_sha256`)."
  ([file-sha container-level {:keys [output_scope container span]} opts]
   (let [has-scope? (some? output_scope)
         has-span? (some? span)
         match-mode (if has-span?
                      (:match_mode span)
                      (if (html-container? container) :rendered_text :raw_markdown))
         {:keys [container-node scoped-text
                 container-exact-sha256 container-norm-sha256
                 ignore-span-counts]} container-level]
     (result/let-ok [^String target-text (resolve-level2-target-text container-level match-mode opts)
                     {:keys [quote start end occurrence]}
                     (if has-span?
                       (resolve-span target-text span)
                       (result/ok {:quote target-text
                                   :start 0
                                   :end (.length target-text)
                                   :occurrence 1}))]
       (let [quote-sha (hash/sha256-string quote)
             hashes (cond-> {:file_sha256 file-sha
                             :quote_sha256 quote-sha}
                      (some? container-node)
                      (assoc :container_exact_sha256 container-exact-sha256
                             :container_norm_sha256 container-norm-sha256))
             counts (cond
                      (and (some? container-node) (= :rendered_text match-mode)
                           (seq (:rendered-ignore-span-counts container-node)))
                      (:rendered-ignore-span-counts container-node)

                      (seq ignore-span-counts)
                      ignore-span-counts

                      :else nil)]
         (result/ok
          (medley/assoc-some {:quote quote
                              :match_mode match-mode
                              :target_text target-text
                              :span_offsets {:start start :end end}
                              :occurrence occurrence
                              :hashes hashes}
                             :scoped_text (when has-scope? scoped-text)
                             :container container-node
                             :ignore_span_counts (when (seq counts) counts))))))))

(defn resolve-anchor
  "Resolves a 3-level nested-envelope anchor against raw UTF-8 document bytes.

  Level 1: `file_sha256` over raw source bytes.
  Projection (optional): `output_scope` deterministic CLI stdout projection
           applied before container/span resolution.
  Level 2: optional logical Markdown AST container (`container_exact_sha256`
           and `container_norm_sha256` omitted for whole-file anchors).
  Level 3: exact or border-delimited substring in explicit `:match_mode`
           (`:raw_markdown` or `:rendered_text`), or the entire `output_scope`
           projection when `:output_scope` is present and `:span` is omitted."
  ([doc-input anchor-spec]
   (resolve-anchor doc-input anchor-spec {}))
  ([doc-input anchor-spec opts]
   (result/let-ok [_ (validate-anchor-spec anchor-spec)
                   ^bytes raw-bytes (markdown/->utf8-bytes doc-input)
                   container-level (resolve-container-level raw-bytes anchor-spec opts)]
     (resolve-span-level (hash/sha256-bytes raw-bytes) container-level anchor-spec opts))))
