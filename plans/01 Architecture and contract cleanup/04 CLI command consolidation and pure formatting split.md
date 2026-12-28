---
state: implemented
needs:
  - single-pipeline-project-loading-and-source-store
touches:
  - src/citena/cli.clj
  - src/citena/cli/format.clj
  - src/citena/shell/capture_cmd.clj
  - resources/META-INF/native-image/reachability-metadata.json
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/cli_test.clj
  - test/citena/conformance_test.clj
observed-commit: 313106b
---

# CLI command consolidation and pure formatting split

## Observed state

`src/citena/cli.clj` (`1,693` LOC) mixes ~700 LOC of pure human/JSON rendering with CLI dispatch and I/O, carries redundant flag `--no-drift` alongside `--graph-only`, uses `--out-dir` on `capture` while every other command uses `--out`, duplicates `--project`/`--config`/`--user-config` specs inline, and places `capture` at top level separate from `citena snapshot`.

## Desired state

- `citena snapshot` owns both `citena snapshot check` and `citena snapshot capture` (removing top-level `citena capture`), preparing a cohesive command family for `fetch` and `refresh` in [02 Snapshot store and directory convention](../02%20Snapshot%20store%20and%20directory%20convention/_0-overview.md).
- Every output-directory option uses `--out` (deleting `--out-dir`), `--graph-only` is the sole graph-only flag (deleting `--no-drift`), and shared project/config/privacy option maps are composed once rather than repeated inline.
- Pure human, table, YAML, and JSON rendering functions live in `src/citena/cli/format.clj` with zero filesystem or process I/O, leaving `src/citena/cli.clj` as a thin option-parsing, dispatch, and exit-code shell.

### Check

- `test/citena/cli_test.clj` and `test/citena/conformance_test.clj` pass with `citena snapshot capture --out` and reject removed `--no-drift` and `--out-dir` flags cleanly with exit code `2`.
- Pure formatting unit tests exercise `citena.cli.format` directly without CLI dispatch.
- `reachability-metadata.json` is refreshed via `gen-graal-config` and `checks.<system>.conformance-graal` passes.

## Transition

1. Extract pure `human-*`, `format-*`, and error-rendering functions from `src/citena/cli.clj` into `src/citena/cli/format.clj`.
2. Move `capture` under `["snapshot" "capture"]`, rename `:out-dir` to `:out`, delete `:no-drift`, and factor shared project/config flag specs in `src/citena/cli.clj`.
3. Update `spec/SPEC.md`, `spec/fixtures/`, `test/citena/cli_test.clj`, and `test/citena/conformance_test.clj`.
4. Run `gen-graal-config` if needed and verify all conformance checks via `nix flake check`.
