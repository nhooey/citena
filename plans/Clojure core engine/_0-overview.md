---
state: implemented
needs:
  - foundation-goal
  - anchoring-and-drift-goal
  - ancestry-and-rationale-goal
  - composition-and-synthesis-goal
  - cli-and-conformance-goal
---

# Clojure core engine

## Observed state

The repository holds an initial Rust bootstrap in [`flake.nix`](../../flake.nix), [`.agents/skills.yaml`](../../.agents/skills.yaml), and [`README.md`](../../README.md).
No Clojure project files (`deps.edn`, `deps-lock.json`), core library namespaces, YAML 1.2 loader, JSON Schema 2020-12 definitions, CLI implementation, or language-agnostic conformance fixtures exist in the repository.

## Non-goals

- Skill-specific policies (`SKILL.md` frontmatter, model-tier profile definitions, linter-fragment compilation, ablation runners, and Nix skill-packaging hooks) belong to `agent-skills-citena`.
- Harness taxonomies, per-harness YAML specification leaves, and `tmux` probe runners belong to `agent-harness-specs`.
- Alternative runtime packages (`TieredStopAtLevel=1`, `customJdk`, JDK Leyden AOT cache, GraalVM `native-image`), `hyperfine`/`nix-fast-build` benchmark suites, and `git-perf` historical statistics belong to [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) so they never block core delivery or pilot iteration.
- `tree-sitter` code-form container anchoring across source code files and the native Rust core rewrite belong to [Native Rust port](../Native%20Rust%20port/_0-overview.md).
- Raw line-number and `line_range` fallback anchors are intentionally excluded from `citena`; Phase 1 stays strictly structural with logical Markdown AST containers plus whole-file anchoring (`file_sha256` with border `span`), while source-code anchoring waits for Phase 2 `tree-sitter` `code_form`.
- Hybrid A prose-first authoring (`*.src.md` with custom `{#node-id}` block attributes) is deferred until Phase 1 Hybrid B validates real pilot skills and harness specs.
- Zero-dependency Babashka direct loading of core `src/citena/*` namespaces is out of scope (`bb` is used for standalone `tools/` scripts only).
- Full 4-level FRBR modeling, formal Toulmin/AIF argumentation sub-graphs, and network-fetching upstream crawlers are out of scope (`verify` and `build` stay strictly offline).

## Rabbit holes

> [!WARNING]
> Do not assume `commonmark-java` `SourceSpan` ranges match Rust `pulldown-cmark` `into_offset_iter()` byte ranges naively; `commonmark-java` emits per-line spans excluding trailing newlines (and disjoint spans inside blockquotes/lists) using UTF-16 `getInputIndex()`, so `citena.markdown` must implement a canonical trimmed UTF-8 container-slicing contract verified against a `pulldown-cmark` parity fixture.

- Do not parse YAML manifests with SnakeYAML 1.1 (`clj-yaml` defaults), because it silently coerces unquoted ISO dates to `java.util.Date`, coerces `on`/`no` to booleans, emits `LazySeq` sequences, and enables alias expansion; parse YAML 1.2 Core Schema with `org.snakeyaml/snakeyaml-engine`.
- Do not allow fuzzy re-anchoring heuristics inside `verify` or `nix flake check`; strict exact container, exact border, and hash verification must stay isolated from interactive `recover` proposals.
- Do not put remote HTTP/HTTPS `$id` URLs in generated JSON Schema 2020-12 files, and always configure `malli.json-schema` for Draft 2020-12 `#/$defs/` plus `$schema` validated offline by `check-jsonschema` and `com.networknt/json-schema-validator`.
- Do not write wall-clock timings, timestamps, or `junit.xml` files into any Nix derivation `$out`; keep `checks.*` deterministic and write local JUnit reports to per-run temp or cache directories.
- Do not couple `citena`'s core namespaces to skill vocabulary (`SKILL.md`, `frontier`, `linter_rule`) or harness vocabulary (`PreToolUse`); expose explicit extension seams (`:leaf-handlers`, `:node-classifier`, `:primary-output`, `:projectors`, `:as-of`, `:synthesizer`, `:source-store`).

## Architecture and domain split

`citena` follows a strict **pure functional core, thin effectful shell** architecture in Clojure (JVM), structured around deep modules with small data-oriented interfaces (`io.github.nhooey/citena`):

