---
state: implemented
needs:
  - 01 Architecture and contract cleanup/goal
touches:
  - resources/citena/defaults.yaml
  - src/citena/shell/fs.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - test/citena/cli_test.clj
observed-commit: 313106b
---

# Standard citena directory convention

## Observed state

After the single-pipeline `.yaml` manifest cleanup, `citena.cli` and `citena.shell.fs` still default to `--project .` with no standard `citena/` project directory convention, causing downstream repositories to invent ambiguous top-level folders such as `catalog/`.

## Desired state

- `resources/citena/defaults.yaml` defines `project.default_dir: citena` and `project.snapshots_dir: snapshots`.
- When `--project` is omitted on CLI commands (`verify`, `drift`, `build`, `compose`, `pairs`, `provenance`, `pin`, `snapshot`, `synth`, `route`), `citena.cli` resolves `./citena/` automatically when that directory exists and falls back to `.` only when `.yaml` manifests exist directly in the current working directory.
- `citena.shell.fs` exposes a single-call `load-project-dir` helper returning `{:project loaded-project :source-store source-store :project-dir canonical-dir}` on top of the unified `:raw-files` pipeline without adding I/O to pure `citena.api/load-project`.
- `spec/SPEC.md` documents the canonical `citena/` tree (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`, `watch.yaml`, `ledger.yaml` / `ledgers/*.yaml`, `synth.lock.json`, `snapshots/`).

### Check

- Unit tests in `test/citena/cli_test.clj` confirm omitted `--project` auto-discovers `./citena/`, honors explicit `--project DIR` overrides, and reports a structured error when neither contains manifests.
- Library test confirms a Clojure caller loads a `citena/` directory via `citena.shell.fs/load-project-dir` and verifies it via `citena.api/verify` in two calls with zero custom path mapping.
- `nix flake check` passes all offline checks.

## Transition

1. Add `project.default_dir: citena` and `project.snapshots_dir: snapshots` to `resources/citena/defaults.yaml` and `citena.defaults` validation.
2. Add root-discovery and `load-project-dir` helpers in `src/citena/shell/fs.clj` over the unified `:raw-files` pipeline.
3. Wire default `./citena/` auto-discovery into `src/citena/cli.clj` and document the layout in `spec/SPEC.md`.
4. Add unit and CLI regression tests in `test/citena/cli_test.clj`.
