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
   [citena.result :as result])
  (:import
   (java.nio.charset StandardCharsets)))

(def ^:private valid-match-modes
  #{:raw_markdown :rendered_text})

(defn- find-all-indices
  [^String haystack ^String needle from-idx]
  (if (empty? needle)
    []
    (loop [pos (int from-idx)
           acc []]
      (let [hit (.indexOf haystack needle pos)]
        (if (neg? hit)
          acc
          (recur (inc hit) (conj acc hit)))))))

(defn- prefix-matches?
  [^String text start-idx ^String prefix]
  (if (empty? prefix)
    true
    (and (>= start-idx (.length prefix))
         (= prefix (subs text (- start-idx (.length prefix)) start-idx)))))

(defn- suffix-matches?
  [^String text end-idx ^String suffix]
  (if (empty? suffix)
    true
    (and (<= (+ end-idx (.length suffix)) (.length text))
         (= suffix (subs text end-idx (+ end-idx (.length suffix)))))))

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

(defn- surrogate-safe-start
  [^String s idx]
  (let [i (max 0 (min (.length s) (int idx)))]
    (if (and (pos? i)
             (< i (.length s))
             (Character/isLowSurrogate (.charAt s i))
             (Character/isHighSurrogate (.charAt s (dec i))))
      (inc i)
      i)))

(defn- surrogate-safe-end
  [^String s idx]
  (let [i (max 0 (min (.length s) (int idx)))]
    (if (and (pos? i)
             (< i (.length s))
             (Character/isLowSurrogate (.charAt s i))
             (Character/isHighSurrogate (.charAt s (dec i))))
      (dec i)
      i)))

(defn span-context
  "Extracts surrogate-safe surrounding `:prefix` and `:suffix` context strings
  (up to `context-chars` UTF-16 code units each) around `[start, end)`."
  ([^String target-text start end]
   (span-context target-text start end diagnostic-context-chars))
  ([^String target-text start end context-chars]
   (let [p-start (surrogate-safe-start target-text (- (int start) (int context-chars)))
         s-end (surrogate-safe-end target-text (+ (int end) (int context-chars)))]
     {:prefix (subs target-text p-start start)
      :suffix (subs target-text end s-end)})))

(defn find-span-matches
  "Finds all deterministic matches of `span-spec` (`:exact` or `:start` + `:end`
  with optional `:prefix` and `:suffix`) inside `target-text`, attaching 1-based
  `:occurrence`, `:start`, `:end`, `:quote`, and surrogate-safe surrounding
  `:prefix`/`:suffix` context diagnostics to every candidate match."
  ([^String target-text span-spec]
   (find-span-matches target-text span-spec {}))
  ([^String target-text {:keys [exact start end prefix suffix]} {:keys [context-chars]
                                                                 :or {context-chars diagnostic-context-chars}}]
   (cond
     (and (some? exact) (or (some? start) (some? end)))
     (result/err :anchor/invalid-span
                 "Span selector must specify either :exact or :start/:end, not both"
                 [:span])

     (some? exact)
     (if (or (not (string? exact)) (empty? exact))
       (result/err :anchor/invalid-span "Span :exact must be a non-empty string" [:span :exact])
       (let [raw-hits (find-all-indices target-text exact 0)
             elen (.length ^String exact)
             filtered (into []
                            (keep (fn [pos]
                                    (let [end-pos (+ pos elen)]
                                      (when (and (prefix-matches? target-text pos prefix)
                                                 (suffix-matches? target-text end-pos suffix))
                                        (merge {:start pos
                                                :end end-pos
                                                :quote exact}
                                               (span-context target-text pos end-pos context-chars))))))
                            raw-hits)
             indexed (vec (map-indexed (fn [i m] (assoc m :occurrence (inc i))) filtered))]
         (result/ok {:kind-label "exact text"
                     :unbordered-count (count raw-hits)
                     :matches indexed})))

     (and (some? start) (some? end))
     (if (or (not (string? start)) (empty? start)
             (not (string? end)) (empty? end))
       (result/err :anchor/invalid-span
                   "Span :start and :end must be non-empty strings"
                   [:span])
       (let [start-hits (find-all-indices target-text start 0)
             slen (.length ^String start)
             elen (.length ^String end)
             unbordered-pairs
             (into []
                   (keep (fn [s-pos]
                           (let [after-start (+ s-pos slen)
                                 e-pos (.indexOf target-text ^String end (int after-start))]
                             (when (not (neg? e-pos))
                               {:start s-pos
                                :end (+ e-pos elen)}))))
                   start-hits)
             filtered
             (into []
                   (keep (fn [{:keys [start end]}]
                           (when (and (prefix-matches? target-text start prefix)
                                      (suffix-matches? target-text end suffix))
                             (merge {:start start
                                     :end end
                                     :quote (subs target-text start end)}
                                    (span-context target-text start end context-chars)))))
                   unbordered-pairs)
             indexed (vec (map-indexed (fn [i m] (assoc m :occurrence (inc i))) filtered))]
         (result/ok {:kind-label "start/end borders"
                     :unbordered-count (count unbordered-pairs)
                     :matches indexed})))

     :else
     (result/err :anchor/invalid-span
                 "Span selector must provide :exact or both :start and :end"
                 [:span]))))

