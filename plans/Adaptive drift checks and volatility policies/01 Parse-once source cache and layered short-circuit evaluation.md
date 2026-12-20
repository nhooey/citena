---
state: implemented
needs:
  - Registry ergonomics and schema composition/offline-snapshot-sources-for-web-and-cli-witnesses
  - Registry ergonomics and schema composition/local-cli-output-scoping-selectors
  - Registry ergonomics and schema composition/html-dom-subset-container-anchoring
touches:
  - src/citena/source_cache.clj
  - src/citena/anchor.clj
  - src/citena/drift.clj
  - src/citena/html.clj
  - src/citena/schema.clj
  - src/citena/defaults.clj
  - resources/citena/defaults.yaml
  - src/citena/api.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/drift_test.clj
  - test/citena/cli_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Parse-once source cache and layered short-circuit evaluation

## Observed state

After `Registry ergonomics and schema composition` adds vendored snapshots, `html_element` DOM anchoring, and `local_cli` `output_scope`, `evaluate-drift` and `evaluate-resolved-overlay` in `src/citena/drift.clj` still call `source-store`, `hash/sha256-bytes`, and `anchor/resolve-anchor` independently for every citation, re-reading and re-parsing the same source document and container once per citation.
Even when Level 1 `file_sha256` (and optional `witness.snapshot_sha256`) matches the pinned digest, `evaluate-resolved-overlay` still parses the full Markdown AST or HTML5 DOM and resolves Level 2 containers and Level 3 spans, and `DriftReport` exposes no check-depth or deterministic evaluation counters.

## Desired state

- Pure namespace `src/citena/source_cache.clj` threads an immutable per-run cache through `citena.drift/evaluate-drift` (with zero global mutable state) so each `(source_id, path)` is fetched from `source-store` and SHA-256 hashed at most once, each Markdown AST or HTML5 `jsoup` DOM is lazily parsed at most once on first Level 2/3 access, and each distinct `(source_id, path, canonical-container, canonical-output-scope)` Level 2 kernel and digest pair is computed at most once.
- `resources/citena/defaults.yaml` and `src/citena/defaults.clj` define `drift.check_mode` (`layered` default, `full` exhaustive) with zero defaults hardcoded in Clojure, and `citena.api` (`:check-mode` / `:full-audit`) and `citena.cli` (`--full-audit` on `verify` and `drift`) expose explicit exhaustive-audit mode.
- Default `:layered` evaluation runs pre-short-circuit guards first (unanchored witnesses, snapshot-only witnesses, missing source files, invalid UTF-8, missing or malformed `:span`/`:match_mode` including `html_element` with `raw_markdown`, missing `:hashes`, and incomplete container-hash pairs) and then cascades strictly outer-to-inner:
  - **Level 1 → Level 2 short-circuit:** when observed `file_sha256` equals pinned `hashes.file_sha256` (and also equals `witness.snapshot_sha256` whenever declared), evaluation terminates immediately as `:fresh` (`:reason :unchanged`, `:evaluated_to :file`, `:short_circuited true`) with zero AST/DOM parsing and truthful partial `:observed_hashes` (`{:file_sha256 ...}`).
  - **Level 2 → Level 3 short-circuit:** when Level 1 differs and the citation has a Level 2 boundary (`container` or `output_scope`), evaluation resolves the cached Level 2 kernel and short-circuits before Level 3 span extraction (`:evaluated_to :container`, `:short_circuited true`, `:observed_hashes {:file_sha256 ... :container_exact_sha256 ...}`) if and only if `container_exact_sha256` matches pinned `container_exact_sha256` AND the target is closed under Level 2 exact hashing (`raw_markdown` Markdown containers, `html_element` containers, or `local_cli` `output_scope`).
  - **Soundness exclusions:** Level 2 never short-circuits when `container_exact_sha256` mismatches (even if `container_norm_sha256` matches) and never short-circuits Markdown `match_mode: rendered_text` citations (where outer link-reference definitions `[ref]: url` alter `:rendered-text` without modifying container bytes).
  - **Exhaustive `--full-audit` mode (`:full`):** retains the parse-once source and container cache while disabling both short-circuits so every applicable Level 1, Level 2, and Level 3 digest is recomputed against the 16-row `classification-table`, catching hand-edited or corrupted manifests; single-citation `citena.drift/evaluate-citation` preserves `:full` when `:check-mode` is omitted so single-citation callers (including `citena.pin` prior to Leaf `02`) remain exhaustive unless opting into `:layered`.
