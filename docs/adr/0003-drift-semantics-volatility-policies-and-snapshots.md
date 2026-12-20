# ADR 0003 — Drift semantics, volatility policies, and offline snapshots

- **Status:** Accepted.
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Fifth `:unanchored` drift status for non-local witnesses

`:citena/DriftStatus` includes `:unanchored` alongside the four anchored states (`fresh`, `ambient-update`, `context-drift`, `quote-drift`), paired with reasons `:no-local-snapshot` and `:unanchored-witness` and a `summary.unanchored` counter.
`:unanchored` is non-failing (`failed: false`, exit `0`) by default even under `--strict`, and strict consumers opt into failing via `drift.fail_on: [quote-drift, unanchored]`.
Anchored `git_span`/`local_file` citations and mounted snapshot anchors still resolve strictly through the 4-state hash truth table and fail with `quote-drift` / `:missing-file` when absent.

- **Rejected — separate top-level `unanchored` array on `DriftReport`:** splits citation evaluation results across two arrays and complicates per-citation joining in `pairs` and downstream dashboards.
- **Rejected — `status: fresh` with `unanchored: true`:** violates fail-closed auditability because any consumer filtering on `status == "fresh"` mistakes unverified remote citations for hash-verified ones.
- **Rejected — failing `:unanchored` unconditionally under `--strict`:** forces mixed registries to weaken `--strict` globally whenever a `bibliographic` or `experiment` witness lacks a local file.

## 2. Negative-evidence `mode: absence` semantics

`:citena/Mode` includes `absence` alongside `transclude`, `cite`, and `diverge`.
`citena.graph` permits `mode: absence` on `verification_status: unsupported` (and `partial` for unsupported sub-capabilities), rejects it on `verified` and `unverified`, and `citena.compose` never transcludes it, while `citena.drift` still checks the cited exhaustive catalog so maintainers re-verify when upstream adds rows or sections.

- **Rejected — orthogonal `polarity: positive | negative` field:** permits invalid combinations such as `mode: transclude` with `polarity: negative` unless cross-field JSON Schema `if`/`then` constraints mirror Malli validation.
- **Rejected — encoding absence only in free-text `notes`/`reasons`:** prevents `citena.graph`, `pairs`, and downstream linters from mechanically distinguishing absence-from-enumeration from explicit upstream non-support statements.
- **Rejected — forbidding `span` on `mode: absence`:** too rigid when the exhaustive catalog is a single `heading_section`, `table`, or CLI `border_section` inside a larger document.

## 3. Offline vendored snapshots and `snapshot_sha256` baseline semantics

Vendored `web_doc` and `local_cli` snapshots reuse `--source <id>=<dir>` mounts plus optional relative `path` on `SourceEntry` (or `Citation`), preserving `Path.toRealPath()` containment, `/nix/store` allowlisting, `limits.max_file_bytes`, and `:watch` glob tracking with zero network I/O.
`snapshot_sha256` acts as the Level 1 whole-snapshot provenance baseline: anchored snapshot citations still classify raw-byte divergence with unchanged container and quote hashes as `ambient-update` (exit `0`), while unanchored snapshot-only witnesses verify raw bytes directly against `snapshot_sha256` (`fresh` or `quote-drift` / `:snapshot-mismatch`).

- **Rejected — strict pre-anchor `snapshot_sha256` gate on anchored citations:** turns routine webpage chrome/nonce churn into false `quote-drift` and defeats nested-envelope `ambient-update` isolation.
- **Rejected — content-addressed `--snapshot-store` blob directory:** loses human-readable filenames in Git diffs and breaks `:watch` glob inventory tracking.
- **Rejected — inline payloads in `sources.yaml` or `--online` fetching:** bloats YAML past `limits.max_yaml_code_points` or breaks offline reproducible `nix flake check` sandboxes.

## 4. Pure per-run caching and layered short-circuit evaluation