(defn- select-occurrence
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
  (result/bind
   (find-span-matches target-text span-spec)
   (fn [{:keys [kind-label unbordered-count matches]}]
     (select-occurrence matches occurrence unbordered-count kind-label))))

(defn- resolve-target-for-mode
  [parser raw-bytes container-node match-mode]
  (if (some? container-node)
    (case match-mode
      :raw_markdown (result/ok (:text container-node))
      :rendered_text (result/ok (:rendered-text container-node)))
    (case match-mode
      :raw_markdown (markdown/decode-utf8 raw-bytes)
      :rendered_text (markdown/render-plain-text parser raw-bytes))))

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
  ([doc-input {:keys [output_scope container span]} {:keys [parser] :or {parser (commonmark/parser)} :as opts}]
   (let [has-scope? (some? output_scope)
         has-span? (some? span)
         html-container? (and (map? container) (= :html_element (:kind container)))
         match-mode (if has-span?
                      (:match_mode span)
                      (if html-container? :rendered_text :raw_markdown))]
     (cond
       (and (not has-scope?) (not (map? span)))
       (result/err :anchor/invalid-span "Anchor :span must be a map" [:span])

       (and has-span? (not (map? span)))
       (result/err :anchor/invalid-span "Anchor :span must be a map" [:span])

       (and has-span? (not (contains? valid-match-modes match-mode)))
       (result/err :anchor/invalid-match-mode
                   (str "Anchor :match_mode must be :raw_markdown or :rendered_text, got " (pr-str match-mode))
                   [:span :match_mode])

       (and html-container? (not= :rendered_text match-mode))
       (result/err :anchor/invalid-match-mode
                   "html_element containers require match_mode :rendered_text (raw_markdown is forbidden)"
                   [:span :match_mode])

       :else
       (result/bind
        (markdown/->utf8-bytes doc-input)
        (fn [^bytes raw-bytes]
          (let [file-sha (hash/sha256-bytes raw-bytes)
                scope-res (if has-scope?
                            (cli-scope/project-bytes raw-bytes output_scope)
                            (result/ok nil))]
            (result/bind
             scope-res
             (fn [scoped]
               (let [^String scoped-text (:text scoped)
                     ^bytes effective-bytes (if has-scope?
                                              (.getBytes scoped-text StandardCharsets/UTF_8)
                                              raw-bytes)
                     container-res (cond
                                     html-container?
                                     (html/resolve-container effective-bytes
                                                             container
                                                             (select-keys opts [:max-file-bytes :max-ast-nodes]))

                                     (some? container)
                                     (result/bind (markdown/parse-containers parser effective-bytes)
                                                  #(locate-container % container))

                                     :else
                                     (result/ok nil))]
                 (result/bind
                  container-res
                  (fn [container-node]
                    (result/bind
                     (if (and has-scope? (nil? container-node) (= :raw_markdown match-mode))
                       (result/ok scoped-text)
                       (resolve-target-for-mode parser effective-bytes container-node match-mode))
                     (fn [^String target-text]
                       (let [span-res (if has-span?
                                        (resolve-span target-text span)
                                        (result/ok {:quote target-text
                                                    :start 0
                                                    :end (.length target-text)
                                                    :occurrence 1}))]
                         (result/map-ok
                          span-res
                          (fn [{:keys [quote start end occurrence]}]
                            (let [quote-sha (hash/sha256-string quote)
                                  hashes (cond-> {:file_sha256 file-sha
                                                  :quote_sha256 quote-sha}
                                           (some? container-node)
                                           (assoc :container_exact_sha256 (hash/sha256-bytes (:raw-bytes container-node))
                                                  :container_norm_sha256 (hash/container-norm-sha256
                                                                          (:kind container-node)
                                                                          (:text container-node))))]
                              (cond-> {:quote quote
                                       :match_mode match-mode
                                       :target_text target-text
                                       :span_offsets {:start start :end end}
                                       :occurrence occurrence
                                       :hashes hashes}
                                has-scope? (assoc :scoped_text scoped-text)
                                (some? container-node) (assoc :container container-node))))))))))))))))))))
