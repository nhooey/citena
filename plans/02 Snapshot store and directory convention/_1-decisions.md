# Decisions — Snapshot store and directory convention

## Reuse and dependency verification

Every sub-capability reuses existing pinned libraries and the cleaned internal `citena` seams from [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md) with zero new Maven or Nix dependencies.

| Sub-capability | Tier | Pinned library / tool | Verified public API entry point |
| --- | --- | --- | --- |
| Directory discovery, path relativization, atomic writes | 1 / 3 | `babashka/fs` `0.5.35` (pinned in `deps.edn`) | `babashka.fs/exists?`, `babashka.fs/directory?`, `babashka.fs/real-path`, `babashka.fs/create-dirs` |
| Strict path and symlink containment | 2 | `citena.shell.containment` | `citena.shell.containment/walk-contained-segments`, `citena.shell.containment/read-bounded-bytes` |
| Unified `.yaml` manifest loading and atomic writes | 2 | `citena.shell.fs` | `citena.shell.fs/read-project-dir`, `citena.shell.fs/write-bytes-atomically!` |
| Offline 1-arg `:source-store` resolution and SHA-256 hashing | 2 | `citena.shell.sources`, `citena.hash` | `citena.shell.sources/resolve-contained-path`, `citena.hash/sha256-bytes` |
| Schema definition and offline Draft 2020-12 export | 3 | `metosin/malli` (pinned in `deps.edn`) | `citena.schema` facade + `malli.core/schema`, `malli.json-schema/transform` |
| Structural container extraction for excerpts | 2 | `citena.parser` (`ContentParser` seam) | `citena.parser/extract-container` |
| Volatility-gated snapshot refresh checks | 2 | `citena.snapshot` | `citena.snapshot/check-snapshot` |
| Allowlisted out-of-band capture execution | 2 | `citena.shell.capture-cmd` | `citena.shell.capture-cmd/run-capture-cmd` |
| CLI subcommand dispatch and pure formatting | 2 / 3 | `babashka/cli`, `citena.cli.format` | `babashka.cli/dispatch`, `citena.cli.format/*` |

## Visible `citena/` vs. hidden `.citena/`

- **Decision:** Use a visible `citena/` directory at repository root (`citena/citena.yaml`, `citena/sources.yaml`, `citena/citations.yaml`, `citena/document.yaml`, `citena/ledger.yaml`, `citena/watch.yaml`, `citena/synth.lock.json`, `citena/snapshots/`), with `--project DIR` overriding the root whenever a repository needs a custom location.
- **Drivers:** Citena manifests and vendored snapshots are human-authored, code-reviewed repository artifacts on par with `docs/`, `spec/`, and `plans/`, not ephemeral tool caches.
  Visible directories appear in default `rg`, `fd`, `treefmt`, GitHub file trees, and editor sidebars, making ownership immediately obvious without hiding vendored snapshots from reviewers.

### Alternatives Considered

- **Hidden `.citena/` dotdir:** Rejected as the default because dotdirs signal machine-managed caches or editor state, are skipped by default by `rg`/`fd`/linters, and obscure vendored snapshot diffs during PR review.
- **Unscoped top-level `catalog/` or repo root files:** Rejected because `catalog/` does not identify `citena` ownership and scattering `sources.yaml`/`citations.yaml`/`snapshots/` at repo root clutters multi-tool repositories.

## Single `SourceEntry.snapshot` replacing scattered `snapshot_sha256`

- **Decision:** Attach the closed `snapshot` map (`path`, `sha256`, `mode`, `excerpt`, `upstream_sha256`) directly on `SourceEntry` and delete scattered `snapshot_sha256` fields from all seven witness schemas (`GitFileWitness`, `GithubIssueWitness`, `GithubPrWitness`, `GithubPrCommentWitness`, `CiRunWitness`, `ExperimentWitness`, `WebDocWitness`, `LocalCliWitness`).
- **Drivers:** Builds directly on [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md)'s separation of upstream provenance (`Witness`) from local anchoring and storage (`SourceEntry`).
  Removes eight duplicated witness fields, eliminates dual-field precedence between `witness.snapshot_sha256` and `snapshot.sha256`, and lets `citena/snapshots/<source-id>/<rel-path>` map 1:1 with `sources.<source-id>` (especially since `witness_id` defaults to `source_id`).

