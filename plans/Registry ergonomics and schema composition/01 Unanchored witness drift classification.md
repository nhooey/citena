---
state: implemented
needs:
  - Clojure core engine/goal
touches:
  - src/citena/schema.clj
  - src/citena/drift.clj
  - src/citena/api.clj
  - src/citena/cli.clj
  - resources/citena/defaults.yaml
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/drift_test.clj
  - test/citena/cli_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Unanchored witness drift classification

## Observed state

`src/citena/drift.clj` classifies every citation whose `:source-store` returns `nil` as `:quote-drift` with `:reason :missing-file` and `:failed true`, even for non-local witness kinds (`web_doc`, `local_cli`, `experiment`, `bibliographic`) that carry no local file checkout or anchor hashes.
`citena verify --no-drift` / `--graph-only` bypasses citation drift globally for pure data registries, but mixed registries that drift-check anchored citations alongside unanchored `web_doc` / `local_cli` / `experiment` / `bibliographic` witnesses cannot run drift without false `quote-drift` / `missing-file` failures.
`src/citena/schema.clj` constrains `:citena/DriftStatus` to the 4 anchored states (`:fresh`, `:ambient-update`, `:context-drift`, `:quote-drift`), leaving no non-failing classification for unanchored witnesses in Nix-generated `drift-report.schema.json` (`packages.<system>.schemas`) or CLI summaries.

## Desired state

- Anchored citations (`git_span`, `local_file`, or any citation declaring local `span` + `hashes` with a mounted `--source` root) evaluate strictly through the 4-state hash truth table and fail as `quote-drift` / `missing-file` when their source file is absent.
- Unanchored non-local witnesses (`web_doc`, `local_cli`, `experiment`, `bibliographic` with no mounted local snapshot and no pinned local anchor hashes) classify with `:status :unanchored`, an explicit reason (`:no-local-snapshot` or `:unanchored-witness`), and `:failed false` by default.
- `DriftSummary`, Nix-generated `drift-report.schema.json` (`src/citena/schema.clj`, `packages.<system>.schemas`), and `citena drift` / `citena verify` human and JSON outputs report the `:unanchored` count alongside the 4 anchored counts.
- `citena verify --strict` and `citena drift --strict` exit `0` when all anchored citations are clean and only `:unanchored` witnesses remain, failing with exit `1` only when `:unanchored` is explicitly listed in `drift.fail_on`.
- `spec/SPEC.md` and `spec/fixtures/` define the exact anchored-versus-unanchored classification matrix and privacy redaction rules for unanchored items.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/drift-report.{valid,invalid}.yaml` against Nix-generated `drift-report.schema.json` covering `:unanchored` items and `summary.unanchored`.
- Unit and `test.check` property tests in `test/citena/drift_test.clj` confirm the 16-row anchored 4-state truth table is unchanged, missing `git_span` / `local_file` checkouts still fail as `quote-drift` / `missing-file`, and unanchored `web_doc` / `local_cli` / `experiment` / `bibliographic` citations classify as `:unanchored` with `:failed false` unless `drift.fail_on` includes `:unanchored`.
- CLI tests in `test/citena/cli_test.clj` verify exit code `0` under `--strict` for mixed anchored-plus-unanchored projects, and verify `citena.api/verify` populates `:failures` and exits `1` when `drift.fail_on` includes `unanchored`.
- `nix flake check` passes including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Settle the status representation and `--strict` default in [`_1-decisions.md`](_1-decisions.md#unanchored-witness-classification) before editing `:citena/DriftStatus`, `:citena/DriftReason`, and `:citena/DriftSummary` in `src/citena/schema.clj`.
2. Partition witness evaluation in `src/citena/drift.clj` before the `nil? raw-source` fallback so anchored citations keep the strict 4-state path while unanchored non-local witnesses take the explicit unanchored branch without touching `classification-table`.
3. Update `citena.api/verify` (`:failures` reporting for opted-in `:unanchored` failures), `citena.cli` human summaries and exit-code checks, and `test/fixtures/schemas/drift-report.{valid,invalid}.yaml` so `packages.<system>.schemas` and `checks.<system>.schemas` validate `drift-report.schema.json`.
4. Add anchored-versus-unanchored conformance fixtures (`case.yaml`) under `spec/fixtures/` and document the classification contract in `spec/SPEC.md`.