- **[01 Foundation](01%20Foundation/_0-overview.md):** `clj-nix` and `numtide/devshell` bootstrap with `pinnedJdk` (JDK 25), REPL commands (`repl`, `repl-nrepl`), `nix-jdk` IDE symlink, YAML 1.2 loader (`citena.yaml`), shipped defaults (`resources/citena/defaults.yaml`), authoritative canonical Malli schemas, and offline Draft 2020-12 JSON Schema export (`schemas/citations.schema.json`, `schemas/sources.schema.json`, `schemas/ledger.schema.json`, plus incremental IR, drift-report, lock, and provenance schemas) published as `packages.<system>.schemas` and validated by `check-jsonschema`.
- **[02 Anchoring and drift](02%20Anchoring%20and%20drift/_0-overview.md):** `commonmark-java >= 0.24.0` Markdown AST adapter (`getInputIndex()`) implementing canonical trimmed UTF-8 container slicing, slugging, AST plain-text walking, and Setext-to-ATX rebasing; strictly structural Markdown AST container and whole-file (`file_sha256` with border `span`) anchoring; container-aware `container_norm_sha256` and RFC 8785 JCS canonical JSON hashing; 4-state drift classification with `:watch` gap checks; and isolated heuristic recovery via `java-diff-utils` and `diff-match-patch`.
- **[03 Ancestry and rationale](03%20Ancestry%20and%20rationale/_0-overview.md):** unified `Work` (optional) + `Witness` + `sources.yaml` overlay DAG validation, 4-state `verification_status` (`verified`, `partial`, `unverified`, `unsupported`), provenance queries (`author-clusters`, `first-party-frontier`, `blast-radius`, `claim-source-pairs`), universal private-witness redaction (`citena.privacy`), dispositions with structured `:node-classifier` and dual-audience `reasons`, and 3-state observation ledgers with deterministic `:as-of` clock injection.
- **[04 Composition and synthesis](04%20Composition%20and%20synthesis/_0-overview.md):** Hybrid B (YAML rule tree + Markdown micro-template bodies) lowering into canonical `citena.ir`, AST-aware heading-level rebasing, `:leaf-handlers` Markdown projection driving recursive empty-parent collapsing, FOD-style RFC 8785 JCS `synth.lock.json` verification, and deterministic multi-output emission with `:primary-output` wrapping and custom `:projectors`.
- **[05 CLI and conformance](05%20CLI%20and%20conformance/_0-overview.md):** deep public Clojure library facade (`citena.api`), hardened thin offline `citena` CLI (`babashka/cli`, static AOT-safe dispatch, path/symlink containment, atomic writes, argv-only `synth --cmd`), base `packages.<system>.citena` (`citena-jvm`) via `clj-nix` alongside `packages.<system>.schemas` parity verification, and the language-agnostic `spec/SPEC.md` and `spec/fixtures/` conformance suite with Rust `pulldown-cmark` parity verification.

```mermaid
flowchart LR
  d01["01 Foundation"]
  d02["02 Anchoring and drift"]
  d03["03 Ancestry and rationale"]
  d04["04 Composition and synthesis"]
  d05["05 CLI and conformance"]

  d01 --> d02
  d01 --> d03
  d02 --> d04
  d03 --> d04
  d04 --> d05
```

See [`_1-decisions.md`](_1-decisions.md) for language selection, prior-art reuse choices, canonical Markdown container slicing, authoritative schema publishing, strict structural anchor discipline, Hybrid B staging, and security/privacy contracts.

## Desired state

- `flake.nix`, `deps.edn`, and `deps-lock.json` package `citena` cleanly with `clj-nix` (`jdkRunner = pinnedJdk`), `numtide/devshell`, and `treefmt-nix` (`programs.rumdl-check`, `markdown-sentence-per-line` via `document-skills`), exposing `repl`, `repl-nrepl`, `tests`, `lint`, `update-deps`, and `update-flake` while keeping `devShells.default` free of compiled `citena` derivations.
- Pure Clojure namespaces under `src/citena/` implement strictly structural UTF-8 Markdown AST container and whole-file anchoring, 4-state drift detection, isolated heuristic recovery, work/witness/sources ancestry graphs, universal private-witness redaction, dispositions and dual-audience reasons, 3-state observation ledgers with `:as-of` injection, Hybrid B IR lowering, AST-aware heading rebasing, RFC 8785 JCS `synth.lock.json` verification, and multi-output emission with zero filesystem or network I/O.
- `citena.api` exposes a small, deep library interface with explicit extension seams (`:leaf-handlers`, `:node-classifier`, `:primary-output`, `:projectors`, `:ledger-detail-schemas`, `:as-of`, `:synthesizer`, `:source-store`) consumed directly by `agent-skills-citena` via `deps.edn`.
- `citena` owns and publishes the single authoritative set of offline Draft 2020-12 JSON Schemas (`schemas/citations.schema.json`, `schemas/sources.schema.json`, `schemas/ledger.schema.json`, plus IR, drift-report, `synth.lock.json`, and `PROVENANCE.json` schemas with `#/$defs/`, `$schema`, and zero remote `$id`) as a first-class Nix flake artifact (`packages.<system>.schemas`) so downstream clients—including data-only repositories like `agent-harness-specs` and Clojure clients like `agent-skills-citena`—consume `citena`'s canonical schemas directly rather than maintaining parallel hand-written copies.
- `citena` CLI (`packages.<system>.citena` / `default` aliased to `citena-jvm`) provides hardened offline `verify`, `build`, `drift`, `recover`, `pairs`, `provenance`, `schema export`, and out-of-band `synth` subcommands suitable for `nix flake check`.
- `spec/SPEC.md` and `spec/fixtures/` define a complete language-agnostic conformance suite verified against both Clojure and a minimal Rust `pulldown-cmark` container-span parity oracle.

### Check

- `nix flake check` passes on `aarch64-darwin` and `x86_64-linux`, running `treefmt`, `clj-kondo`, Kaocha unit and `test.check` property tests (with `:kaocha.plugin/profiling` stdout timings and deterministic `$out`), offline Draft 2020-12 schema validation (`check-jsonschema` and `json-schema-validator`), and the full `spec/fixtures/` conformance suite with zero network access.
- `nix-store --query --requisites "$(nix eval --raw .#devShells.<system>.default.drvPath)"` does not contain any `citena` package derivation.
- `packages.<system>.schemas` builds cleanly, matches checked-in `schemas/*.schema.json` and `citena schema export` byte-for-byte with zero remote `$id` references, and every fixture in `spec/fixtures/` passes byte-for-byte.
- `plans check` passes with zero errors.
