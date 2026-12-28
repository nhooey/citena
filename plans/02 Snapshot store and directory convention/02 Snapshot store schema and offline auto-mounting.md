---
state: implemented
needs:
  - standard-citena-directory-convention
touches:
  - src/citena/schema.clj
  - src/citena/graph.clj
  - src/citena/drift.clj
  - src/citena/shell/sources.clj
  - src/citena/shell/fs.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/schema_test.clj
  - test/citena/conformance_test.clj
observed-commit: 313106b
---

# Snapshot store schema and offline auto-mounting

## Observed state

Vendored snapshots still require explicit `--source <id>=<dir>` mounts or custom `:source-store` directory walkers, and `snapshot_sha256` is duplicated across seven separate witness schemas rather than modeled once as local snapshot storage.

## Desired state

- `src/citena/schema.clj` (and Nix-generated `packages.<system>.schemas`) replaces per-witness `snapshot_sha256` fields with one closed optional `snapshot` map on `SourceEntry`:
  - `path`: relative path inside `citena/snapshots/` (defaulting to `<source_id>/<rel_path>` when omitted for snapshot-backed sources).
  - `sha256`: expected lowercase 64-hex SHA-256 digest of the stored snapshot file.
  - `mode`: `verbatim` (default) or `excerpt`.
  - `upstream_sha256`: optional full upstream digest recorded at fetch time when `mode: excerpt` is used.
- `citena.shell.sources` builds an auto-mounted 1-arg `:source-store` function rooted at `<project-dir>/snapshots` that resolves any source declaring `snapshot` strictly inside `citena/snapshots/` via `citena.shell.containment/walk-contained-segments` and `limits.max_file_bytes`, composed via `some-fn` with explicit `--source ID=PATH` mounts (explicit mounts take precedence).
- `citena verify`, `citena drift`, and `citena build` verify local snapshots offline with zero `--source` flags and zero per-repo Clojure glue.

### Check

- `checks.<system>.schemas` validates positive and negative YAML 1.2 fixtures for `SourceEntry.snapshot` (including traversal and bad-digest rejections) and confirms zero `snapshot_sha256` keys remain on witness schemas.
- Containment tests confirm `snapshot.path` rejects `..` traversal, absolute paths, and escaping symlinks outside `citena/snapshots/`.
- Conformance fixture under `spec/fixtures/` verifies an offline `citena/` project with `citena/snapshots/` using only `citena verify` with zero `--project` or `--source` flags.

## Transition

1. Replace per-witness `snapshot_sha256` fields with closed `SourceEntry.snapshot` in `src/citena/schema.clj`, updating `citena.graph`, `citena.drift`, `citena.snapshot`, and `spec/fixtures/`.
2. Add the auto-mounted 1-arg snapshot `:source-store` builder in `src/citena/shell/sources.clj` composed cleanly with explicit `--source` mounts.
3. Wire automatic snapshot-store mounting into `citena.shell.fs/load-project-dir` and `src/citena/cli.clj`.
4. Add offline fixture tests in `test/citena/conformance_test.clj` and `test/citena/schema_test.clj`.