### Alternatives Considered

- **Keep `snapshot_sha256` on individual witness schemas alongside `SourceEntry.snapshot`:** Rejected because keeping two places to declare the same digest creates conflicting sources of truth and unnecessary backwards-compat branching during the 0.x unstable era.
- **Content-addressed `citena/snapshots/sha256/<digest>`:** Rejected per [ADR 0003](../../docs/adr/0003-drift-semantics-volatility-policies-and-snapshots.md) §3 because filenames lose provenance context in diffs, rename on every upstream edit, and break `:watch` glob inventory tracking.

## Pure `citena.api/load-project` vs. shell directory loader

- **Decision:** Keep `citena.api/load-project` strictly pure in-memory (zero filesystem, clock, or network I/O) and expose a first-class directory loader in `citena.shell.fs` (`load-project-dir`) returning `{:project loaded-project :source-store composed-source-store :project-dir canonical-dir}` over the 1-arg `:source-store` contract from [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md).
- **Drivers:** Preserves Citena's pure-core / thin-shell invariant while letting Clojure library consumers load a `citena/` tree and run `citena.api/verify` in two calls with zero custom `:source-store` walkers or `work-id -> subdir` lookup tables.

### Alternatives Considered

- **Adding filesystem I/O directly to `citena.api/load-project`:** Rejected because it violates the pure-core invariant and breaks in-memory property tests and deterministic evaluation.

## Verbatim vs. bounded excerpt snapshots

- **Decision:** Support `snapshot.mode: verbatim` (default) and `snapshot.mode: excerpt` with deterministic bounds (`excerpt: {lines: [start, end]}` or `excerpt: {container: ...}` reusing `:citena/Container` and `citena.parser/extract-container`), where `snapshot.sha256` always hashes the exact bytes stored in `citena/snapshots/<path>` and optional `snapshot.upstream_sha256` records the full upstream document digest observed at fetch time.
- **Drivers:** Real upstream files (for example large NixOS/nix-darwin modules containing sample SSH host keys) can trip secret scanners such as `gitleaks` or bloat repositories if stored verbatim.
  Storing a deterministically extracted, hash-pinned bounded excerpt keeps offline verification 100% reproducible and auditable without weakening secret-scanning hooks.

### Alternatives Considered

- **Verbatim-only snapshots plus `.gitleaksignore` allowlists:** Rejected because allowlisting vendored upstream files weakens repo-wide secret hygiene and still forces storing multi-megabyte upstream files for a single cited section.
- **Unstructured hand-edited Markdown excerpts:** Rejected because manual excerpts cannot be mechanically reproduced or refreshed by `citena snapshot refresh`.

## Impure `citena snapshot fetch` / `refresh` trust boundary

- **Decision:** Keep `citena verify`, `citena drift`, `citena build`, and `citena snapshot check` 100% offline; add `citena snapshot fetch` and `citena snapshot refresh` alongside `citena snapshot capture` (moved under `snapshot` in `01`) as explicitly impure CLI subcommands delegating all external acquisition strictly to allowlisted `citena.shell.capture-cmd` plugins (configured via Nix wrappers, `--capture-cmd`, or `$XDG_CONFIG_HOME/citena/config.yaml`, never project manifests).
- **Drivers:** Preserves offline Nix sandbox determinism and prevents untrusted repositories from executing arbitrary commands during `fetch` or `refresh`, while unifying capture, fetch, refresh, and offline check under one `citena snapshot` command family.

### Alternatives Considered

- **Embedding an HTTP client directly into `citena.snapshot`:** Rejected because authenticated GitHub APIs, Git checkouts, and private docs require host credentials and provider-specific fetchers already modeled cleanly by `citena.shell.capture-cmd`.
