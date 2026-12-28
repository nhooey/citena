---
state: implemented
needs:
  - schema-and-domain-model-unification
  - unified-parser-seam-and-utf-8-utilities
  - single-pipeline-project-loading-and-source-store
  - cli-command-consolidation-and-pure-formatting-split
  - deep-module-decomposition-of-oversized-core-namespaces
---

# Architecture and contract cleanup

Perform a clean-break, zero-backwards-compatibility simplification of `citena`'s schemas, parser seam, project-loading pipeline, CLI surface, and oversized core namespaces before expanding into first-class local snapshot storage and downstream adoption.
Every change removes duplicated concepts, legacy shims, mixed naming conventions, reflection hacks, or shallow pass-through wiring while preserving `citena`'s core invariants (strict structural anchoring, 4-state drift truth table, pure core / thin shell, and offline Draft 2020-12 JSON Schemas).

| Before | After |
| --- | --- |
| Overlapping witness kinds (`git_span` vs. `git_blob`, `experiment` vs. `code_experiment`), dead `code_form`, `output_scope` duplicated on witnesses, mixed `kebab-case`/`snake_case` schema keys, and mandatory redundant `witness_id` | Single canonical witness set (`git_file`, `experiment`, etc.), provenance cleanly separated from slicing, uniform `snake_case` across all YAML/JSON contracts, optional `witness_id` defaulting to `source_id`, and zero field aliases |
| Dual parser protocols (`MarkdownParser` + `ContentParser`), legacy `:parser`/`:markdown-adapter` shims, UTF-8 decoding in `citena.markdown`, and `instance? HtmlParser` checks in `citena.source-cache` | One `citena.parser/ContentParser` seam, UTF-8 helpers in `citena.utf8`, and zero concrete parser-class type checks outside adapters |
| Duplicated manifest probing across `citena.shell.fs` and `citena.frontends.manifests`, `.yml`/`.json` fallbacks, 3–4 alias keys per artifact on `raw-project`, and Java reflection (`fn-accepts-3-args?`) in `citena.api` | YAML-only manifests (`.yaml`), one pure loading pipeline fed by `{rel-path utf8-string}` files, and a single zero-reflection `:source-store` contract |
| Redundant `--no-drift` flag, mismatched `--out-dir` vs. `--out`, top-level `citena capture` split from `citena snapshot`, and `1,693`-LOC monolithic `src/citena/cli.clj` | Cohesive `citena snapshot capture`/`check` command group, uniform `--out`, shared option specs, and pure `citena.cli.format` separated from thin CLI dispatch |
| Monolithic core files (`schema.clj` `1,919` LOC, `graph.clj` `1,116` LOC, `drift.clj` `1,049` LOC) mixing multiple responsibilities | Deep public facades backed by focused internal modules (`schema.json-schema`, `schema.bundle`, `graph.query`, `watch`) |

**Scope:** Clean-break architectural and contract refactoring (0.x unstable era, zero backwards compatibility) · Targets `citena` (`src/citena/`, `resources/citena/defaults.yaml`, `spec/SPEC.md`, `spec/fixtures/`, `test/`) · Appetite: zero new Maven or Nix dependencies; blocks [02 Snapshot store and directory convention](../02%20Snapshot%20store%20and%20directory%20convention/_0-overview.md).

## Desired state

- `src/citena/schema.clj` (and exported `packages.<system>.schemas`) defines one non-redundant witness set, one casing convention (`snake_case`), zero dead container variants, and zero dual field aliases across manifests, IR, graphs, and reports.
- Every content parser (`commonmark`, `html`, `json`, `cli`, and external NDJSON workers) sits behind one `citena.parser/ContentParser` protocol with zero legacy `MarkdownParser` shims and zero `instance?` checks in `citena.source-cache`.
- Project loading runs through one pure frontend pipeline with `.yaml`-only human manifests and a single reflection-free `:source-store` contract.
- `citena.cli` exposes a cohesive subcommand and flag surface (`snapshot capture`/`check`, uniform `--out`, no redundant aliases) with pure formatting isolated in `citena.cli.format`.
- Oversized core namespaces (`schema.clj`, `graph.clj`, `drift.clj`) delegate cleanly to focused internal modules behind their existing deep public facades.

