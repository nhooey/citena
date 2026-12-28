---
state: implemented
needs:
  - 01 Architecture and contract cleanup/goal
  - standard-citena-directory-convention
  - snapshot-store-schema-and-offline-auto-mounting
  - bounded-excerpt-extraction-and-verification
  - impure-snapshot-fetch-and-refresh-lifecycle
---

# Snapshot store and directory convention

Standardize a single recognizable `citena/` repository layout and first-class local `citena/snapshots/` store on top of [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md) so downstream repositories drop ad-hoc manifest folders and hand-rolled `:source-store` walkers.
Offline `nix flake check` verification auto-mounts and hash-checks both verbatim blobs and bounded excerpts from `citena/snapshots/`, while impure fetching and refreshing live alongside `capture` and `check` under the unified `citena snapshot` command group.

| Before | After |
| --- | --- |
| Downstream repos invent ad-hoc folders (`catalog/`, `docs/`, `.`) and pass explicit `--project` + `--source` paths everywhere | Standard visible `citena/` root holds all `.yaml` manifests (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`, `ledger.yaml`, `watch.yaml`), `synth.lock.json`, and `citena/snapshots/` with automatic discovery |
| Downstream Clojure callers hand-roll `work-id -> subdir` tables and custom `:source-store` walkers, and `snapshot_sha256` is scattered across seven witness schemas | One `snapshot` descriptor on `SourceEntry` replaces scattered `snapshot_sha256` witness fields, and `citena.shell.fs` auto-mounts `citena/snapshots/` via the single 1-arg `:source-store` contract with zero per-repo glue |
| Large or secret-adjacent upstream files (for example sample SSH host keys that trip `gitleaks`) force manual ad-hoc Markdown excerpts outside `citena` | First-class `mode: verbatim` and `mode: excerpt` (bounded line range or structural selector) snapshots remain hash-pinned and verifiable offline |
| External scripts glue `citena snapshot capture` and `citena snapshot check` manually | `citena snapshot fetch` and `citena snapshot refresh` orchestrate allowlisted capture plugins, excerpt extraction, volatility gating (`identical` / `outer_churn_only` / `kernel_changed`), and atomic writes into `citena/snapshots/` |

**Scope:** API, schema, and CLI ergonomics (sequenced after [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md)) · Targets `citena` (`src/citena/`, `resources/citena/defaults.yaml`, `spec/SPEC.md`, `spec/fixtures/`, `test/`) · Appetite: zero new Maven or Nix dependencies, preserving strictly pure `citena.api` and offline `verify`/`drift`/`build`.

## Desired state

- Every `citena` CLI command and Clojure shell loader discovers `./citena/` automatically when `--project` is omitted, while continuing to honor explicit `--project DIR` overrides.
- `citena.shell.fs` provides a single-call project + snapshot-store loader over the unified `.yaml`-only pipeline from [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md), auto-mounting `citena/snapshots/` via the 1-arg `:source-store` contract with strict `babashka.fs/real-path` containment and `limits.max_file_bytes`.
- `src/citena/schema.clj` (and `packages.<system>.schemas`) replaces scattered per-witness `snapshot_sha256` fields with one closed `snapshot` descriptor on `SourceEntry` (`path`, `sha256`, `mode: verbatim | excerpt`, optional `excerpt` bounds, optional `upstream_sha256`), keeping `Witness` purely about upstream provenance.
- `citena.snapshot` and `citena.drift` verify both verbatim blobs and bounded excerpts purely offline with zero network I/O.
- `citena snapshot fetch` and `citena snapshot refresh` join `citena snapshot capture` and `citena snapshot check`, executing strictly through allowlisted `citena.shell.capture-cmd` plugins, slicing excerpts deterministically, gating refreshes through `citena.snapshot/check-snapshot`, and writing atomically into `citena/snapshots/`.

### Check

- `nix flake check` passes all Kaocha unit tests, offline Draft 2020-12 schema checks, and multi-runtime CLI conformance checks (`citena-jvm`, `citena-leyden`, `citena-graal`).
- End-to-end fixture tests verify that a project rooted at `citena/` with `citena/snapshots/` verifies cleanly via `citena verify` with zero `--project` or `--source` flags and zero custom Clojure `:source-store` glue.
- Excerpt fixture tests confirm a secret-adjacent upstream file is deterministically sliced into a bounded excerpt whose `snapshot.sha256` verifies offline while excluding the sensitive region.

## Scope boundaries

### Non-Goals

- **Schema cleanup, witness unification, `snake_case` normalization, reflection-free `:source-store`, and `citena capture` → `citena snapshot capture` consolidation:** owned by prerequisite [01 Architecture and contract cleanup](../01%20Architecture%20and%20contract%20cleanup/_0-overview.md).
- **Ambient network fetching inside `verify`, `drift`, `build`, or `citena.api/load-project`:** core verification and `citena.api` remain 100% pure and offline for Nix sandbox reproducibility.
- **Opaque content-addressed blob stores (`sha256/<digest>`):** rejected in [ADR 0003](../../docs/adr/0003-drift-semantics-volatility-policies-and-snapshots.md) to preserve human-readable Git diffs and `:watch` glob inventory tracking.
- **Secret-scanner reimplementation inside `citena`:** excerpt bounds let maintainers exclude known secret-adjacent lines cleanly; scanning itself remains owned by `gitleaks` and pre-commit hooks.

### Rabbit Holes

> [!WARNING]
> Do not add filesystem or network I/O to `citena.api/load-project`; keep `citena.api` pure in-memory and put directory discovery plus snapshot-store mounting in `citena.shell.fs` and `citena.shell.sources`.
> Do not keep legacy `snapshot_sha256` fields on witness schemas alongside `SourceEntry.snapshot`; replace them cleanly in one break while `citena` is in 0.x.
> Do not allow `snapshot.path` to escape `citena/snapshots/` via `..` segments or symlinks, and do not add untrusted fetch commands to project manifests (reuse allowlisted `citena.shell.capture-cmd` plugins only).

## Architecture and domains

```mermaid
flowchart LR
  Pre["01 Architecture and contract cleanup"]

  subgraph Repo["Repository citena/ tree"]
    Manifests["citena.yaml · sources.yaml · citations.yaml · document.yaml · ledger.yaml · watch.yaml · synth.lock.json"]
    Snaps["citena/snapshots/<source-id>/<rel-path>"]
  end

  subgraph Impure["Impure CLI (citena snapshot)"]
    Fetch["snapshot fetch / refresh / capture"]
    Capture["citena.shell.capture-cmd (allowlisted plugins)"]
    Excerpt["Pure excerpt slicer (verbatim | lines | container)"]
    Gate["citena.snapshot/check-snapshot"]
  end

  subgraph Offline["Pure offline verification (nix flake check)"]
    Loader["citena.shell.fs/load-project-dir"]
    Core["citena.api/load-project + verify + drift"]
  end

  Pre -.->|"prerequisite"| Loader
  Fetch --> Capture --> Excerpt --> Gate -->|"atomic write"| Snaps
  Manifests --> Loader
  Snaps -->|"auto-mounted 1-arg :source-store"| Loader
  Loader --> Core
```

| Deliverable | Owns | Leaf |
| --- | --- | --- |
| Standard directory convention | Default `citena/` root discovery, `citena/snapshots/` layout, single-call shell loader over the unified `.yaml` pipeline | [01 Standard citena directory convention](01%20Standard%20citena%20directory%20convention.md) |
| Snapshot store schema and auto-mounting | `SourceEntry.snapshot` replacing scattered `snapshot_sha256`, `citena/snapshots/` containment, automatic 1-arg `:source-store` composition | [02 Snapshot store schema and offline auto-mounting](02%20Snapshot%20store%20schema%20and%20offline%20auto-mounting.md) |
| Bounded excerpt extraction and verification | Pure `mode: excerpt` slicing (`lines` / structural `container`), `snapshot.sha256` + `upstream_sha256` verification | [03 Bounded excerpt extraction and verification](03%20Bounded%20excerpt%20extraction%20and%20verification.md) |
| Impure snapshot fetch and refresh lifecycle | `citena snapshot fetch` and `citena snapshot refresh` alongside `capture` and `check` via allowlisted plugins and volatility gating | [04 Impure snapshot fetch and refresh lifecycle](04%20Impure%20snapshot%20fetch%20and%20refresh%20lifecycle.md) |

- **Design decisions, alternatives, and reuse verification:** [`_1-decisions.md`](_1-decisions.md)
