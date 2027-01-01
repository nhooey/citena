(ns citena.source-cache
  "Pure immutable per-run cache for source byte reads, UTF-8 validation,
  Level 1 file digests, lazy Markdown AST / HTML5 DOM parses, and Level 2
  `output_scope` / container kernels.

  Carries zero global mutable state; callers thread the cache map through a
  single evaluation run and read deterministic wall-clock-free `DriftStats`
  counters via `stats`."
  (:require
   [citena.anchor :as anchor]
   [citena.hash :as hash]
   [citena.normalizer :as normalizer]
   [citena.parser :as parser]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.utf8 :as utf8]))

(def initial-stats
  "Zero-initialized deterministic evaluation counters matching `:citena/DriftStats`."
  {:sources_loaded 0
   :files_parsed 0
   :containers_evaluated 0
   :short_circuited_file 0
   :short_circuited_container 0
   :full_span_evaluations 0})

(defn new-cache
  "Creates an empty immutable per-run source evaluation cache."
  ([]
   (new-cache {}))
  ([opts]
   {:sources {}
    :scopes {}
    :parsed {}
    :normalized {}
    :containers {}
    :stats initial-stats
    :opts (or opts {})}))

(defn stats
  "Returns the deterministic `:citena/DriftStats` counter map from `cache`."
  [cache]
  (:stats cache))

(defn record-stat
  "Increments a single deterministic `DriftStats` counter key in `cache`."
  [cache stat-key]
  (update-in cache [:stats stat-key] (fnil inc 0)))

