---
state: implemented
needs:
  - per-source-check-policies-and-reusable-volatility-profiles
touches:
  - src/citena/drift.clj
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

# Quiet outer-churn reporting and audit observability

## Observed state

After `per-source-check-policies-and-reusable-volatility-profiles` resolves `outer_churn: suppress` on volatile sources, `src/citena/drift.clj` (`classify-hashes`, `build-summary`) still reports every Level 1 byte difference with matching Level 2 digests as `:status :ambient-update`, and `src/citena/cli.clj` (`human-drift`, `human-verify`) prints every citation line noisily with no suppression counters or audit override flags.
Mixed projects that enable `drift.fail_on: [quote-drift, ambient-update]` to fail on unexpected outer edits in static repository files therefore still fail on routine date-banner or CSRF-nonce churn in dynamic webpage snapshots.

## Desired state

- When a citation has effective `outer_churn: suppress`, Level 1 bytes differ (`file-match?` is `false`), Level 2 `container_exact_sha256` matches (and Level 3 holds when evaluated), and `--no-suppress` is not active, `citena.drift` classifies the item with `:status :fresh`, `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, and `:failed false` (even when `drift.fail_on` includes `:ambient-update` and even under `--strict`).
- Closed Malli definitions in `src/citena/schema.clj` (exported purely via Nix `packages.<system>.schemas` into `drift-report.schema.json`) add `:outer-churn-suppressed` to `:citena/DriftReason`, optional `:outer_churn_suppressed` (`:boolean`) to `:citena/DriftItem`, and `:suppressed_outer_churn` (`[:int {:min 0}]`) to `:citena/DriftSummary`.
- `resources/citena/defaults.yaml` and `src/citena/defaults.clj` define `drift.show_suppressed: false` with zero code-embedded defaults, and `citena.api` (`:show-suppressed?`, `:no-suppress?`) and `citena.cli` (`--show-suppressed`, `--no-suppress` on `verify` and `drift`) expose explicit observability controls:
  - **Quiet default human output (`citena verify`, `citena drift`):** includes `(suppressed-outer=N)` on the summary line only when `N > 0`, and omits suppressed-outer citation lines from default `citena drift` item listings while still printing all actionable findings (`quote-drift`, `context-drift`, unexpected `ambient-update`, `:unanchored`, and `:rejected_alert`).
  - **Expanded human inspection (`--show-suppressed`):** displays suppressed-outer items tagged `[outer-churn-suppressed]` alongside actionable items without altering exit codes or statuses.
  - **Global audit override (`--no-suppress`):** disables `outer_churn: suppress` across the entire run so every Level 1 byte change evaluates through the raw 4-state truth table as `:ambient-update` (`:reason :ambient-edit`), allowing periodic audits and `drift.fail_on` checks over raw outer churn.
  - **Machine JSON output (`--format json`):** always emits `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, `:evaluated_to`, `:short_circuited`, truthful `:observed_hashes`, `summary.suppressed_outer_churn`, and `:stats` regardless of human verbosity flags, while preserving universal `citena.privacy` redaction.
- `spec/SPEC.md` and `spec/fixtures/` specify suppressed outer-churn classification, `drift.fail_on` interaction, `--show-suppressed`, `--no-suppress`, and deterministic JSON schema parity.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/drift-report.{valid,invalid}.yaml` against Nix-generated `drift-report.schema.json` covering `:outer-churn-suppressed`, `:outer_churn_suppressed`, and `summary.suppressed_outer_churn`.
- Unit and `test.check` property tests in `test/citena/drift_test.clj` verify:
  - On a mixed project with `drift.fail_on: [quote-drift, ambient-update]`, outer HTML churn on an `outer_churn: suppress` webpage classifies as `:fresh` (`:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, `:failed false`, `summary.suppressed_outer_churn == 1`), whereas outer edits on a static `outer_churn: report` file still classify as `:ambient-update` (`:failed true`).
  - Passing `:no-suppress? true` reclassifies the volatile webpage's outer churn as raw `:ambient-update` (`:reason :ambient-edit`, `summary.suppressed_outer_churn == 0`).
  - Any visible change inside the scoped container or quote on an `outer_churn: suppress` source still classifies strictly as `context-drift` or `quote-drift` (never suppressed).
- CLI tests in `test/citena/cli_test.clj` confirm default human output omits suppressed-outer lines while reporting `(suppressed-outer=N)`, `--show-suppressed` reveals them, `--no-suppress` restores raw `ambient-update` (and exit `1` when `ambient-update` is in `drift.fail_on`), and `--format json` always emits complete suppression and `:stats` metadata with `citena.privacy` redaction intact.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Settle `:status :fresh` + `:reason :outer-churn-suppressed` versus `:status :ambient-update` + `:suppressed true` in [`_1-decisions.md`](_1-decisions.md#suppressed-outer-churn-status-and-quiet-reporting) before extending `resources/citena/defaults.yaml`, `src/citena/defaults.clj`, and `:citena/DriftReason` / `:citena/DriftItem` / `:citena/DriftSummary` in `src/citena/schema.clj`.
2. Update `src/citena/drift.clj` to apply `outer_churn: suppress` strictly after Level 2 container verification passes (never suppressing `context-drift`, `quote-drift`, or raw runs with `:no-suppress? true`) and populate `summary.suppressed_outer_churn`.
3. Wire `:show-suppressed?` and `:no-suppress?` in `src/citena/api.clj` and update `human-verify`, `human-drift`, and subcommand specs (`--show-suppressed`, `--no-suppress`) in `src/citena/cli.clj`.
4. Update `test/fixtures/schemas/drift-report.{valid,invalid}.yaml`, add quiet-reporting and audit-override conformance fixtures (`case.yaml`) under `spec/fixtures/`, and document the observability contract in `spec/SPEC.md`.
