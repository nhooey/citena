(ns citena.normalizer
  "Pure language-agnostic `Normalizer` protocol `(media_type, raw_bytes, config)
  -> {canonical_text, envelopes[], doc_hash, metadata}`, deterministic
  in-process built-in normalizer registry (`builtin:jsoup`,
  `builtin:commonmark`, `builtin:jcs-json`, `builtin:cli-scope`), media-type
  resolution, and `citena.parser/ContentParser` adapter bridge.

  Built-in normalizers execute strictly in-process with zero subprocess calls;
  external `cmd:<name>` normalizers are injected explicitly via `:normalizers`
  by the thin imperative shell (`citena.shell.normalizer-cmd`)."
  (:require
   [citena.cli-scope :as cli-scope]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.json-parser :as json-parser]
   [citena.markdown.commonmark :as commonmark]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(defprotocol Normalizer
  "Pure language-agnostic document/web normalizer protocol operating on raw
  UTF-8 bytes, RFC 9110 media types, and optional `:citena/NormalizerConfig`
  maps, returning schema-validated `:citena/NormalizerOutput` maps wrapped in a
  `citena.result` envelope."
  (normalizer-id [this]
    "Returns the symbolic normalizer identifier (for example `\"builtin:jsoup\"`).")
  (normalizer-version [this]
    "Returns the deterministic normalizer version string.")
  (supported-media-types [this]
    "Returns the set of canonical lowercase media types supported by this normalizer
    (or `#{\"*/*\"}` for multi-format external plugins).")
  (normalize [this media-type raw-bytes config]
    "Normalizes `raw-bytes` (UTF-8 `byte[]` or `String`) for `media-type` under
    optional `config` map, returning `{:ok true :value {:canonical_text ...
    :envelopes [...] :doc_hash ... :metadata {...}}}`."))

(def builtin-jsoup-id "builtin:jsoup")
(def builtin-commonmark-id "builtin:commonmark")
(def builtin-jcs-json-id "builtin:jcs-json")
(def builtin-cli-scope-id "builtin:cli-scope")

(def builtin-normalizer-ids
  "Set of all built-in in-process normalizer identifiers."
  #{builtin-jsoup-id
    builtin-commonmark-id
    builtin-jcs-json-id
    builtin-cli-scope-id})

(def media-type->format
  "Canonical RFC 9110 media type to `citena.parser` format keyword mapping."
  {"text/html" :html
   "application/xhtml+xml" :html
   "text/markdown" :markdown
   "application/json" :json
   "text/x-cli-output" :cli})

(def format->media-type
  "Canonical `citena.parser` format keyword to default RFC 9110 media type."
  {:html "text/html"
   :markdown "text/markdown"
   :json "application/json"
   :cli "text/x-cli-output"})

(def ^:private extension->media-type
  {".html" "text/html"
   ".htm" "text/html"
   ".xhtml" "application/xhtml+xml"
   ".md" "text/markdown"
   ".markdown" "text/markdown"
   ".json" "application/json"})

(defn normalize-media-type
  "Normalizes an RFC 9110 media type string by stripping optional `; ...`
  parameters, trimming whitespace, and lowercasing."
  [media-type]
  (when (and (string? media-type) (not (string/blank? media-type)))
    (let [semi (.indexOf ^String media-type (int \;))
          base (if (neg? semi) media-type (subs media-type 0 semi))]
      (string/lower-case (string/trim base)))))

(defn- key->media-type
  [k]
  (cond
    (string? k) (normalize-media-type k)
    (keyword? k) (normalize-media-type
                  (if-let [ns-part (namespace k)]
                    (str ns-part "/" (name k))
                    (name k)))
    :else nil))

(defn default-normalizer-by-media-type
  "Returns the canonical media-type -> symbolic normalizer ID map loaded from
  `resources/citena/defaults.yaml` under `normalizer.default_by_media_type`."
  []
  (let [raw (:default_by_media_type (defaults/section :normalizer))]
    (reduce-kv (fn [acc k v]
                 (if-let [mt (key->media-type k)]
                   (assoc acc mt (str v))
                   acc))
               {}
               (or raw {}))))

(defn cmd-normalizer-id?
  "Returns true when `id` is an external subprocess normalizer ID (`cmd:<name>`)."
  [id]
  (and (string? id) (string/starts-with? id "cmd:")))

(defn builtin-normalizer-id?
  "Returns true when `id` is a built-in in-process normalizer identifier."
  [id]
  (contains? builtin-normalizer-ids id))

(defn default-normalizer-id-for-media-type
  "Returns the default symbolic normalizer ID configured for `media-type` in
  `resources/citena/defaults.yaml`, or nil if unknown."
  [media-type]
  (when-let [mt (normalize-media-type media-type)]
    (get (default-normalizer-by-media-type) mt)))

(defn default-normalizer-id-for-format
  "Returns the default symbolic normalizer ID for parser format keyword `fmt`
  (`:html`, `:markdown`, `:json`, `:cli`), or nil if unknown."
  [fmt]
  (when-let [mt (get format->media-type fmt)]
    (default-normalizer-id-for-media-type mt)))

(defn infer-media-type-from-path
  "Infers a canonical media type from file extension on `path`, or nil."
  [path]
  (when (and (string? path) (not (string/blank? path)))
    (let [lower (string/lower-case path)]
      (some (fn [[ext mt]]
              (when (string/ends-with? lower ext) mt))
            extension->media-type))))

(defn infer-media-type
  "Infers the canonical RFC 9110 media type for a resolved overlay or anchor
  specification (`{:container :output_scope :witness :path :format}`)."
  [{:keys [container output_scope witness path format]}]
  (or (when (some? format) (get format->media-type format))
      (when (some? container)
        (get format->media-type (parser/format-for-selector container)))
      (when (some? output_scope) "text/x-cli-output")
      (infer-media-type-from-path path)
      (infer-media-type-from-path (:path witness))
      (case (:kind witness)
        :web_doc "text/html"
        :local_cli "text/x-cli-output"
        "text/markdown")))

(defn default-normalizer-id-for-overlay
  "Returns the default built-in normalizer ID for overlay/spec."
  [overlay]
  (default-normalizer-id-for-media-type (infer-media-type overlay)))

(defn explicit-normalizer-id
  "Returns the explicitly configured symbolic normalizer ID from `overlay`
  (`:normalizer` or `[:effective_policy :normalizer]`), or nil."
  [overlay]
  (or (:normalizer overlay)
      (get-in overlay [:effective_policy :normalizer])))

(defn effective-normalizer-id
  "Returns the active symbolic normalizer ID for `overlay`, preferring explicit
  configuration (`:normalizer` / `[:effective_policy :normalizer]`) and falling
  back to the media-type default from `resources/citena/defaults.yaml`."
  [overlay]
  (or (explicit-normalizer-id overlay)
      (default-normalizer-id-for-overlay overlay)))

(defn- validate-config
  [config]
  (cond
    (or (nil? config) (empty? config))
    (result/ok {})

    (not (map? config))
    (result/err :normalizer/invalid-config
                "Normalizer config must be a map"
                [:config])

    :else
    (let [decoded (schema/decode :citena/NormalizerConfig config)]
      (result/map-error-path (schema/validate :citena/NormalizerConfig decoded)
                             [:config]))))

(defn- effective-limits
  [record-limits config]
  (let [shipped (defaults/section :limits)]
    {:max-file-bytes (or (:max_file_bytes config)
                         (:max-file-bytes record-limits)
                         (:max_file_bytes shipped))
     :max-ast-nodes (or (:max_ast_nodes config)
                        (:max-ast-nodes record-limits)
                        (:max_ast_nodes shipped))}))

(defn- validate-media-type-supported
  [norm media-type]
  (let [mt (normalize-media-type media-type)
        supported (supported-media-types norm)]
    (cond
      (nil? mt)
      (result/err :normalizer/unsupported-media-type
                  (str "Invalid media_type: " (pr-str media-type))
                  [:media_type])

      (or (contains? supported "*/*")
          (contains? supported mt))
      (result/ok mt)

      :else
      (result/err :normalizer/unsupported-media-type
                  (str "Normalizer " (normalizer-id norm)
                       " does not support media_type " (pr-str mt)
                       " (supported: " (string/join ", " (sort supported)) ")")
                  [:media_type]))))

(defn- validate-output
  [output]
  (let [res (schema/validate :citena/NormalizerOutput output)]
    (if (result/ok? res)
      res
      (result/errors
       (mapv #(assoc % :code :normalizer/invalid-output) (:errors res))))))

(defn- build-envelope
  [kind selector text raw-bytes byte-start byte-end]
  (let [exact-sha (if (bytes? raw-bytes)
                    (hash/sha256-bytes raw-bytes)
                    (hash/sha256-string text))
        norm-sha (if (or (contains? hash/prose-container-kinds kind)
                         (contains? hash/line-sensitive-container-kinds kind))
                   (hash/container-norm-sha256 kind text)
                   (hash/sha256-string (utf8/normalize-line-endings text)))]
    (medley/assoc-some {:kind kind
                        :selector selector
                        :text text
                        :exact_sha256 exact-sha
                        :norm_sha256 norm-sha}
                       :byte_start byte-start
                       :byte_end byte-end)))

(defn- normalize-jsoup
  [record media-type raw-bytes config]
  (result/let-ok [_ (validate-media-type-supported record media-type)
                  cfg (validate-config config)
                  :let [limits (effective-limits (:limits record) cfg)
                        css-exclude (:css_exclude cfg)
                        css-selector (:css_selector cfg)]
                  parsed-doc (html/parse-document raw-bytes limits)
                  :let [doc-meta (html/extract-document-metadata (:doc parsed-doc))
                        metadata (merge doc-meta
                                        {:normalizer_id (normalizer-id record)
                                         :normalizer_version (normalizer-version record)})]
                  {:keys [canonical-text envelopes]}
                  (if (some? css-selector)
                    (let [sel-map (cond-> {:kind :css :value css-selector}
                                    (seq css-exclude) (assoc :exclude (vec css-exclude)))]
                      (result/map-ok
                       (html/resolve-container-from-doc parsed-doc sel-map)
                       (fn [node]
                         (let [text (:rendered-text node)
                               env-sel (cond-> {:type "CssSelector" :value (:value node)}
                                         (seq (:exclude node)) (assoc :exclude (vec (:exclude node))))]
                           {:canonical-text text
                            :envelopes [(build-envelope :css
                                                        env-sel
                                                        text
                                                        (:raw-bytes node)
                                                        (:byte-start node)
                                                        (:byte-end node))]}))))
                    (result/map-ok
                     (html/extract-document-from-doc parsed-doc css-exclude)
                     (fn [{:keys [rendered-text byte-start byte-end exclude]}]
                       (let [env-sel (cond-> {:type "CssSelector" :value "body"}
                                       (seq exclude) (assoc :exclude (vec exclude)))
                             envelopes (if (string/blank? rendered-text)
                                         []
                                         [(build-envelope :css
                                                          env-sel
                                                          rendered-text
                                                          (.getBytes ^String rendered-text StandardCharsets/UTF_8)
                                                          byte-start
                                                          byte-end)])]
                         {:canonical-text rendered-text
                          :envelopes envelopes}))))]
    (validate-output
     {:canonical_text canonical-text
      :envelopes envelopes
      :doc_hash (hash/sha256-string canonical-text)
      :metadata metadata})))

(defn- normalize-commonmark
  [record media-type raw-bytes config]
  (result/let-ok [_ (validate-media-type-supported record media-type)
                  cfg (validate-config config)
                  :let [limits (effective-limits (:limits record) cfg)
                        adapter (commonmark/parser limits)]
                  parsed (commonmark/parse-document adapter raw-bytes)]
    (let [canonical-text (utf8/normalize-line-endings (or (:rendered-text parsed) ""))
          containers (:containers parsed)
          title (some (fn [c]
                        (when (and (= :heading_section (:kind c))
                                   (= 1 (:heading-level c))
                                   (not (string/blank? (:heading-text c))))
                          (string/trim (:heading-text c))))
                      containers)
          envelopes (mapv (fn [c]
                            (build-envelope (:kind c)
                                            (:address c)
                                            (:text c)
                                            (:raw-bytes c)
                                            (:byte-start c)
                                            (:byte-end c)))
                          containers)
          metadata (medley/assoc-some {:normalizer_id (normalizer-id record)
                                       :normalizer_version (normalizer-version record)}
                                      :title title)]
      (validate-output
       {:canonical_text canonical-text
        :envelopes envelopes
        :doc_hash (hash/sha256-string canonical-text)
        :metadata metadata}))))

(defn- normalize-jcs-json
  [record media-type raw-bytes config]
  (result/let-ok [_ (validate-media-type-supported record media-type)
                  cfg (validate-config config)
                  :let [limits (effective-limits (:limits record) cfg)]
                  containers (json-parser/list-containers raw-bytes limits)]
    (let [root (first containers)
          canonical-text (or (:text root) "")
          envelopes (mapv (fn [c]
                            (build-envelope :json_pointer
                                            (:address c)
                                            (:text c)
                                            (:raw-bytes c)
                                            (:byte-start c)
                                            (:byte-end c)))
                          containers)
          metadata {:normalizer_id (normalizer-id record)
                    :normalizer_version (normalizer-version record)}]
      (validate-output
       {:canonical_text canonical-text
        :envelopes envelopes
        :doc_hash (hash/sha256-string canonical-text)
        :metadata metadata}))))

(defn- normalize-cli-scope
  [record media-type raw-bytes config]
  (result/let-ok [_ (validate-media-type-supported record media-type)
                  cfg (validate-config config)
                  :let [limits (effective-limits (:limits record) cfg)
                        output-scope (:output_scope cfg)]
                  decoded (utf8/decode-input raw-bytes (select-keys limits [:max-file-bytes]))
                  {:keys [canonical-text envelopes]}
                  (if (some? output-scope)
                    (result/map-ok
                     (cli-scope/project-bytes (:raw-bytes decoded) output-scope)
                     (fn [{:keys [text kind]}]
                       (let [norm-text (utf8/normalize-line-endings text)
                             bs (.getBytes ^String norm-text StandardCharsets/UTF_8)]
                         {:canonical-text norm-text
                          :envelopes [(build-envelope kind
                                                      output-scope
                                                      norm-text
                                                      bs
                                                      0
                                                      (alength bs))]})))
                    (let [norm-text (utf8/normalize-line-endings (:text decoded))
                          bs (.getBytes ^String norm-text StandardCharsets/UTF_8)]
                      (result/ok
                       {:canonical-text norm-text
                        :envelopes (if (empty? norm-text)
                                     []
                                     [(build-envelope :document
                                                      {:type "Document"}
                                                      norm-text
                                                      bs
                                                      0
                                                      (alength ^bytes (:raw-bytes decoded)))])})))]
    (validate-output
     {:canonical_text canonical-text
      :envelopes envelopes
      :doc_hash (hash/sha256-string canonical-text)
      :metadata {:normalizer_id (normalizer-id record)
                 :normalizer_version (normalizer-version record)}})))

(defrecord JsoupNormalizer [limits]
  Normalizer
  (normalizer-id [_] builtin-jsoup-id)
  (normalizer-version [_] (defaults/citena-version))
  (supported-media-types [_] #{"text/html" "application/xhtml+xml"})
  (normalize [this media-type raw-bytes config]
    (normalize-jsoup this media-type raw-bytes config)))

(defrecord CommonMarkNormalizer [limits]
  Normalizer
  (normalizer-id [_] builtin-commonmark-id)
  (normalizer-version [_] (defaults/citena-version))
  (supported-media-types [_] #{"text/markdown"})
  (normalize [this media-type raw-bytes config]
    (normalize-commonmark this media-type raw-bytes config)))

(defrecord JcsJsonNormalizer [limits]
  Normalizer
  (normalizer-id [_] builtin-jcs-json-id)
  (normalizer-version [_] (defaults/citena-version))
  (supported-media-types [_] #{"application/json"})
  (normalize [this media-type raw-bytes config]
    (normalize-jcs-json this media-type raw-bytes config)))

(defrecord CliScopeNormalizer [limits]
  Normalizer
  (normalizer-id [_] builtin-cli-scope-id)
  (normalizer-version [_] (defaults/citena-version))
  (supported-media-types [_] #{"text/x-cli-output"})
  (normalize [this media-type raw-bytes config]
    (normalize-cli-scope this media-type raw-bytes config)))

(defn jsoup-normalizer
  "Constructs the in-process `builtin:jsoup` normalizer."
  ([] (jsoup-normalizer {}))
  ([opts] (->JsoupNormalizer (select-keys (or opts {}) [:max-file-bytes :max-ast-nodes]))))

(defn commonmark-normalizer
  "Constructs the in-process `builtin:commonmark` normalizer."
  ([] (commonmark-normalizer {}))
  ([opts] (->CommonMarkNormalizer (select-keys (or opts {}) [:max-file-bytes :max-ast-nodes]))))

(defn jcs-json-normalizer
  "Constructs the in-process `builtin:jcs-json` normalizer."
  ([] (jcs-json-normalizer {}))
  ([opts] (->JcsJsonNormalizer (select-keys (or opts {}) [:max-file-bytes :max-ast-nodes]))))

(defn cli-scope-normalizer
  "Constructs the in-process `builtin:cli-scope` normalizer."
  ([] (cli-scope-normalizer {}))
  ([opts] (->CliScopeNormalizer (select-keys (or opts {}) [:max-file-bytes]))))

(defn default-normalizers
  "Returns the immutable built-in in-process `Normalizer` registry keyed by
  symbolic normalizer ID (`builtin:jsoup`, `builtin:commonmark`,
  `builtin:jcs-json`, `builtin:cli-scope`)."
  ([]
   (default-normalizers {}))
  ([opts]
   {builtin-jsoup-id (jsoup-normalizer opts)
    builtin-commonmark-id (commonmark-normalizer opts)
    builtin-jcs-json-id (jcs-json-normalizer opts)
    builtin-cli-scope-id (cli-scope-normalizer opts)}))

(defn resolve-normalizers
  "Resolves the effective immutable `Normalizer` registry from `opts`, merging
  caller `:normalizers` over `default-normalizers`."
  ([]
   (default-normalizers {}))
  ([opts]
   (let [base (default-normalizers opts)
         overrides (:normalizers opts)]
     (if (map? overrides)
       (merge base overrides)
       base))))

(defn lookup-normalizer
  "Looks up a `Normalizer` in `normalizers` by symbolic ID (for example
  `\"builtin:jsoup\"` or `\"cmd:rs-trafilatura\"`) or canonical media type (for
  example `\"text/html\"`).

  Fails closed with:
  - `:normalizer/no-plugin` when a `cmd:<name>` normalizer is requested and no
    trusted plugin is configured,
  - `:normalizer/unknown-normalizer` when an unknown symbolic ID is requested,
  - `:normalizer/unsupported-media-type` when no default normalizer is mapped
    for a media type,
  - `:normalizer/invalid-normalizer` when a registered entry does not satisfy
    `Normalizer`."
  [normalizers id-or-media-type]
  (let [raw (when (string? id-or-media-type) (string/trim id-or-media-type))
        is-media? (and (some? raw) (string/includes? raw "/"))
        resolved-id (if is-media?
                      (default-normalizer-id-for-media-type raw)
                      raw)
        n (when (and (map? normalizers) (some? resolved-id))
            (get normalizers resolved-id))]
    (cond
      (nil? raw)
      (result/err :normalizer/unknown-normalizer
                  (str "Normalizer identifier or media type must be a string, got " (pr-str id-or-media-type))
                  [:normalizer])

      (and is-media? (nil? resolved-id))
      (result/err :normalizer/unsupported-media-type
                  (str "No default normalizer registered for media_type " (pr-str raw))
                  [:media_type])

      (and (nil? n) (cmd-normalizer-id? resolved-id))
      (result/err :normalizer/no-plugin
                  (str "No allowlisted normalizer plugin configured for " (pr-str resolved-id)
                       "; configure via --normalizer-cmd, Nix wrapper, or $XDG_CONFIG_HOME/citena/config.yaml")
                  [:normalizer])

      (nil? n)
      (result/err :normalizer/unknown-normalizer
                  (str "Unknown normalizer identifier: " (pr-str resolved-id))
                  [:normalizer])

      (not (satisfies? Normalizer n))
      (result/err :normalizer/invalid-normalizer
                  (str "Registered normalizer " (pr-str resolved-id) " does not implement Normalizer")
                  [:normalizers resolved-id])

      :else
      (result/ok n))))

(defn normalize-with
  "Looks up `id-or-media-type` in `normalizers`, enforces media-type support,
  invokes `(normalize norm media-type raw-bytes config)`, and validates the
  returned map against `:citena/NormalizerOutput`."
  ([normalizers id-or-media-type media-type raw-bytes]
   (normalize-with normalizers id-or-media-type media-type raw-bytes {}))
  ([normalizers id-or-media-type media-type raw-bytes config]
   (result/let-ok [norm (lookup-normalizer normalizers id-or-media-type)
                   mt (validate-media-type-supported norm media-type)
                   output (normalize norm mt raw-bytes (or config {}))]
     (validate-output output))))

(defn normalize-document
  "Convenience entry point normalizing `raw-bytes` for `media-type` using
  `(:normalizer opts)` (defaulting by `media-type`) and `:normalizers` /
  `:config` in `opts`."
  ([media-type raw-bytes]
   (normalize-document media-type raw-bytes {}))
  ([media-type raw-bytes opts]
   (let [registry (resolve-normalizers opts)
         id-or-mt (or (:normalizer opts) media-type)
         cfg (or (:config opts)
                 (select-keys opts [:css_exclude :css_selector :output_scope
                                    :url :max_file_bytes :max_ast_nodes]))]
     (normalize-with registry id-or-mt media-type raw-bytes cfg))))

(defn- envelope-matches-container?
  [env container]
  (let [ck (:kind container)
        sel (:selector env)]
    (and (= ck (:kind env))
         (case ck
           :css
           (= (some-> (:value container) string/trim)
              (some-> (:value sel) string/trim))

           :json_pointer
           (= (:pointer container) (:pointer sel))

           :heading_section
           (= (:heading_path container) (:heading_path sel))

           (and (= (:index container) (:index sel))
                (or (nil? (:heading_path container))
                    (= (:heading_path container) (:heading_path sel)))
                (or (nil? (:lang container))
                    (= (:lang container) (:lang sel))))))))

(defn envelope->container-node
  "Converts a `:citena/NormalizerEnvelope` map into a canonical `citena.anchor`
  container node map."
  [env container]
  (let [text (:text env)
        ^bytes bs (.getBytes ^String text StandardCharsets/UTF_8)
        kind (:kind env)
        norm-mode (parser/normalization-mode-for kind)]
    (cond-> {:kind kind
             :address (or container (:selector env))
             :byte-start (or (:byte_start env) 0)
             :byte-end (or (:byte_end env) (alength bs))
             :raw-bytes bs
             :text text
             :rendered-text text
             :normalization-mode norm-mode}
      (= :css kind)
      (assoc :type "CssSelector"
             :value (or (:value container) (get-in env [:selector :value]) "body")
             :exclude (vec (or (:exclude container) (get-in env [:selector :exclude]) []))
             :occurrence (or (:occurrence container) 1)
             :match-count 1
             :exclude-counts []))))

(defn resolve-envelope-for-container
  "Resolves `container` against a validated `:citena/NormalizerOutput` map,
  returning a canonical container node map wrapped in `citena.result`.

  For `:css` containers against external main-content extractors (such as
  `cmd:rs-trafilatura`), matches an explicit `:css` envelope when present and
  otherwise projects `:canonical_text` deterministically when non-blank."
  [norm-output container]
  (let [envelopes (:envelopes norm-output)
        matches (filterv #(envelope-matches-container? % container) envelopes)
        occ (:occurrence container)
        total (count matches)]
    (cond
      (pos? total)
      (cond
        (some? occ)
        (if (<= 1 occ total)
          (result/ok (envelope->container-node (nth matches (dec occ)) container))
          (result/err :anchor/missing-container
                      (str "Container occurrence " occ " out of range (found " total ")")
                      [:container :occurrence]))

        (> total 1)
        (result/err :anchor/ambiguous-container
                    (str "Container selector matched " total " normalized envelopes without :occurrence")
                    [:container])

        :else
        (result/ok (envelope->container-node (first matches) container)))

      (and (= :css (:kind container))
           (not (string/blank? (:canonical_text norm-output))))
      (let [text (:canonical_text norm-output)
            ^bytes bs (.getBytes ^String text StandardCharsets/UTF_8)]
        (result/ok
         {:kind :css
          :type "CssSelector"
          :address (cond-> {:kind :css
                            :type "CssSelector"
                            :value (:value container)}
                     (seq (:exclude container)) (assoc :exclude (vec (:exclude container)))
                     (false? (:inherit_exclude container)) (assoc :inherit_exclude false)
                     (some? (:occurrence container)) (assoc :occurrence (:occurrence container))
                     (some? (:refinedBy container)) (assoc :refinedBy (:refinedBy container)))
          :value (:value container)
          :exclude (vec (or (:exclude container) []))
          :occurrence (or (:occurrence container) 1)
          :match-count 1
          :exclude-counts []
          :byte-start 0
          :byte-end (alength bs)
          :raw-bytes bs
          :text text
          :rendered-text text
          :normalization-mode :prose}))

      :else
      (result/err :anchor/missing-container
                  (str "No normalized envelope matched container selector: " (pr-str container))
                  [:container]))))

(defn build-normalizer-config
  "Constructs a closed `:citena/NormalizerConfig` map from container, witness,
  and resolution options."
  [{:keys [container output_scope witness effective_policy]} opts]
  (let [excludes (cond
                   (and (map? container) (= :css (:kind container)) (seq (:exclude container)))
                   (vec (:exclude container))

                   (seq (:html_exclude effective_policy))
                   (vec (:html_exclude effective_policy))

                   :else nil)
        css-sel (when (and (map? container) (= :css (:kind container)))
                  (:value container))]
    (medley/assoc-some {}
                       :css_exclude excludes
                       :css_selector css-sel
                       :output_scope output_scope
                       :url (:url witness)
                       :max_file_bytes (:max-file-bytes opts)
                       :max_ast_nodes (:max-ast-nodes opts))))

(defrecord NormalizedContentParser [norm media-type base-config]
  parser/ContentParser
  (list-containers [_ raw-bytes opts]
    (let [cfg (merge base-config
                     (select-keys opts [:css_exclude :css_selector :output_scope :url])
                     (medley/assoc-some {}
                                        :max_file_bytes (:max-file-bytes opts)
                                        :max_ast_nodes (:max-ast-nodes opts)))]
      (result/map-ok
       (normalize norm media-type raw-bytes cfg)
       (fn [norm-out]
         (mapv #(envelope->container-node % nil) (:envelopes norm-out))))))

  (extract-container [_ raw-bytes selector opts]
    (let [cfg (merge base-config
                     (build-normalizer-config {:container (when (not= :columns (:kind selector))
                                                            (when (not= :border_section (:kind selector))
                                                              selector))
                                               :output_scope (when (contains? #{:columns :border_section} (:kind selector))
                                                               selector)}
                                              opts))]
      (result/let-ok [norm-out (normalize norm media-type raw-bytes cfg)]
        (resolve-envelope-for-container norm-out selector))))

  (render-plain-text [_ raw-bytes selector opts]
    (let [cfg (merge base-config
                     (medley/assoc-some {}
                                        :css_exclude (when (and (map? selector) (seq (:exclude selector)))
                                                       (vec (:exclude selector)))
                                        :css_selector (when (and (map? selector) (= :css (:kind selector)))
                                                        (:value selector))
                                        :output_scope (when (and (map? selector)
                                                                 (contains? #{:columns :border_section} (:kind selector)))
                                                        selector)
                                        :max_file_bytes (:max-file-bytes opts)
                                        :max_ast_nodes (:max-ast-nodes opts)))]
      (result/let-ok [norm-out (normalize norm media-type raw-bytes cfg)]
        (if (some? selector)
          (result/map-ok (resolve-envelope-for-container norm-out selector) :rendered-text)
          (result/ok (:canonical_text norm-out)))))))

(defn normalizer->content-parser
  "Adapts any `Normalizer` (built-in or external `cmd:*`) into a
  `citena.parser/ContentParser` for `media-type`."
  ([norm media-type]
   (normalizer->content-parser norm media-type {}))
  ([norm media-type base-config]
   (->NormalizedContentParser norm (normalize-media-type media-type) (or base-config {}))))
