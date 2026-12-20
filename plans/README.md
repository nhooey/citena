# Project plans

This directory holds version-controlled declarative plan graphs under `plans/<plan>/`.
Each plan organizes work by domain rather than by task kind, keeping observed reality, timeless desired invariants, and concrete transition steps inside each node.

## Active plans

| Plan | Ownership boundary |
| --- | --- |
| [Clojure core engine](Clojure%20core%20engine/_0-overview.md) | Domain-agnostic Clojure (JVM) core library (`io.github.nhooey/citena`), offline CLI (`citena`), authoritative offline Draft 2020-12 JSON Schemas published as `packages.<system>.schemas` (`citations.schema.json`, `sources.schema.json`, `ledger.schema.json`, `watch.schema.json`, plus IR, drift-report, lock, and provenance schemas generated purely in Nix from `src/citena/schema.clj`), YAML 1.2 Core Schema loader, RFC 8785 JCS canonical JSON, `clj-nix` base packaging, and language-agnostic conformance suite covering strictly structural Markdown nested-envelope and whole-file anchoring, 4-state drift detection, ancestry and rationale graphs, Hybrid B composition, locked synthesis, and extensible multi-output projection. |
| [Registry ergonomics and schema composition](Registry%20ergonomics%20and%20schema%20composition/_0-overview.md) | Pre-1.0 (`0.x`) schema evolution, minimal-kernel drift tracking, and authoring ergonomics for specification registries: unanchored witness classification, offline `--source` snapshots preserving `ambient-update`, pure minimal-kernel `html_element` + `exclude` DOM anchoring, regex-free `LocalCliWitness` output scoping, `mode: absence` negative evidence, offline `citena schema bundle`, and read-only `citena pin` kernel inspection and YAML 1.2 snippet emission. |
| [Adaptive drift checks and volatility policies](Adaptive%20drift%20checks%20and%20volatility%20policies/_0-overview.md) | Pure per-run parse-once source caching, cascading outer-to-inner hash short-circuit evaluation (`file` → `container` → `span`) with `--full-audit` and deterministic `DriftStats`, reusable `sources.yaml` / `defaults.yaml` volatility profiles with additive `html_exclude` composition, optional regex-free bounded inline `ignore_spans`, quiet outer-churn suppression with `--show-suppressed` / `--no-suppress` audit controls, and offline `citena snapshot check` kernel-digest refresh gating. |
| [Extensible providers, parsers, and policy seams](Extensible%20providers,%20parsers,%20and%20policy%20seams/_0-overview.md) | Orthogonal pre-1.0 (`0.x`) extension architecture building on `Registry ergonomics and schema composition`: unified format-indexed `ContentParser` protocol, persistent stdio NDJSON cross-language Rust parser transport (`pulldown-cmark`, future `scraper`/`tree-sitter`), canonical source providers with `presentation_url` and orthogonal execution `attestation` (`ci_signed`, `ci_logged`, `local_reproducible`, `local_claimed`) plus `code_ref` staleness linking, 3-layer regex-free RFC 6570-style URL routing, out-of-band allowlisted `citena capture` / `citena pin --url`, pure `citena.frontend` ingestion seam, and pure `:policy-checks` / declarative `citena.yaml` audit gates. |
| [Runtime packaging and benchmarking](Runtime%20packaging%20and%20benchmarking/_0-overview.md) | Non-blocking multi-runtime Nix package matrix (`citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, and optional `citena-graal` excluding `x86_64-darwin`), `hyperfine` and `nix-fast-build` benchmarking, Nix evaluation flamegraphs, and commit-linked historical build and test statistics via `kaocha-junit-xml` and `kaihowl/git-perf`. |
| [Native Rust port](Native%20Rust%20port/_0-overview.md) | Recorded ideal-state compromise replacing the Clojure runtime with a `<10 ms` zero-JRE Rust library and CLI passing the exact same `spec/fixtures/` conformance suite, plus Phase 2 `tree-sitter` code-form anchoring. |

## Portfolio dependency map

`Clojure core engine` delivers the complete domain-agnostic specification, conformance fixtures, Clojure library, and base JVM CLI so downstream clients can iterate immediately at REPL speed; `Registry ergonomics and schema composition`, `Runtime packaging and benchmarking`, and `Native Rust port` branch off independently once the core contract lands, and both `Adaptive drift checks and volatility policies` and `Extensible providers, parsers, and policy seams` build directly on `Registry ergonomics and schema composition`:

```mermaid
flowchart LR
  clj["Clojure core engine (library, CLI, schemas, conformance)"]
  erg["Registry ergonomics and schema composition (unanchored drift, snapshots, HTML/CLI kernels, absence, bundling, pin)"]
  adapt["Adaptive drift checks and volatility policies (parse-once cache, layered short-circuit, volatility profiles, quiet suppression, snapshot gate)"]
  ext["Extensible providers, parsers, and policy seams (providers, attestation, routing, parsers, frontends, policy)"]
  bench["Runtime packaging and benchmarking (variants, hyperfine, git-perf)"]
  rust["Native Rust port (native binary, FFI, tree-sitter)"]

  clj --> erg --> adapt
  erg --> ext
  clj --> bench
  clj --> rust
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
