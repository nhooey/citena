(ns citena.source-cache
  "Pure immutable per-run cache for source byte reads, UTF-8 validation,
  Level 1 file digests, lazy Markdown AST / HTML5 DOM parses, and Level 2
  `output_scope` / container kernels.

  Carries zero global mutable state; callers thread the cache map through a
  single evaluation run and read deterministic wall-clock-free `DriftStats`
  counters via `stats`."
  (:require
   [citena.anchor :as anchor]
   [citena.cli-scope :as cli-scope]
   [citena.hash :as hash]
   [citena.html :as html]
   [citena.markdown :as markdown]
   [citena.result :as result])
  (:import
   (java.nio.charset StandardCharsets)))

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

(defn load-source
  "Fetches, converts to UTF-8 bytes, validates strict UTF-8 / `max_file_bytes`,
  and computes `file_sha256` for `(source-id, path)` at most once per run.

  Returns `[cache' entry]` where `entry` is one of:
  - `{:status :missing}`
  - `{:status :invalid-input :error err-map}`
  - `{:status :ok :raw-bytes bytes :file-sha256 sha :decoded-res result}`."
  [cache source-store source-id path overlay]
  (let [k [source-id path]]
    (if (contains? (:sources cache) k)
      [cache (get-in cache [:sources k])]
      (let [raw-source (when source-store (source-store source-id path overlay))]
        (if (nil? raw-source)
          (let [entry {:status :missing}]
            [(assoc-in cache [:sources k] entry) entry])
          (let [bytes-res (markdown/->utf8-bytes raw-source)]
            (if (result/err? bytes-res)
              (let [entry {:status :invalid-input
                           :error (first (:errors bytes-res))}]
                [(assoc-in cache [:sources k] entry) entry])
              (let [^bytes raw-bytes (:value bytes-res)
                    file-sha (hash/sha256-bytes raw-bytes)
                    decode-opts (select-keys (:opts cache) [:max-file-bytes])
                    decoded-res (if (seq decode-opts)
                                  (markdown/decode-utf8 raw-bytes decode-opts)
                                  (markdown/decode-utf8 raw-bytes))
                    entry {:status :ok
                           :raw-bytes raw-bytes
                           :file-sha256 file-sha
                           :decoded-res decoded-res}]
                [(-> cache
                     (assoc-in [:sources k] entry)
                     (record-stat :sources_loaded))
                 entry]))))))))

(defn project-scope
  "Computes and caches the `local_cli` `output_scope` projection for
  `(source-id, path, output-scope)`. Returns `[cache' result]`."
  [cache source-id path ^bytes raw-bytes output-scope]
  (if (nil? output-scope)
    [cache (result/ok nil)]
    (let [k [source-id path output-scope]]
      (if (contains? (:scopes cache) k)
        [cache (get-in cache [:scopes k])]
        (let [res (cli-scope/project-bytes raw-bytes output-scope)]
          [(assoc-in cache [:scopes k] res) res])))))

(defn parse-doc
  "Lazily parses and caches a Markdown AST (`:markdown`), whole-file Markdown
  plain-text (`:markdown-plain-text`), or HTML5 `jsoup` DOM (`:html`) at most
  once per `(source-id, path, doc-kind, output-scope)` tuple.

  Returns `[cache' result]`."
  [cache source-id path doc-kind ^bytes effective-bytes output-scope]
  (let [k [source-id path doc-kind output-scope]]
    (if (contains? (:parsed cache) k)
      [cache (get-in cache [:parsed k])]
      (let [res (anchor/parse-document doc-kind effective-bytes (:opts cache))]
        [(-> cache
             (assoc-in [:parsed k] res)
             (record-stat :files_parsed))
         res]))))

(defn- canonical-container-key
  [container]
  (if (and (map? container) (= :html_element (:kind container)))
    (dissoc container :inherit_exclude)
    container))

(defn resolve-container-level
  "Resolves and caches Level 2 (`output_scope` and/or `container`) kernel and
  digests at most once per `(source-id, path, canonical-container, output-scope,
  extraction-policy)` tuple.

  For whole-file anchors (`container` and `output_scope` both nil), returns
  immediately without parsing or incrementing `:containers_evaluated`.
  Returns `[cache' result]`."
  [cache source-id path ^bytes raw-bytes {:keys [output_scope container]} extraction-policy]
  (if (and (nil? container) (nil? output_scope))
    [cache (result/ok {:effective-bytes raw-bytes
                       :container-node nil})]
    (let [k [source-id path (canonical-container-key container) output_scope extraction-policy]]
      (if (contains? (:containers cache) k)
        [cache (get-in cache [:containers k])]
        (let [[cache1 scope-res] (project-scope cache source-id path raw-bytes output_scope)]
          (if (result/err? scope-res)
            (let [cache2 (-> cache1
                             (assoc-in [:containers k] scope-res)
                             (record-stat :containers_evaluated))]
              [cache2 scope-res])
            (let [scoped-val (:value scope-res)
                  ^String scoped-text (:text scoped-val)
                  ^bytes effective-bytes (if (some? output_scope)
                                           (.getBytes scoped-text StandardCharsets/UTF_8)
                                           raw-bytes)]
              (if (some? container)
                (let [doc-kind (if (= :html_element (:kind container)) :html :markdown)
                      [cache2 parsed-res] (parse-doc cache1 source-id path doc-kind effective-bytes output_scope)]
                  (if (result/err? parsed-res)
                    (let [cache3 (-> cache2
                                     (assoc-in [:containers k] parsed-res)
                                     (record-stat :containers_evaluated))]
                      [cache3 parsed-res])
                    (let [level2-res (anchor/resolve-container-level
                                      raw-bytes
                                      {:output_scope output_scope :container container}
                                      (cond-> (assoc (:opts cache2)
                                                     :scoped scoped-val
                                                     :parsed-doc (:value parsed-res))
                                        (seq (:ignore_spans extraction-policy))
                                        (assoc :ignore-spans (:ignore_spans extraction-policy))))
                          cache3 (-> cache2
                                     (assoc-in [:containers k] level2-res)
                                     (record-stat :containers_evaluated))]
                      [cache3 level2-res])))
                (let [level2-res (anchor/resolve-container-level
                                  raw-bytes
                                  {:output_scope output_scope :container nil}
                                  (cond-> (assoc (:opts cache1) :scoped scoped-val)
                                    (seq (:ignore_spans extraction-policy))
                                    (assoc :ignore-spans (:ignore_spans extraction-policy))))
                      cache2 (-> cache1
                                 (assoc-in [:containers k] level2-res)
                                 (record-stat :containers_evaluated))]
                  [cache2 level2-res])))))))))

(defn render-html-doc-text
  "Renders stripped plain text for an HTML document reusing the cached parsed
  DOM when available. Returns `[cache' text-or-nil]`."
  [cache source-id path ^bytes effective-bytes output-scope]
  (let [[cache' parsed-res] (parse-doc cache source-id path :html effective-bytes output-scope)]
    (if (result/ok? parsed-res)
      [cache' (html/render-document-text-from-doc (:parsed (:value parsed-res)))]
      [cache' nil])))

(defn render-markdown-plain-text
  "Renders whole-file Markdown plain text via the cached `:markdown-plain-text`
  parse entry. Returns `[cache' result]`."
  [cache source-id path ^bytes effective-bytes output-scope]
  (let [[cache' parsed-res] (parse-doc cache source-id path :markdown-plain-text effective-bytes output-scope)]
    [cache' (result/map-ok parsed-res :rendered-text)]))
