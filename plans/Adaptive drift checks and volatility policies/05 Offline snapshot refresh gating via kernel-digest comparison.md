---
state: implemented
needs:
  - per-source-check-policies-and-reusable-volatility-profiles
  - quiet-outer-churn-reporting-and-audit-observability
  - Registry ergonomics and schema composition/citation-pinning-and-minimal-kernel-inspection
touches:
  - src/citena/snapshot.clj
  - src/citena/schema.clj
  - src/citena/defaults.clj
  - resources/citena/defaults.yaml
  - src/citena/api.clj
  - src/citena/cli.clj
  - tools/check-schemas
  - tools/validate-schemas
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/snapshot_test.clj
  - test/citena/cli_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Offline snapshot refresh gating via kernel-digest comparison

## Observed state

After `Registry ergonomics and schema composition` and `quiet-outer-churn-reporting-and-audit-observability` land, `citena` suppresses outer-chrome noise during `verify` and `drift`, but provides no offline command or library API allowing an external snapshot fetcher to test whether a downloaded candidate page's scoped content kernel actually changed before overwriting a vendored snapshot in Git.
Without a kernel-digest gate, scheduled refresh jobs commit daily meaningless snapshot diffs on date-stamped or nonce-rotated webpages and invalidate `citena verify`'s zero-parse Level 1 fast path.

## Desired state

