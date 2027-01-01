(ns citena.schema
  "Authoritative closed Malli schemas, extensible domain registry seam,
  programmatic IR extension helpers, and offline Draft 2020-12 JSON Schema
  exporter for citena."
  (:require
   [citena.result :as result]
   [citena.schema.bundle :as schema-bundle]
   [citena.schema.definitions :as schema-defs]
   [citena.schema.invariants :as schema-inv]
   [citena.schema.json-schema :as schema-json]
   [citena.schema.primitives :as prim]
   [malli.core :as m]
   [malli.error :as me]
   [malli.transform :as mt]))

(def rfc6901-pointer-re
  "Regular expression matching an empty string or valid RFC 6901 JSON Pointer."
  prim/rfc6901-pointer-re)

(def ir-common-node-entries
  "Shared Malli `:map` entry vectors present on every IR node schema."
  schema-defs/ir-common-node-entries)

(def ir-node-kinds
  "Ordered built-in IR node kinds."
  schema-defs/ir-node-kinds)

(def ir-node-schema-names
  "Maps each built-in IR node kind to its canonical schema suffix."
  schema-defs/ir-node-schema-names)

(def ir-node-field-specs
  "Returns a map `{kind [malli-map-entries...]}` for all 7 built-in IR node
  kinds, parameterizing recursive `:children` vectors by `child-node-ref`."
  schema-defs/ir-node-field-specs)

(def build-ir-node-schemas
  "Builds closed Malli schemas for all 7 built-in IR node kinds plus a
  `:multi {:dispatch :kind}` union schema under `:node-ref`."
  schema-defs/build-ir-node-schemas)

(def witness-kinds
  "Ordered built-in domain witness kinds."
  schema-defs/witness-kinds)

(def witness-schema-names
  "Maps each built-in witness kind to its canonical schema suffix."
  schema-defs/witness-schema-names)

(def witness-field-specs
  "Map `{kind [malli-map-entries...]}` for all built-in domain witness kinds."
  schema-defs/witness-field-specs)

(def build-witness-schemas
  "Builds closed Malli schemas for all built-in domain witness kinds plus a
  `:multi {:dispatch :kind}` union schema under `:witness-ref`."
  schema-defs/build-witness-schemas)

(def default-export-roots
  "Maps exported schema base names to their root registry schema key."
  schema-defs/default-export-roots)

(defn base-registry
  "Returns the immutable map of core citena Malli schema definitions."
  []
  schema-defs/core-definitions)

(defn extend-registry
  "Returns a merged schema registry map combining core citena schemas with
  caller or downstream domain extensions."
  [extensions]
  (merge schema-defs/core-definitions extensions))

(defn schema-for
  "Compiles the Malli schema for registry keyword `schema-or-key` (resolved via
  `[:ref schema-or-key]`) or an inline Malli schema vector against
  `definitions` (defaulting to `base-registry`)."
  ([schema-or-key]
   (schema-for schema-or-key schema-defs/core-definitions))
  ([schema-or-key definitions]
   (schema-json/compile-schema schema-or-key definitions)))