Source-byte, AST/DOM parse, and Level 2 container/scope caches are strictly pure immutable maps threaded through a single evaluation run (`citena.drift/evaluate-drift`, `citena.snapshot/check-snapshot`), emitting only deterministic structural counters in `DriftStats` with zero wall-clock timings.
`drift.check_mode: layered` is the default, paired with `--full-audit` (`drift.check_mode: full`, always forced inside `citena pin` round-trip verification):

- Pre-short-circuit guards validate malformed anchors, missing files, invalid UTF-8, and `:unanchored`/snapshot-only witnesses before short-circuiting.
- Level 1 → Level 2 short-circuits to `:fresh` (`:evaluated_to :file`, `:short_circuited true`) with zero AST/DOM parsing when `file_sha256` matches both pinned `file_sha256` and any declared `snapshot_sha256`.
- Level 2 → Level 3 short-circuits (`:evaluated_to :container`, `:short_circuited true`) only when `container_exact_sha256` matches AND the container is mathematically closed under Level 2 exact hashing (never on `container_norm_sha256` alone, and never on Markdown `match_mode: rendered_text` because an outer link-reference definition can change rendered text without changing container bytes).
- `observed_hashes` reports only digests actually computed (truthful partial hashes).

- **Rejected — persistent `.citena-cache/` on disk or global memoization atoms:** introduces mtime/inode invalidation hazards, read-only Nix sandbox failures, or unbounded heap retention in long-lived REPLs.
- **Rejected — eager full evaluation as default or copying `pinned_hashes` into `observed_hashes`:** taxes every unchanged CI run with unnecessary DOM/AST parsing or fabricates uncomputed digests.

## 5. Volatility profiles, bounded `ignore_spans`, quiet suppression, and `citena snapshot check`

- **Reusable volatility profiles (`src/citena/policy.clj`):** baseline profiles (`static-file`, `volatile-web`, `volatile-cli`) live in `resources/citena/defaults.yaml` and extend cleanly via catalog-local `sources.yaml` `profiles:` with single-parent acyclic `extends` and strict precedence (`static-file` → profile chain → `SourceEntry.check_policy` → `Citation.check_policy`).
  `html_exclude` replaces inherited lists while `html_exclude_extra` appends, and citation `html_element.exclude` unions additively unless `inherit_exclude: false`.
  Activating `outer_churn: suppress` on a whole-file anchor fails closed in `citena.graph` rather than silently degrading to `report`.
  Flat per-source boolean flags and automatic `web_doc` suppression were rejected to prevent flag soup and silent suppression on static versioned docs.
- **Opt-in bounded `ignore_spans`:** structural DOM `exclude` and CLI `output_scope` remain primary; for bare un-selectable inline noise inside relevant paragraphs, opt-in literal `start`/`end` delimiter rules bounded by single-paragraph scope and `max_chars` (capped by `limits.max_ignore_span_chars`) replace matched fragments with the fixed visible sentinel `"[citena:volatile]"` in linear time.
  User regexes, NLP date scrubbers, and container-wide suppression were rejected for ReDoS, cross-language divergence, and false-negative hazards.
- **Quiet outer-churn suppression:** when `outer_churn: suppress` is active, Level 1 differs, and Level 2 `container_exact_sha256` matches, items classify as `:status :fresh` with `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, and `summary.suppressed_outer_churn`, omitted from default human per-item listings unless `--show-suppressed` or `--no-suppress` is passed, while JSON always emits full metadata.
  Keeping `:status :ambient-update` or adding a sixth `:citena/DriftStatus` enum value was rejected to keep `drift.fail_on: [quote-drift, ambient-update]` and exhaustive status switches clean.
- **Offline `citena snapshot check` refresh gating:** a dedicated read-only subcommand evaluates a local `--candidate <file>` against all citations referencing `(source_id, path)` under the effective policy, returning a three-way `:verdict` (`:identical`, `:outer-churn-only`, `:kernel-changed`) and standard `--check` exit codes (`0` no update needed, `1` update needed, `2` error) so external fetchers discard outer-churn-only downloads without noisy Git diffs.
  Overloading `citena drift` or `citena pin`, or adding network fetching/in-place writing, was rejected to preserve exit-code clarity and `citena`'s strictly offline read-only boundary.
