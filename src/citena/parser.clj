(ns citena.parser
  "Format-indexed `ContentParser` protocol and immutable built-in backend
  registry unifying Markdown (`commonmark-java`), HTML (`org.jsoup/jsoup`),
  JSON (RFC 6901 + RFC 8785 JCS), and CLI `output_scope` projections behind one
  deep module.

  `citena.hash` and `citena.drift/classification-table` remain strictly outside
  this seam: parsers produce canonical container slices and plain text only."
  (:require
   [citena.cli-scope :as cli-scope]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.json-parser :as json-parser]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [citena.utf8 :as utf8])
  (:import
   (citena.cli_scope CliScopeParser)
   (citena.html HtmlParser)
   (citena.json_parser JsonContentParser)
   (citena.markdown.commonmark CommonMarkAdapter)
   (java.nio.charset StandardCharsets)))

(defprotocol ContentParser
  "Format-agnostic pure content parser operating on UTF-8 bytes and closed
  selector maps, returning `citena.result` envelopes."
  (list-containers [parser raw-bytes opts]
    "Lists addressable containers with format-specific addresses, offsets, and
    kernels wrapped in a `citena.result` envelope.")
  (extract-container [parser raw-bytes selector opts]
    "Resolves a single unambiguous container selector into a canonical map
    `{:kind :address :raw-bytes :text :rendered-text :normalization-mode ...}`
    wrapped in a `citena.result` envelope.")
  (render-plain-text [parser raw-bytes selector opts]
    "Renders deterministic plain text for `selector` (or the whole document when
    `selector` is nil) wrapped in a `citena.result` envelope."))

(defprotocol CachedContentParser
  "Optional pre-parse document caching capability for `ContentParser` backends."
  (parse-document [parser raw-bytes opts]
    "Parses `raw-bytes` into an immutable reusable document representation
    wrapped in a `citena.result` envelope.")
  (extract-container-from-doc [parser parsed-doc selector opts]
    "Resolves `selector` against an already-parsed document returned by
    `parse-document`, wrapped in a `citena.result` envelope.")
  (render-plain-text-from-doc [parser parsed-doc selector opts]
    "Renders plain text for `selector` (or the whole document when `selector`
    is nil) from an already-parsed document, wrapped in a `citena.result`
    envelope."))

(defn supports-document-cache?
  "Returns true when `parser` implements `CachedContentParser`."
  [parser]
  (boolean (and (some? parser) (satisfies? CachedContentParser parser))))

(def container-kind->format
  "Maps canonical container or output_scope `:kind` keywords to parser format keys."
  {:heading_section :markdown
   :paragraph :markdown
   :list_item :markdown
   :blockquote :markdown
   :fenced_code :markdown
   :table :markdown
   :html_element :html
   :json_pointer :json
   :columns :cli
   :border_section :cli})

(defn format-for-container-kind
  "Returns the registered parser format keyword for `kind`, or nil if unknown."
  [kind]
  (get container-kind->format kind))

(defn format-for-selector
  "Returns the registered parser format keyword for selector map `selector`
  (checking explicit `:format` first, then `:kind`), or nil if unknown."
  [selector]
  (cond
    (keyword? selector) selector
    (map? selector) (or (:format selector)
                        (get container-kind->format (:kind selector)))
    :else nil))

(defn normalization-mode-for
  "Returns `:prose` for prose container kinds and `:verbatim` for line-sensitive
  or canonical JSON container kinds."
  [kind]
  (if (contains? hash/prose-container-kinds kind)
    :prose
    :verbatim))

(defn- assoc-normalization-mode
  [container]
  (if (and (map? container) (not (contains? container :normalization-mode)))
    (assoc container :normalization-mode (normalization-mode-for (:kind container)))
    container))

(defn- merge-limits
  [default-limits opts]
  (let [opt-limits (select-keys (or opts {}) [:max-file-bytes :max-ast-nodes])]
    (merge default-limits opt-limits)))

(defn- commonmark-with-opts
  [adapter opts]
  (let [eff-limits (merge-limits (:limits adapter) opts)]
    (if (= eff-limits (:limits adapter))
      adapter
      (assoc adapter :limits eff-limits))))

(extend-protocol ContentParser
  CommonMarkAdapter
  (list-containers [this raw-bytes opts]
    (result/map-ok
     (commonmark/parse-containers (commonmark-with-opts this opts) raw-bytes)
     #(mapv assoc-normalization-mode %)))
  (extract-container [this raw-bytes selector opts]
    (result/let-ok [containers (list-containers this raw-bytes opts)
                    node (markdown/locate-container containers selector)]
      (result/ok (assoc-normalization-mode node))))
  (render-plain-text [this raw-bytes selector opts]
    (if (some? selector)
      (result/map-ok (extract-container this raw-bytes selector opts) :rendered-text)
      (commonmark/render-plain-text (commonmark-with-opts this opts) raw-bytes)))

  HtmlParser
  (list-containers [this raw-bytes opts]
    (let [eff-opts (merge-limits (:limits this) opts)
          selector (or (:selector opts) (:container opts))]
      (if (map? selector)
        (result/map-ok
         (html/inspect-containers raw-bytes selector eff-opts)
         (fn [{:keys [occurrences]}]
           (mapv assoc-normalization-mode occurrences)))
        (result/err :anchor/invalid-container
                    "HTML container listing requires a :selector or :container map"
                    [:container]))))
  (extract-container [this raw-bytes selector opts]
    (let [eff-opts (merge-limits (:limits this) opts)]
      (result/map-ok
       (html/resolve-container raw-bytes selector eff-opts)
       assoc-normalization-mode)))
  (render-plain-text [this raw-bytes selector opts]
    (let [eff-opts (merge-limits (:limits this) opts)]
      (if (some? selector)
        (result/map-ok (html/resolve-container raw-bytes selector eff-opts) :rendered-text)
        (html/render-document-text raw-bytes eff-opts))))

  JsonContentParser
  (list-containers [this raw-bytes opts]
    (json-parser/list-containers raw-bytes (merge-limits (:limits this) opts)))
  (extract-container [this raw-bytes selector opts]
    (json-parser/extract-container raw-bytes selector (merge-limits (:limits this) opts)))
  (render-plain-text [this raw-bytes selector opts]
    (json-parser/render-plain-text raw-bytes selector (merge-limits (:limits this) opts)))

  CliScopeParser
  (list-containers [_ _raw-bytes _opts]
    (result/ok []))
  (extract-container [_ raw-bytes selector _opts]
    (result/map-ok
     (cli-scope/project-bytes raw-bytes selector)
     (fn [{:keys [text kind]}]
       (let [bs (.getBytes ^String text StandardCharsets/UTF_8)]
         {:kind kind
          :address selector
          :byte-start 0
          :byte-end (alength bs)
          :raw-bytes bs
          :text text
          :rendered-text text
          :normalization-mode :verbatim}))))
  (render-plain-text [this raw-bytes selector opts]
    (if (some? selector)
      (result/map-ok (cli-scope/project-bytes raw-bytes selector) :text)
      (let [eff-opts (merge-limits (:limits this) opts)]
        (result/map-ok (utf8/decode-input raw-bytes (select-keys eff-opts [:max-file-bytes]))
                       :text)))))

(extend-protocol CachedContentParser
  CommonMarkAdapter
  (parse-document [this raw-bytes opts]
    (result/map-ok
     (commonmark/parse-document (commonmark-with-opts this opts) raw-bytes)
     (fn [doc]
       (update doc :containers #(mapv assoc-normalization-mode %)))))
  (extract-container-from-doc [_ parsed-doc selector _opts]
    (result/map-ok
     (markdown/locate-container (:containers parsed-doc) selector)
     assoc-normalization-mode))
  (render-plain-text-from-doc [_ parsed-doc selector _opts]
    (if (some? selector)
      (result/map-ok
       (markdown/locate-container (:containers parsed-doc) selector)
       :rendered-text)
      (result/ok (:rendered-text parsed-doc))))

  HtmlParser
  (parse-document [this raw-bytes opts]
    (html/parse-document raw-bytes (merge-limits (:limits this) opts)))
  (extract-container-from-doc [_ parsed-doc selector _opts]
    (result/map-ok
     (html/resolve-container-from-doc parsed-doc selector)
     assoc-normalization-mode))
  (render-plain-text-from-doc [_ parsed-doc selector _opts]
    (if (some? selector)
      (result/map-ok (html/resolve-container-from-doc parsed-doc selector) :rendered-text)
      (result/ok (html/render-document-text-from-doc parsed-doc)))))

(defn default-parsers
  "Returns the immutable built-in format-indexed `ContentParser` registry
  `{:markdown ... :html ... :json ... :cli ...}`."
  ([]
   (default-parsers {}))
  ([opts]
   (let [limit-opts (select-keys (or opts {}) [:max-file-bytes :max-ast-nodes])]
     {:markdown (commonmark/parser limit-opts)
      :html (html/parser limit-opts)
      :json (json-parser/parser limit-opts)
      :cli (cli-scope/parser limit-opts)})))

(defn resolve-parsers
  "Resolves the effective immutable format-indexed parser registry from `opts`,
  merging caller `:parsers` over `default-parsers`."
  ([]
   (default-parsers {}))
  ([opts]
   (let [base (default-parsers opts)
         overrides (:parsers opts)]
     (if (map? overrides) (merge base overrides) base))))

(defn lookup-parser
  "Looks up a `ContentParser` in `parsers` by format keyword or container
  selector map, failing closed with `:parser/unsupported-format` if missing or
  invalid."
  [parsers format-or-selector]
  (let [fmt (format-for-selector format-or-selector)
        p (when (and (map? parsers) (some? fmt))
            (get parsers fmt))]
    (cond
      (nil? fmt)
      (result/err :parser/unsupported-format
                  (str "Cannot determine parser format for " (pr-str format-or-selector))
                  [:container])

      (nil? p)
      (result/err :parser/unsupported-format
                  (str "No ContentParser registered for format " (pr-str fmt))
                  [:parsers fmt])

      (not (satisfies? ContentParser p))
      (result/err :parser/invalid-parser
                  (str "Registered parser for format " (pr-str fmt) " does not implement ContentParser")
                  [:parsers fmt])

      :else
      (result/ok p))))

(defn list-containers-for
  "Lists containers for `raw-bytes` using the parser registered for
  `format-or-selector` in `parsers`."
  ([parsers format-or-selector raw-bytes]
   (list-containers-for parsers format-or-selector raw-bytes {}))
  ([parsers format-or-selector raw-bytes opts]
   (result/bind (lookup-parser parsers format-or-selector)
                #(list-containers % raw-bytes opts))))

(defn extract-container-for
  "Extracts container `selector` from `raw-bytes` using the parser registered
  for `selector` in `parsers`."
  ([parsers selector raw-bytes]
   (extract-container-for parsers selector raw-bytes {}))
  ([parsers selector raw-bytes opts]
   (result/bind (lookup-parser parsers selector)
                #(extract-container % raw-bytes selector opts))))

(defn render-plain-text-for
  "Renders plain text for `raw-bytes` (and optional `selector`) using the parser
  registered for `format-or-selector` in `parsers`."
  ([parsers format-or-selector raw-bytes]
   (render-plain-text-for parsers format-or-selector raw-bytes nil {}))
  ([parsers format-or-selector raw-bytes selector opts]
   (result/bind (lookup-parser parsers format-or-selector)
                #(render-plain-text % raw-bytes selector opts))))