- Pure core namespace `src/citena/snapshot.clj` (exposed via `citena.api/check-snapshot`) compares caller-supplied candidate UTF-8 bytes against the project's pinned citations (and source-level default `container` / `output_scope` when zero citations yet reference that file) for a target `(source_id, path)` strictly offline with zero filesystem mutation and zero network I/O, reusing `citena.source_cache`, `citena.policy`, and `citena.drift`:
  - **`:identical` verdict (`raw_changed: false`, `kernel_changed: false`, `should_update: false`):** candidate `file_sha256` matches every pinned `file_sha256` and declared `witness.snapshot_sha256` (or, for a zero-citation source omitting `witness.snapshot_sha256`, matches the mounted baseline snapshot's `file_sha256`) with zero AST/DOM parsing.
  - **`:outer-churn-only` verdict (`raw_changed: true`, `kernel_changed: false`):** candidate raw bytes differ, every anchored citation on `(source_id, path)` declares a Level 2 boundary (`container` or `output_scope`) and verifies unchanged at Level 2 `container_exact_sha256` (or, when zero citations reference that file yet, the candidate's source-level `container`/`output_scope` kernel digest matches the mounted baseline snapshot's kernel digest), and `should_update` is `false` when effective `outer_churn` is `:suppress` (or `:kernel-only? true`) and `true` when effective `outer_churn` is `:report` without `:kernel-only? true`.
  - **`:kernel-changed` verdict (`raw_changed: true`, `kernel_changed: true`, `should_update: true`):** at least one citation on `(source_id, path)` classifies as `context-drift` or `quote-drift` against the candidate bytes, or any anchored citation on `(source_id, path)` lacks a Level 2 `container` or `output_scope` boundary (whole-file anchor) while raw bytes differ, or an unanchored snapshot-only witness's raw bytes differ from `witness.snapshot_sha256`, or a zero-citation source has no mounted baseline kernel or no Level 2 boundary while raw bytes differ (fail-safe: never silently drop updates when no verified Level 2 kernel boundary exists, even under `--kernel-only`).
  - Attaches per-citation affected drift items with `citena.privacy`-redacted unified diffs, candidate `observed_file_sha256`, and deterministic `DriftStats`.
- Closed Malli schema `:citena/SnapshotCheckReport` in `src/citena/schema.clj` is exported as `snapshot-check.schema.json` in `packages.<system>.schemas` (listed in `resources/citena/defaults.yaml` `schema.exported_schemas` and validated by `tools/check-schemas` and `tools/validate-schemas` against `test/fixtures/schemas/snapshot-check.{valid,invalid}.yaml`).
- `src/citena/cli.clj` exposes an AOT-safe `citena snapshot check` subcommand (with `babashka.cli/format-opts` help metadata and zero `requiring-resolve`) accepting `--project`, `--config`, `--sources`, `--citations`, `--document`, `--source ID=DIR`, `--allow-store-root`, `--source-id <ID>`, `--path <rel>` (optional when inherited from `SourceEntry`), `--candidate <file>` (read via bounded `limits.max_file_bytes` and strict UTF-8), `--kernel-only`, `--show-private`, `--format human|json`, and `--help`:
  - Exit `0`: `should_update` is `false` (external fetcher discards the candidate file and avoids a noisy Git commit).
  - Exit `1`: `should_update` is `true` (external fetcher writes the candidate snapshot and opens a reviewable change).
  - Exit `2`: CLI usage error, unknown `source_id`, missing or oversized `--candidate`, invalid UTF-8, schema error, or path/symlink containment violation.
- `spec/SPEC.md` and `spec/fixtures/` specify `citena snapshot check`, the three-way verdict table, zero-citation and snapshot-only fallbacks, exit-code contract, and privacy redaction rules for JVM-versus-Rust parity.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/snapshot-check.{valid,invalid}.yaml` against Nix-generated `snapshot-check.schema.json` in `packages.<system>.schemas`.
- Unit and `test.check` property tests in `test/citena/snapshot_test.clj` confirm:
  - Identical candidate bytes return `:identical` (`should_update: false`, `files_parsed == 0`).
  - Dynamic webpage candidate bytes rotating CSRF tokens, date banners, nav chrome, CSS class hashes, or `exclude`-matched widgets return `:outer-churn-only` (`should_update: false` on `outer_churn: suppress`, `should_update: true` on `outer_churn: report` unless `:kernel-only? true`) with `files_parsed == 1`.
  - Visible prose edits inside a scoped container, quote edits, missing selectors, raw byte edits on whole-file anchored citations lacking a Level 2 boundary (even under `--kernel-only`), unanchored snapshot-only byte edits, or byte edits on a boundary-less zero-citation source return `:kernel-changed` (`should_update: true`) with affected citation IDs and `citena.privacy`-redacted diffs.
- CLI tests in `test/citena/cli_test.clj` confirm `citena snapshot check` exits `0` on `should_update: false`, exits `1` on `should_update: true`, exits `2` on unknown `source_id` / oversized candidate / containment escape, never mutates any file on disk, and emits valid canonical JSON under `--format json`.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli` with `snapshot check` conformance fixtures (`case.yaml`) under `spec/fixtures/`.

## Transition

1. Settle the `citena snapshot check` subcommand shape and exit-code contract in [`_1-decisions.md`](_1-decisions.md#offline-snapshot-refresh-gating) before adding `:citena/SnapshotCheckReport` to `src/citena/schema.clj` and registering `snapshot-check` in `resources/citena/defaults.yaml` and `schema/default-export-roots`.
2. Implement pure `check-snapshot` in `src/citena/snapshot.clj` (filtering project citations for `(source_id, path)`, injecting an in-memory single-entry `:source-store` overlay for the candidate bytes over the shared `citena.source_cache` and `citena.policy` pipeline, and computing the three-way verdict plus zero-citation / snapshot-only fallbacks).
3. Expose `citena.api/check-snapshot` (with universal `citena.privacy` redaction and `:citena/SnapshotCheckReport` validation) and wire AOT-safe `citena snapshot check` in `src/citena/cli.clj` reading `--candidate` strictly through bounded UTF-8 file helpers.
4. Update `tools/check-schemas`, `tools/validate-schemas`, and `test/fixtures/schemas/snapshot-check.{valid,invalid}.yaml`, then add `snapshot check` conformance fixtures (`case.yaml`) under `spec/fixtures/` and document the contract in `spec/SPEC.md`.
