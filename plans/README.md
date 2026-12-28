# Project plans

This directory holds version-controlled declarative plan graphs under `plans/<plan>/`.
Each plan organizes work by domain rather than by task kind, keeping observed reality, timeless desired invariants, and concrete transition steps inside each node.

## Active plans

| Plan | Kind | Essence |
| --- | --- | --- |
| [01 Architecture and contract cleanup](01%20Architecture%20and%20contract%20cleanup/_0-overview.md) | Refactor / contract cleanup | Zero-backwards-compatibility simplification of schemas, witness kinds, `snake_case` naming, unified `ContentParser` seam, YAML-only single-pipeline loading, reflection-free `:source-store`, consolidated `citena snapshot` CLI, and deep-module splits of oversized namespaces. |
| [02 Snapshot store and directory convention](02%20Snapshot%20store%20and%20directory%20convention/_0-overview.md) | API / schema / CLI ergonomics | Standardize a visible `citena/` repository layout and first-class local `citena/snapshots/` store with verbatim and bounded-excerpt offline verification plus impure `citena snapshot fetch` and `refresh` commands. |

All Phase 1 plans (`Clojure core engine`, `Registry ergonomics and schema composition`, `Adaptive drift checks and volatility policies`, `Extensible providers, parsers, and policy seams`, and `Runtime packaging and benchmarking`) are closed and preserved in `git log`, and `Native Rust port` was closed and deferred in [ADR 0006](../docs/adr/0006-defer-native-rust-port.md).
The normative specification lives in [`spec/SPEC.md`](../spec/SPEC.md), and settled architectural rationale lives in [`docs/adr/`](../docs/adr/README.md).

## Boundaries & cross-plan order

- **01 Architecture and contract cleanup → 02 Snapshot store and directory convention:** `01` executes first to remove legacy witness kinds, mixed casing, dual parser/loader paths, Java reflection in `:source-store`, and top-level `citena capture` before `02` builds the `citena/` layout, `SourceEntry.snapshot` descriptor, bounded excerpts, and `citena snapshot fetch`/`refresh` on top of the clean contract.
- **Downstream consumers (`agent-skills-citena`, `agent-harness-specs`):** wait until both `01` and `02` land so consumers migrate once onto the cleaned contract and `citena/` snapshot store.

## Cross-repository boundaries

`citena` owns the domain-agnostic anchoring, verification, provenance, and composition engine:

- **Core engine, canonical schemas, and conformance (`citena`):** single authoritative owner and exporter of the canonical offline Draft 2020-12 JSON Schemas (`citations.schema.json`, `sources.schema.json`, `ledger.schema.json`, `watch.schema.json`, plus IR, drift-report, `synth.lock.json`, and `provenance.json` schemas) generated purely in Nix from `src/citena/schema.clj` and published as `packages.<system>.schemas`, alongside strictly structural UTF-8 nested-envelope and whole-file anchoring, 4-state drift detection, dispositions and dual-audience reasons, hybrid-determinism composition IR, locked synthesis (`synth.lock.json`), multi-output emitters, and language-agnostic conformance fixtures.
- **Skill composition and linter compilation (`agent-skills-citena`):** skill frontmatter, model-tier profiles (`frontier`, `small`, `legacy`), declarative linter-fragment emission, ablation-ledger staleness checks, and Nix hooks consuming `citena` directly via `deps.edn`, `citena.api` extension seams, and `packages.<system>.schemas` rather than maintaining parallel hand-written schemas.
- **Declarative harness specifications (`agent-harness-specs`):** harness-agnostic taxonomies, per-harness YAML leaves, claim-level citations (`git_span`, `web_doc`, `local_cli`, `experiment`), and experiment observation ledgers validating directly against `citena`'s canonical `packages.<system>.schemas` flake artifact (`citations.schema.json`, `sources.schema.json`, `ledger.schema.json`) rather than maintaining parallel hand-written copies.

## CLI commands

```bash
plans [-C <dir>] check  [plan] [--plans <dir>] [--json] [--stale]          # validate schema, links, lifecycle, order, cycles, and staleness
plans [-C <dir>] ready  [plan] [--plans <dir>] [--json]                    # group unblocked transitions into parallel waves
plans [-C <dir>] status [plan] [--open] [--stale] [--plans <dir>] [--json] # render portfolio totals and domain rollups
plans [-C <dir>] graph  [plan] [--plans <dir>] [--format mermaid|dot]      # export the cross-plan dependency DAG
```
