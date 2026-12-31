(ns citena.kernel.drift
  "Lean-style Drift/Snapshot/Watch kernel entry point coordinating pure overlay
  resolution, 4-state drift classification, snapshot refresh gating, and watch
  gap detection.

  Depends strictly on kernel namespaces with zero imports from epistemic-graph,
  IR, composition, view-model, CLI, or emitter layers."
  (:require
   [citena.drift :as drift]
   [citena.kernel.overlay :as overlay]
   [citena.snapshot :as snapshot]
   [citena.watch :as watch]))

(defn resolve-overlay
  "Resolves a citation map over an optional `sources` catalog and volatility
  profiles into an effective anchor overlay."
  ([sources-map citation]
   (overlay/merge-source-overlay sources-map citation))
  ([sources-map citation opts]
   (overlay/merge-source-overlay sources-map citation opts)))

(defn classify-hashes
  "Pure lookup mapping `[file-match? container-exact-match?
  container-norm-match? quote-match?]` to `{:status :reason :rewrap_only}`."
  [file-match? container-exact-match? container-norm-match? quote-match?]
  (drift/classify-hashes file-match? container-exact-match? container-norm-match? quote-match?))

(defn unified-diff
  "Builds a deterministic unified diff map for `expected-text` vs `actual-text`."
  [label expected-text actual-text]
  (drift/unified-diff label expected-text actual-text))

(defn evaluate-citation
  "Evaluates a single citation against `sources-map` and an offline
  `source-store`."
  ([citation sources-map source-store]
   (drift/evaluate-citation citation sources-map source-store))
  ([citation sources-map source-store opts]
   (drift/evaluate-citation citation sources-map source-store opts)))

(defn evaluate-drift
  "Evaluates a sequence of citations and optional `:watch` rules offline,
  returning a `:citena/DriftReport` map."
  [citations opts]
  (drift/evaluate-drift citations opts))

(defn extract-excerpt
  "Purely slices candidate upstream UTF-8 bytes according to a snapshot excerpt
  spec."
  ([upstream-input spec]
   (snapshot/extract-excerpt upstream-input spec))
  ([upstream-input spec opts]
   (snapshot/extract-excerpt upstream-input spec opts)))

(defn check-snapshot
  "Compares caller-supplied candidate UTF-8 bytes against pinned citations or
  source-level Level 2 boundaries, returning a `:citena/SnapshotCheckReport`."
  ([project-spec candidate-input]
   (snapshot/check-snapshot project-spec candidate-input))
  ([project-spec candidate-input opts]
   (snapshot/check-snapshot project-spec candidate-input opts)))

(defn validate-glob-pattern
  "Validates a watch glob pattern against Java NIO `PathMatcher` syntax."
  [pattern]
  (watch/validate-glob-pattern pattern))

(defn merge-watch-lock
  "Deterministically merges machine-updated watermarks from `watch-lock` over
  authored `watch-entries`."
  [watch-entries watch-lock]
  (watch/merge-watch-lock watch-entries watch-lock))

(defn detect-watch-gaps
  "Evaluates declared `:watch` rules offline against inventories and snapshots."
  ([watch-entries inventories]
   (watch/detect-watch-gaps watch-entries inventories))
  ([watch-entries inventories opts]
   (watch/detect-watch-gaps watch-entries inventories opts)))
