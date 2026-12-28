# Project plans

This directory holds version-controlled declarative plan graphs under `plans/<plan>/`.
Each plan organizes work by domain rather than by task kind, keeping observed reality, timeless desired invariants, and concrete transition steps inside each node.

## Active plans

| Plan | Ownership boundary |
| --- | --- |
| [Native Rust port](Native%20Rust%20port/_0-overview.md) | Recorded ideal-state compromise replacing the Clojure runtime with a `<10 ms` zero-JRE Rust library and CLI passing the exact same `spec/fixtures/` conformance suite, plus Phase 2 `tree-sitter` code-form anchoring. |

Closed Phase 1 plans (`Clojure core engine`, `Registry ergonomics and schema composition`, `Adaptive drift checks and volatility policies`, `Extensible providers, parsers, and policy seams`, and `Runtime packaging and benchmarking`) are preserved in `git log`, with their normative specification in [`spec/SPEC.md`](../spec/SPEC.md) and settled rationale promoted to [`docs/adr/`](../docs/adr/README.md).

## Portfolio dependency map

The sole remaining open plan builds independently off the implemented Phase 1 Clojure core engine, registry ergonomics, adaptive drift, extensible seams, and runtime packaging/benchmarking foundation:

```mermaid
flowchart LR
  rust["Native Rust port (native binary, FFI, tree-sitter)"]
```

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
