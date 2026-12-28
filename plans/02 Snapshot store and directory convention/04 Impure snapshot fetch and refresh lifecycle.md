---
state: implemented
needs:
  - bounded-excerpt-extraction-and-verification
touches:
  - src/citena/shell/capture_cmd.clj
  - src/citena/shell/fs.clj
  - src/citena/cli.clj
  - src/citena/cli/format.clj
  - resources/META-INF/native-image/reachability-metadata.json
  - spec/SPEC.md
  - test/citena/cli_test.clj
observed-commit: 313106b
---

# Impure snapshot fetch and refresh lifecycle

## Observed state

After consolidating `citena snapshot capture` beside `citena snapshot check`, downstream repositories still script fetching, excerpt slicing, volatility gating, and writing into `citena/snapshots/` manually.

## Desired state

- `citena snapshot fetch` acquires a remote artifact for a declared source strictly via an allowlisted `citena.shell.capture-cmd` plugin (configured via Nix wrapper, `--capture-cmd`, or `$XDG_CONFIG_HOME/citena/config.yaml`), applies any declared `snapshot.excerpt` spec, writes the resulting bytes atomically into `citena/snapshots/<path>` via `citena.shell.fs`, and emits updated `snapshot.sha256` / `upstream_sha256` metadata via `citena.cli.format`.
- `citena snapshot refresh` re-fetches one or all snapshot-backed sources via allowlisted capture plugins, slices excerpts when configured, evaluates each candidate through `citena.snapshot/check-snapshot`, skips disk writes when the verdict is `identical` or `outer_churn_only` (unless `--force` is passed), and writes atomically when `kernel_changed`.
- Neither `fetch` nor `refresh` mutates manifests silently unless an explicit `--write` mode is chosen (defaulting to writing snapshot payloads plus printing a deterministic report of changed digests).
- `citena verify`, `citena drift`, and `citena build` remain strictly offline with zero network calls or capture-plugin execution.

### Check

- Integration tests in `test/citena/cli_test.clj` run `citena snapshot fetch` and `citena snapshot refresh` against a deterministic local mock capture plugin (both `verbatim` and `excerpt` modes), confirming atomic writes inside `citena/snapshots/`, `outer_churn_only` skip behavior, and rejection of unallowlisted or path-escaping targets.
- `checks.<system>.conformance-graal` passes after refreshing `resources/META-INF/native-image/reachability-metadata.json` via `gen-graal-config`.

## Transition

1. Add `fetch` and `refresh` handlers under `citena snapshot` in `src/citena/cli.clj` (alongside `capture` and `check`), delegating external acquisition exclusively to `citena.shell.capture-cmd` and human/JSON rendering to `citena.cli.format`.
2. Pipe captured bytes through `citena.snapshot/extract-excerpt` and `citena.snapshot/check-snapshot` before atomic writes into `citena/snapshots/` via `citena.shell.fs`.
3. Add end-to-end mock-plugin CLI tests in `test/citena/cli_test.clj` and document the impure-fetch vs. pure-verify workflow in `spec/SPEC.md`.
4. Refresh `reachability-metadata.json` via `gen-graal-config` and verify `nix flake check`.
