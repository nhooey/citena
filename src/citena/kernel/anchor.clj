(ns citena.kernel.anchor
  "Lean-style Evidence/Anchor kernel entry point coordinating UTF-8 decoding,
  SHA-256 content digests, document parsers, W3C container/span envelope
  resolution, and immutable per-run source caches.

  Depends strictly on kernel primitives and parsers with zero imports from
  epistemic-graph, IR, composition, view-model, CLI, or emitter layers."
  (:require
   [citena.anchor :as anchor]
   [citena.hash :as hash]
   [citena.normalizer :as normalizer]
   [citena.parser :as parser]
   [citena.source-cache :as source-cache]
   [citena.utf8 :as utf8]))

(defn ->utf8-bytes
  "Converts a UTF-8 string or byte array into UTF-8 bytes."
  [input]
  (utf8/->utf8-bytes input))

(defn decode-utf8
  "Strictly decodes UTF-8 bytes enforcing size and UTF-8 validity."
  ([raw-bytes]
   (utf8/decode-utf8 raw-bytes))
  ([raw-bytes opts]
   (utf8/decode-utf8 raw-bytes opts)))

(defn decode-input
  "Converts and strictly decodes a UTF-8 string or byte array."
  ([input]
   (utf8/decode-input input))
  ([input opts]
   (utf8/decode-input input opts)))

(defn sha256-bytes
  "Computes canonical `sha256:<hex>` digest for raw bytes."
  [^bytes raw-bytes]
  (hash/sha256-bytes raw-bytes))

(defn sha256-string
  "Computes canonical `sha256:<hex>` digest for a UTF-8 string."
  [^String text]
  (hash/sha256-string text))

(defn canonical-json
  "Serializes `data` as RFC 8785-style deterministic canonical JSON."
  [data]
  (hash/canonical-json data))

(defn resolve-parsers
  "Resolves the effective document parser registry from `opts`."
  [opts]
  (parser/resolve-parsers opts))

(defn default-normalizers
  "Returns the built-in in-process `Normalizer` registry."
  ([]
   (normalizer/default-normalizers))
  ([opts]
   (normalizer/default-normalizers opts)))

(defn resolve-normalizers
  "Resolves the effective `Normalizer` registry from `opts`."
  ([]
   (normalizer/resolve-normalizers))
  ([opts]
   (normalizer/resolve-normalizers opts)))

(defn lookup-normalizer
  "Looks up a `Normalizer` by symbolic ID or media type, failing closed with
  `:normalizer/no-plugin` for unconfigured `cmd:*` plugins."
  [normalizers id-or-media-type]
  (normalizer/lookup-normalizer normalizers id-or-media-type))

(defn normalize-document
  "Normalizes raw UTF-8 bytes for `media-type` via the registered normalizer
  contract `(media_type, raw_bytes, config) -> {canonical_text, envelopes[],
  doc_hash, metadata}`."
  ([media-type raw-bytes]
   (normalizer/normalize-document media-type raw-bytes))
  ([media-type raw-bytes opts]
   (normalizer/normalize-document media-type raw-bytes opts)))

(defn effective-span
  "Returns the effective Level 3 span selector from `{:span :container}`."
  [spec]
  (anchor/effective-span spec))

(defn canonicalize-span-selector
  "Canonicalizes a W3C `TextQuoteSelector` or `RangeSelector` map."
  [span]
  (anchor/canonicalize-span-selector span))

(defn canonicalize-container-selector
  "Canonicalizes a W3C `CssSelector` container map (and nested `:refinedBy`)."
  [container]
  (anchor/canonicalize-container-selector container))

(defn validate-anchor-spec
  "Validates pre-parse invariants on `{:output_scope :container :span}`."
  [spec]
  (anchor/validate-anchor-spec spec))

(defn parse-document
  "Parses raw UTF-8 document bytes into a reusable parsed representation."
  ([doc-kind ^bytes raw-bytes]
   (anchor/parse-document doc-kind raw-bytes))
  ([doc-kind ^bytes raw-bytes opts]
   (anchor/parse-document doc-kind raw-bytes opts)))

(defn resolve-container-level
  "Resolves Level 2 projection (`:output_scope`) and/or container (`:container`)."
  ([^bytes raw-bytes spec]
   (anchor/resolve-container-level raw-bytes spec))
  ([^bytes raw-bytes spec opts]
   (anchor/resolve-container-level raw-bytes spec opts)))

(defn resolve-span-level
  "Resolves Level 3 span extraction against a resolved Level 2 map."
  [file-sha container-level spec opts]
  (anchor/resolve-span-level file-sha container-level spec opts))

(defn resolve-anchor
  "Resolves a 3-level nested-envelope W3C anchor against raw UTF-8 bytes."
  ([doc-input anchor-spec]
   (anchor/resolve-anchor doc-input anchor-spec))
  ([doc-input anchor-spec opts]
   (anchor/resolve-anchor doc-input anchor-spec opts)))

(defn new-source-cache
  "Creates an empty immutable per-run source evaluation cache."
  ([]
   (source-cache/new-cache))
  ([opts]
   (source-cache/new-cache opts)))

(defn cache-stats
  "Returns the deterministic `:citena/DriftStats` counter map from `cache`."
  [cache]
  (source-cache/stats cache))

(defn load-source
  "Fetches, validates, and digests `(source-id, path)` at most once per run."
  [cache source-store source-id path overlay]
  (source-cache/load-source cache source-store source-id path overlay))