### Check

- `nix flake check` passes all Kaocha unit and property tests, `clj-kondo` lint, offline Draft 2020-12 JSON Schema validation, Rust `pulldown-cmark` parity, and multi-runtime CLI conformance (`citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, `citena-graal`).
- `rg` confirms zero occurrences of removed legacy types/shims (`MarkdownParser`, `fn-accepts-3-args?`, `git_span`, `code_experiment`, `code_form`, `--no-drift`, `--out-dir`, `:synth_lock`, `:markdown-adapter`).
- `spec/SPEC.md` and `spec/fixtures/` reflect the cleaned 0.x contract with zero compatibility shims.

## Scope boundaries

### Non-Goals

- **Standard `citena/` directory discovery, `citena/snapshots/` store, bounded excerpts, and `citena snapshot fetch`/`refresh`:** owned by [02 Snapshot store and directory convention](../02%20Snapshot%20store%20and%20directory%20convention/_0-overview.md), which sequences cleanly after this plan.
- **Downstream repository migrations (`agent-skills-citena`, `agent-harness-specs`, and other consumers):** consumers bump once after both `01` and `02` land so they migrate a single time instead of twice.
- **Rewriting the 4-state drift truth table, RFC 8785 JCS hashing, or privacy redaction guarantees:** core verification semantics remain intact.

### Rabbit Holes

> [!WARNING]
> Do not preserve deprecated field aliases, `.yml`/`.json` manifest fallbacks, or legacy option names "just in case"; partial cleanups double maintenance cost without giving downstream consumers a clean contract.
> Do not split modules into shallow one-function pass-through namespaces; every extracted internal module must own a cohesive responsibility behind a deep facade.

## Architecture and domains

```mermaid
flowchart TD
  L1["01 Schema & domain model unification"]
  L2["02 Unified parser seam & UTF-8 utilities"]
  L3["03 Single-pipeline project loading & source store"]
  L4["04 CLI consolidation & pure formatting split"]
  L5["05 Deep-module decomposition of core monoliths"]

  L1 --> L3
  L2 --> L3
  L3 --> L4
  L1 --> L5
  L3 --> L5
```

| Deliverable | Owns | Leaf |
| --- | --- | --- |
| Schema and domain model unification | Unified witnesses (`git_file`, `experiment`), pure `snake_case` contracts, optional `witness_id`, zero field aliases, provenance/slicing separation | [01 Schema and domain model unification](01%20Schema%20and%20domain%20model%20unification.md) |
| Unified parser seam and UTF-8 utilities | Delete `MarkdownParser` shims, move UTF-8 helpers to `citena.utf8`, eliminate `instance? HtmlParser` checks | [02 Unified parser seam and UTF-8 utilities](02%20Unified%20parser%20seam%20and%20UTF-8%20utilities.md) |
| Single-pipeline project loading and source store | YAML-only manifests, unified file-map frontend pipeline, zero-reflection `:source-store` contract | [03 Single-pipeline project loading and source store](03%20Single-pipeline%20project%20loading%20and%20source%20store.md) |
| CLI command consolidation and pure formatting split | `citena snapshot capture`, uniform `--out`, delete `--no-drift`, extract `citena.cli.format` | [04 CLI command consolidation and pure formatting split](04%20CLI%20command%20consolidation%20and%20pure%20formatting%20split.md) |
| Deep-module decomposition of oversized core namespaces | Internal splits behind deep facades for `schema`, `graph`, and `drift`/`watch` | [05 Deep-module decomposition of oversized core namespaces](05%20Deep-module%20decomposition%20of%20oversized%20core%20namespaces.md) |

- **Design decisions, implicit-model evidence, naming precedents, and reuse verification:** [`_1-decisions.md`](_1-decisions.md)