(defn- keywordize-keys-deep
  [x]
  (cond
    (map? x)
    (-> x
        (update-keys #(if (string? %) (keyword %) %))
        (update-vals keywordize-keys-deep))

    (sequential? x) (mapv keywordize-keys-deep x)
    :else x))

(defn- prepare-multi-dispatch
  [schema _options]
  (let [dispatch (:dispatch (m/properties schema))]
    (when (keyword? dispatch)
      (let [dispatch-str (name dispatch)]
        {:enter (fn [x]
                  (if (map? x)
                    (let [has-kw? (contains? x dispatch)
                          raw-v (if has-kw?
                                  (get x dispatch)
                                  (get x dispatch-str))]
                      (if (or has-kw? (contains? x dispatch-str))
                        (-> (if has-kw? x (dissoc x dispatch-str))
                            (assoc dispatch (if (string? raw-v) (keyword raw-v) raw-v)))
                        x))
                    x))}))))

(defn- open-map-decoder
  [schema _options]
  (when (empty? (m/children schema))
    {:enter (fn [x]
              (if (map? x)
                (keywordize-keys-deep x)
                x))}))

(def ^:private ingestion-transformer
  (mt/transformer
   {:decoders {:multi {:compile prepare-multi-dispatch}
               :map {:compile open-map-decoder}}}
   (mt/json-transformer {::mt/keywordize-map-keys true})))

(defn decode
  "Decodes parsed YAML/JSON data `value` against `schema-key` using Malli's
  JSON transformer (keywordizing schema `:map` keys, coercing `:enum`/`:=`
  keywords and `:multi` dispatch tags, deep-keywordizing open `[:map]`
  payloads, and preserving string keys on `:map-of` entries)."
  ([schema-key value]
   (decode schema-key value {}))
  ([schema-key value {:keys [registry] :or {registry schema-defs/core-definitions}}]
   (m/decode (schema-for schema-key registry) value ingestion-transformer)))

(defn check-overlay-hash-pair
  "Validates unresolved citation overlays: enforces co-presence and requires
  both container hashes when `:container` is present, while allowing omitted
  `:container` with both container hashes (inherited from `sources.yaml`)."
  [path container hashes]
  (schema-inv/check-overlay-hash-pair path container hashes))

(defn- explain->errors
  [explanation]
  (let [with-msgs (me/with-error-messages explanation)
        fallback (pr-str (me/humanize explanation))]
    (mapv (fn [{:keys [in message]}]
            (result/error :schema/invalid
                          (or message fallback)
                          (vec in)))
          (:errors with-msgs))))

(defn validate
  "Validates `value` against registry keyword or inline Malli schema
  `schema-or-key` (plus cross-field anchor invariants for registry keywords),
  returning a `citena.result` envelope."
  ([schema-or-key value]
   (validate schema-or-key value {}))
  ([schema-or-key value {:keys [registry] :or {registry schema-defs/core-definitions}}]
   (let [untrusted-errs (when (keyword? schema-or-key)
                          (schema-inv/untrusted-normalizer-errors schema-or-key value))]
     (if (seq untrusted-errs)
       (result/errors untrusted-errs)
       (let [compiled (schema-for schema-or-key registry)]
         (if-let [explanation (m/explain compiled value)]
           (result/errors (explain->errors explanation))
           (let [inv-errs (if (keyword? schema-or-key)
                            (schema-inv/invariant-errors schema-or-key value)
                            [])]
             (if (seq inv-errs)
               (result/errors inv-errs)
               (result/ok value)))))))))

(defn export-json-schemas
  "Exports canonical offline Draft 2020-12 JSON Schemas as a sorted map of
  `{\"<name>.schema.json\" \"<pretty JSON with trailing newline>\"}`."
  ([]
   (export-json-schemas {}))
  ([opts]
   (schema-json/export-json-schemas
    (merge {:registry schema-defs/core-definitions
            :default-roots schema-defs/default-export-roots}
           opts))))

(defn bundle-schema
  "Resolves offline `urn:citena:schema:<name>#/$defs/<Def>` (and manifest root
  `urn:citena:schema:<name>`) references inside a consumer Draft 2020-12 JSON
  Schema map into a single deterministic, self-contained Draft 2020-12 JSON
  Schema with sorted keys and local `#/$defs/citena.*` pointers.

  Options:
  - `:registry` — Malli schema registry (defaults to `base-registry`).
  - `:closure-mode` — `:additional-properties` (default, keeps all bundled
    `citena.*` objects strictly closed) or `:unevaluated-properties` (allows
    `allOf` extension of `citena.*` object and union targets with
    `unevaluatedProperties: false` on extending objects).

  Returns a `citena.result` holding `{:schema map :json pretty-json-string}`."
  ([consumer-schema]
   (bundle-schema consumer-schema {}))
  ([consumer-schema opts]
   (schema-bundle/bundle-schema
    consumer-schema
    (merge {:registry schema-defs/core-definitions
            :closure-mode :additional-properties
            :default-roots schema-defs/default-export-roots}
           opts))))

(defn write-json-schemas!
  "Thin effectful shell writing exported Draft 2020-12 JSON Schemas atomically
  into `out-dir`."
  ([out-dir]
   (write-json-schemas! out-dir {}))
  ([out-dir opts]
   (schema-json/write-json-schemas!
    out-dir
    (merge {:registry schema-defs/core-definitions
            :default-roots schema-defs/default-export-roots}
           opts))))

(defn -main
  "CLI helper supporting `export <out-dir>` for schema generation and parity
  checks."
  [& args]
  (let [[cmd out-dir] args]
    (if (and (= "export" cmd) (some? out-dir))
      (do
        (write-json-schemas! out-dir)
        (shutdown-agents))
      (do
        (binding [*out* *err*]
          (println "Usage: clojure -M -m citena.schema export <out-dir>"))
        (System/exit 1)))))