- Closed Malli definitions in `src/citena/schema.clj` (exported purely via Nix `packages.<system>.schemas`) add `:evaluated_to` (`:file | :container | :span | :none`) and `:short_circuited` (`:boolean`) to `:citena/DriftItem` and deterministic, wall-clock-free `:stats` (`:citena/DriftStats`: `sources_loaded`, `files_parsed`, `containers_evaluated`, `short_circuited_file`, `short_circuited_container`, `full_span_evaluations`) to `:citena/DriftReport`.
- `spec/SPEC.md` and `spec/fixtures/` specify the exact outer-to-inner short-circuit rules, Markdown `rendered_text` soundness boundary, truthful partial `observed_hashes`, and deterministic `DriftStats` counts for JVM-versus-Rust parity.

### Check

- Counting-spy unit and `test.check` property tests in `test/citena/drift_test.clj` evaluate 50 citations targeting one Markdown or HTML snapshot file and assert:
  - `sources_loaded == 1`, `files_parsed == 0`, `containers_evaluated == 0`, `short_circuited_file == 50` when Level 1 `file_sha256` matches.
  - `sources_loaded == 1`, `files_parsed == 1`, `containers_evaluated == 1`, `short_circuited_container == 50`, `full_span_evaluations == 0` when outer bytes change and all 50 citations share one `html_element` or `raw_markdown` container with unchanged `container_exact_sha256`.
  - Under `--full-audit`, `files_parsed == 1` (cache still active), `short_circuited_file == 0`, `short_circuited_container == 0`, and hand-corrupted `quote_sha256` or `container_norm_sha256` fails deterministically even when `file_sha256` matches.
- Soundness regression tests verify Level 2 does not short-circuit on prose rewraps (`container_exact_sha256` mismatch with `container_norm_sha256` match), on Markdown `match_mode: rendered_text` when an outer link-reference definition changes rendered text, on `witness.snapshot_sha256` mismatch against `observed_file_sha`, or on malformed partial anchors or invalid `:span` / `:match_mode` selectors under direct `citena.drift` calls.
- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/drift-report.{valid,invalid}.yaml` against Nix-generated `drift-report.schema.json` covering `:evaluated_to`, `:short_circuited`, partial `:observed_hashes`, and `:stats`.
- CLI tests in `test/citena/cli_test.clj` and `spec/fixtures/` conformance cases pass under `nix flake check` including `--full-audit` exit codes and deterministic JSON `:stats`.

## Transition

1. Settle default `:layered` short-circuiting, partial `:observed_hashes`, and `--full-audit` semantics in [`_1-decisions.md`](_1-decisions.md#layered-short-circuiting-and-audit-boundary) before updating `resources/citena/defaults.yaml`, `src/citena/defaults.clj`, and `:citena/DriftItem` / `:citena/DriftStats` / `:citena/DriftReport` in `src/citena/schema.clj`.
2. Factor Level 2 container resolution out of `anchor/resolve-anchor` in `src/citena/anchor.clj` (and `src/citena/html.clj`) into composable pure step functions (`parse-document` → `resolve-container-level` → `resolve-span-level`) so callers can short-circuit cleanly between layers without duplicating anchor logic.
3. Implement immutable per-run caching and deterministic counter accumulation in `src/citena/source_cache.clj` and thread it through `citena.drift/evaluate-drift` with pre-short-circuit validation guards and Level 1 / Level 2 soundness checks.
4. Wire `:check-mode` / `:full-audit` through `src/citena/api.clj` and `--full-audit` in `src/citena/cli.clj` (keeping direct `citena.drift/evaluate-citation` calls defaulting to `:full` unless `:check-mode` is specified), update `test/fixtures/schemas/drift-report.{valid,invalid}.yaml`, and add short-circuit and soundness fixtures (`case.yaml`) under `spec/fixtures/` alongside `spec/SPEC.md` rules.
