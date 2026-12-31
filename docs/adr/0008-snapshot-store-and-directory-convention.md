# ADR 0008 — Standard `citena/` directory layout and first-class snapshot store

- **Status:** Accepted (updated: emitted artifacts standardized on YAML 1.2 — `provenance.yaml` and `drift-report.yaml` — and the unused synthesis lockfile was pruned).
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Visible `citena/` repository convention and pure-core shell loader

Repositories organize `citena` manifests and vendored local snapshots under a single visible `citena/` root (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`, `watch.yaml`, `watch.lock.yaml`, `ledger.yaml` / `ledgers/*.yaml`, `snapshots/`), configured via `project.default_dir: citena` and `project.snapshots_dir: snapshots` in `resources/citena/defaults.yaml`.
When `--project` is omitted on CLI commands, `citena.cli` auto-discovers `./citena/` (falling back to `.` only when manifests exist directly in the current working directory) while honoring explicit `--project DIR` overrides.

`citena.api/load-project` remains 100% pure in-memory; `citena.shell.fs/load-project-dir` provides the single-call thin-shell entry point returning `{:project ... :source-store ... :project-dir ...}` with `citena/snapshots/` auto-mounted so downstream Clojure callers drop custom `:source-store` walkers.

- **Rejected — hidden `.citena/` dotdir:** obscures human-authored manifests and vendored snapshot diffs from `rg`/`fd`/linters and PR reviewers.
- **Rejected — adding filesystem I/O directly to `citena.api/load-project`:** breaks pure in-memory property testing and deterministic core evaluation.

## 2. Single `SourceEntry.snapshot` descriptor and offline auto-mounting

Scattered per-witness `snapshot_sha256` fields were replaced outright by one closed optional `snapshot` map on `SourceEntry` (`path`, `sha256`, `mode: verbatim | excerpt`, optional `excerpt`, optional `upstream_sha256`), preserving [ADR 0003](0003-drift-semantics-volatility-policies-and-snapshots.md) §3 human-readable paths under `citena/snapshots/` (defaulting to `<source_id>/<rel_path>`).
`citena.shell.sources/open-snapshot-store` resolves snapshot paths strictly inside `citena/snapshots/` via `citena.shell.containment/walk-contained-segments` and `limits.max_file_bytes`, composed via `some-fn` with explicit `--source ID=PATH` mounts (explicit mounts take precedence).

- **Rejected — content-addressed `citena/snapshots/sha256/<digest>` blobs:** loses human-readable Git diffs and breaks `:watch` glob inventory tracking.
- **Rejected — keeping legacy `snapshot_sha256` alongside `SourceEntry.snapshot`:** creates conflicting sources of truth during the 0.x era.

## 3. Bounded `mode: excerpt` snapshots for secret-adjacent or large upstream files

`SourceEntry.snapshot` supports `mode: verbatim` (default) and `mode: excerpt` with deterministic mutually exclusive bounds — `excerpt: {lines: [start, end]}` (inclusive 1-based line range) or `excerpt: {container: ...}` (reusing `:citena/Container` and `citena.parser/extract-container-for`).
`snapshot.sha256` always hashes the exact stored excerpt bytes in `citena/snapshots/<path>` while optional `snapshot.upstream_sha256` records the full upstream digest at fetch time, allowing downstream repos to pin excerpts from large or secret-adjacent upstream files (for example upstream modules containing sample SSH host keys that trip `gitleaks`) without weakening secret scanning.

- **Rejected — verbatim-only snapshots plus `.gitleaksignore` allowlists:** weakens repository-wide secret hygiene and forces vendoring multi-megabyte upstream files for a single cited section.

## 4. Impure `citena snapshot fetch` and `refresh` trust boundary

`citena verify`, `citena drift`, `citena build`, and `citena snapshot check` stay 100% offline.
`citena snapshot fetch` and `citena snapshot refresh` join `citena snapshot capture` and `citena snapshot check`, delegating all external acquisition strictly to allowlisted `citena.shell.capture-cmd` plugins (never project manifests), slicing excerpts via `citena.snapshot/extract-excerpt`, gating refreshes through `citena.snapshot/check-snapshot` (skipping `identical` and `outer_churn_only` writes unless `--force` is passed), and writing atomically into `citena/snapshots/`.
