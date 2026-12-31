# Project plans

This directory holds version-controlled declarative plan graphs under `plans/<plan>/`.
Each plan organizes work by domain rather than by task kind, keeping observed reality, timeless desired invariants, and concrete transition steps inside each node.

## Active plans

No active plans.

All completed plans (`Clojure core engine`, `Registry ergonomics and schema composition`, `Adaptive drift checks and volatility policies`, `Extensible providers, parsers, and policy seams`, `Runtime packaging and benchmarking`, `Architecture and contract cleanup`, `Snapshot store and directory convention`, and `Upstream tracking and watch extensions`) are closed and preserved in `git log` and [`docs/adr/`](../docs/adr/README.md), and `Native Rust port` was closed and deferred in [ADR 0006](../docs/adr/0006-defer-native-rust-port.md).
The normative specification lives in [`spec/SPEC.md`](../spec/SPEC.md), and settled architectural rationale lives in [`docs/adr/`](../docs/adr/README.md).

## Cross-repository boundaries

`citena` owns the domain-agnostic anchoring, verification, provenance, and composition engine:

- **Core engine, canonical schemas, and conformance (`citena`):** single authoritative owner and exporter of the 15 canonical offline Draft 2020-12 JSON Schemas (`citations.schema.json`, `config.schema.json`, `defs.schema.json`, `drift-report.schema.json`, `ir.schema.json`, `ledger.schema.json`, `policy.schema.json`, `provenance.schema.json`, `routes.schema.json`, `snapshot-check.schema.json`, `sources.schema.json`, `thread-snapshot.schema.json`, `verify-report.schema.json`, `watch.schema.json`, `watch-lock.schema.json`) generated purely in Nix from `src/citena/schema.clj` and published as `packages.<system>.schemas`, alongside strictly structural UTF-8 nested-envelope and whole-file anchoring, 4-state drift detection, dispositions and dual-audience reasons, deterministic composition IR, YAML 1.2 emitted reports (`provenance.yaml`, `drift-report.yaml`), multi-output emitters, and language-agnostic conformance fixtures.
- **Skill composition and linter compilation (`agent-skills-citena`):** skill frontmatter, model-tier profiles (`frontier`, `small`, `legacy`), declarative linter-fragment emission, ablation-ledger staleness checks, and Nix hooks consuming `citena` directly via `deps.edn`, `citena.api` extension seams, and `packages.<system>.schemas` rather than maintaining parallel hand-written schemas.
- **Declarative harness specifications (`agent-harness-specs`):** harness-agnostic taxonomies, per-harness YAML leaves, claim-level citations (`git_span`, `web_doc`, `local_cli`, `experiment`), and experiment observation ledgers validating directly against `citena`'s canonical `packages.<system>.schemas` flake artifact (`citations.schema.json`, `sources.schema.json`, `ledger.schema.json`) rather than maintaining parallel hand-written copies.

## CLI commands

```bash
plans [-C <dir>] check  [plan] [--plans <dir>] [--json] [--stale]          # validate schema, links, lifecycle, order, cycles, and staleness
plans [-C <dir>] ready  [plan] [--plans <dir>] [--json]                    # group unblocked transitions into parallel waves
plans [-C <dir>] status [plan] [--open] [--stale] [--plans <dir>] [--json] # render portfolio totals and domain rollups
plans [-C <dir>] graph  [plan] [--plans <dir>] [--format mermaid|dot]      # export the cross-plan dependency DAG
```