(defn- cached-eval
  ([cache bucket k compute-fn]
   (cached-eval cache bucket k nil nil compute-fn))
  ([cache bucket k stat-key compute-fn]
   (cached-eval cache bucket k stat-key (constantly true) compute-fn))
  ([cache bucket k stat-key stat-pred compute-fn]
   (if (contains? (get cache bucket) k)
     [cache (get-in cache [bucket k])]
     (let [v (compute-fn)
           cache' (cond-> (assoc-in cache [bucket k] v)
                    (and stat-key (stat-pred v)) (record-stat stat-key))]
       [cache' v]))))

(defn fetch-source
  "Fetches raw bytes or string for `{:source-id :path :overlay}` from
  `source-store`, which may be nil, a nested map `{source-id {rel-path val}}`,
  or a 1-arg function `(fn [{:keys [source-id path overlay]}] bytes-or-nil)`."
  [source-store {:keys [source-id path] :as req}]
  (cond
    (nil? source-store) nil
    (map? source-store) (when (some? path)
                          (get-in source-store [source-id path]))
    :else (source-store req)))

(defn load-source
  "Fetches, converts to UTF-8 bytes, applies canonical provider projection when
  applicable, validates strict UTF-8 / `max_file_bytes`, and computes
  `file_sha256` for `(source-id, path)` at most once per run.

  Returns `[cache' entry]` where `entry` is one of:
  - `{:status :missing}`
  - `{:status :invalid-input :error err-map}`
  - `{:status :ok :raw-bytes bytes :file-sha256 sha :decoded-res result}`."
  [cache source-store source-id path overlay]
  (let [cache-opts (:opts cache)
        project? (provider/should-project-overlay? overlay cache-opts)
        cache-key (if project?
                    [source-id path :projected
                     (provider/provider-id-for-witness (:witness overlay))
                     (provider/projection-mode-for-overlay overlay cache-opts)]
                    [source-id path])]
    (cached-eval
     cache :sources cache-key :sources_loaded #(= :ok (:status %))
     (fn []
       (if-some [raw-source (fetch-source source-store {:source-id source-id
                                                        :path path
                                                        :overlay overlay})]
         (let [bytes-res (utf8/->utf8-bytes raw-source)]
           (if (result/err? bytes-res)
             {:status :invalid-input
              :error (first (:errors bytes-res))}
             (let [proj-res (if project?
                              (provider/project-source overlay (:value bytes-res) cache-opts)
                              (result/ok {:bytes (:value bytes-res)}))]
               (if (result/err? proj-res)
                 {:status :invalid-input
                  :error (first (:errors proj-res))}
                 (let [^bytes raw-bytes (:bytes (:value proj-res))
                       decode-opts (select-keys cache-opts [:max-file-bytes])]
                   {:status :ok
                    :raw-bytes raw-bytes
                    :file-sha256 (hash/sha256-bytes raw-bytes)
                    :decoded-res (if (seq decode-opts)
                                   (utf8/decode-utf8 raw-bytes decode-opts)
                                   (utf8/decode-utf8 raw-bytes))})))))
         {:status :missing})))))

(defn project-scope
  "Computes and caches the `local_cli` `output_scope` projection for
  `(source-id, path, output-scope)`. Returns `[cache' result]`."
  [cache source-id path ^bytes raw-bytes output-scope]
  (if (nil? output-scope)
    [cache (result/ok nil)]
    (let [parsers (parser/resolve-parsers (:opts cache))]
      (cached-eval cache :scopes [source-id path output-scope]
                   #(result/bind (parser/lookup-parser parsers :cli)
                                 (fn [p] (parser/extract-container p raw-bytes output-scope (:opts cache))))))))

(defn parse-doc
  "Lazily parses and caches a Markdown AST (`:markdown`), whole-file Markdown
  plain-text (`:markdown-plain-text`), or HTML5 `jsoup` DOM (`:html`) at most
  once per `(source-id, path, doc-kind, output-scope)` tuple.

  Returns `[cache' result]`."
  [cache source-id path doc-kind ^bytes effective-bytes output-scope]
  (cached-eval cache :parsed [source-id path doc-kind output-scope] :files_parsed
               #(anchor/parse-document doc-kind effective-bytes (:opts cache))))

(defn normalize-doc
  "Lazily normalizes and caches a document through a registered `Normalizer`
  (built-in or external `cmd:*`) at most once per
  `(source-id, path, normalizer-id, media-type, norm-config)` tuple.

  Returns `[cache' result]`."
  [cache source-id path norm-id media-type ^bytes effective-bytes norm-config]
  (let [registry (normalizer/resolve-normalizers (:opts cache))]
    (cached-eval cache :normalized [source-id path norm-id media-type norm-config] :files_parsed
                 #(normalizer/normalize-with registry norm-id media-type effective-bytes norm-config))))

(defn- external-or-custom-normalizer?
  [norm-id container output-scope path opts]
  (when (some? norm-id)
    (let [default-id (normalizer/default-normalizer-id-for-overlay
                      {:container container
                       :output_scope output-scope
                       :path path})]
      (or (normalizer/cmd-normalizer-id? norm-id)
          (not (normalizer/builtin-normalizer-id? norm-id))
          (and (some? default-id) (not= norm-id default-id))
          (contains? (:normalizers opts) norm-id)))))

(defn- canonical-container-key
  [container]
  (if (anchor/html-container? container)
    (dissoc container :inherit_exclude :type :refinedBy)
    container))

(defn- store-container-level
  [cache k res]
  [(-> cache
       (assoc-in [:containers k] res)
       (record-stat :containers_evaluated))
   res])

(defn resolve-container-level
  "Resolves and caches Level 2 (`output_scope` and/or `container`) kernel and
  digests at most once per `(source-id, path, canonical-container, output-scope,
  extraction-policy)` tuple.

  For whole-file anchors (`container` and `output_scope` both nil) using default
  built-in normalizers, returns immediately without parsing or incrementing
  `:containers_evaluated`. When an explicit external/custom normalizer is active
  in `extraction-policy`, normalizes once and caches the result.
  Returns `[cache' result]`."
  [cache source-id path ^bytes raw-bytes {:keys [output_scope container]} extraction-policy]
  (let [norm-id (:normalizer extraction-policy)
        use-ext-norm? (external-or-custom-normalizer? norm-id container output_scope path (:opts cache))]
    (if (and (nil? container) (nil? output_scope) (not use-ext-norm?))
      [cache (result/ok {:effective-bytes raw-bytes
                         :container-node nil})]
      (let [k [source-id path (canonical-container-key container) output_scope extraction-policy]]
        (if (contains? (:containers cache) k)
          [cache (get-in cache [:containers k])]
          (let [[cache1 scope-res] (project-scope cache source-id path raw-bytes output_scope)]
            (if (result/err? scope-res)
              (store-container-level cache1 k scope-res)
              (let [scoped-val (:value scope-res)
                    base-l2-opts (cond-> (assoc (:opts cache1) :scoped scoped-val)
                                   (some? norm-id) (assoc :normalizer norm-id)
                                   (seq (:ignore_spans extraction-policy))
                                   (assoc :ignore-spans (:ignore_spans extraction-policy)))
                    ^bytes effective-bytes (anchor/scoped->effective-bytes raw-bytes (:text scoped-val))]
                (cond
                  use-ext-norm?
                  (let [media-type (normalizer/infer-media-type {:container container
                                                                 :output_scope output_scope
                                                                 :path path})
                        norm-cfg (normalizer/build-normalizer-config
                                  {:container container
                                   :output_scope output_scope
                                   :effective_policy {:html_exclude (:html_exclude extraction-policy)}}
                                  (:opts cache1))
                        [cache2 norm-res] (normalize-doc cache1 source-id path norm-id media-type effective-bytes norm-cfg)]
                    (if (result/err? norm-res)
                      (store-container-level cache2 k norm-res)
                      (store-container-level
                       cache2 k
                       (anchor/resolve-container-level
                        raw-bytes
                        {:output_scope output_scope :container container}
                        (assoc base-l2-opts :normalized-doc (:value norm-res))))))

                  (some? container)
                  (let [fmt (parser/format-for-selector container)
                        parsers (parser/resolve-parsers (:opts cache1))
                        target-parser (get parsers fmt)
                        cacheable-doc-kind (cond
                                             (parser/supports-document-cache? target-parser) fmt
                                             (= :markdown fmt) :markdown
                                             :else nil)]
                    (if (some? cacheable-doc-kind)
                      (let [[cache2 parsed-res] (parse-doc cache1 source-id path cacheable-doc-kind effective-bytes output_scope)]
                        (if (result/err? parsed-res)
                          (store-container-level cache2 k parsed-res)
                          (store-container-level
                           cache2 k
                           (anchor/resolve-container-level
                            raw-bytes
                            {:output_scope output_scope :container container}
                            (assoc base-l2-opts :parsed-doc (:value parsed-res))))))
                      (store-container-level
                       cache1 k
                       (anchor/resolve-container-level
                        raw-bytes
                        {:output_scope output_scope :container container}
                        base-l2-opts))))

                  :else
                  (store-container-level
                   cache1 k
                   (anchor/resolve-container-level
                    raw-bytes
                    {:output_scope output_scope :container nil}
                    base-l2-opts)))))))))))

(defn render-html-doc-text
  "Renders stripped plain text for an HTML document reusing the cached parsed
  document when the registered `:html` parser supports document caching.
  Returns `[cache' text-or-nil]`."
  [cache source-id path ^bytes effective-bytes output-scope]
  (let [parsers (parser/resolve-parsers (:opts cache))
        html-parser (:html parsers)]
    (if (parser/supports-document-cache? html-parser)
      (let [[cache' parsed-res] (parse-doc cache source-id path :html effective-bytes output-scope)]
        (if (result/ok? parsed-res)
          (let [text-res (parser/render-plain-text-from-doc
                          html-parser
                          (:parsed (:value parsed-res))
                          nil
                          (:opts cache'))]
            [cache' (when (result/ok? text-res) (:value text-res))])
          [cache' nil]))
      (let [res (parser/render-plain-text-for parsers :html effective-bytes nil (:opts cache))]
        [cache (when (result/ok? res) (:value res))]))))

(defn render-markdown-plain-text
  "Renders whole-file Markdown plain text, reusing the cached `:markdown`
  parsed document when the registered `:markdown` parser supports document
  caching. Returns `[cache' result]`."
  [cache source-id path ^bytes effective-bytes output-scope]
  (let [parsers (parser/resolve-parsers (:opts cache))
        md-parser (:markdown parsers)]
    (if (parser/supports-document-cache? md-parser)
      (let [[cache' parsed-res] (parse-doc cache source-id path :markdown effective-bytes output-scope)]
        [cache' (result/bind parsed-res
                             #(parser/render-plain-text-from-doc
                               md-parser
                               (:parsed %)
                               nil
                               (:opts cache')))])
      (let [[cache' parsed-res] (parse-doc cache source-id path :markdown-plain-text effective-bytes output-scope)]
        [cache' (result/map-ok parsed-res :rendered-text)]))))
