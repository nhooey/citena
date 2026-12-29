# ADR 0001 — Phase 1 Clojure engine, prior art, and schema governance

- **Status:** Accepted.
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Phase 1 Clojure (JVM) first, native Rust later

`citena` ships Phase 1 in Clojure (JVM) packaged with `clj-nix`, while keeping every spreading artifact—YAML 1.2 manifests, `PROVENANCE.json`, `synth.lock.json`, offline Draft 2020-12 JSON Schemas, UTF-8 byte hashing, RFC 8785 JCS canonical JSON, and `spec/fixtures/`—strictly language-agnostic so a future native runtime could replace it without changing downstream manifests (later deferred in favor of `citena-graal` in [ADR 0006](0006-defer-native-rust-port.md)).

| Option                                             | Strengths                                                                                                                                                                                                                                                                          | Constraint that decides it                                                                                                                                                                                                                              |
| -------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Clojure (JVM) + `clj-nix` (chosen for Phase 1)** | Instant REPL iteration across `citena`, `agent-skills-citena`, and `agent-harness-specs`; native data orientation for evolving IR trees and Malli schemas; direct JVM library access (`commonmark-java`, `snakeyaml-engine`, RFC 8785 JCS, `diff-match-patch`, `java-diff-utils`). | Higher cold startup on plain JVM and JRE closure weight until Leyden/GraalVM optimization or the planned native Rust rewrite.                                                                                                                           |
| **Rust (target for Phase 2)**                      | `<10 ms` native binary, tiny closure, cross-language FFI, first-class `tree-sitter` and `pulldown-cmark`, compile-time exhaustive `match`.                                                                                                                                         | Slower compile/borrow-checker iteration while authoring formats, IR shapes, and client seams are stabilizing across three repositories.                                                                                                                 |
| **OCaml (rejected)**                               | `<10 ms` native binary, fast `dune` builds, native UTF-8 byte offsets (`cmarkit`).                                                                                                                                                                                                 | Forces either an OCaml client stack or CLI-only integration with Clojure tooling, and still requires C-stub glue for `tree-sitter`.                                                                                                                     |
| **Haskell (rejected)**                             | Type-enforced purity and `autodocodec` single-source codecs.                                                                                                                                                                                                                       | Heavy GHC Nix closures, slower macOS builds, line/col-only `commonmark-hs` source positions, and high FFI maintenance cost for `tree-sitter`.                                                                                                           |
| **Babashka for core (rejected)**                   | `~20 ms` native startup with built-in YAML/JSON/CLI libraries.                                                                                                                                                                                                                     | Live verification on `bb v1.13.229` confirmed `nextjournal.markdown` strips source spans, `org.commonmark.parser.Parser` is absent, and `malli`/`snakeyaml-engine` are unavailable without JVM deps; `bb` is restricted to standalone `tools/` scripts. |

## 2. Prior-art reuse map

Every solved subsystem reuses maintained upstream libraries rather than custom implementations:

- **Markdown AST and source spans:** `org.commonmark/commonmark` (`>= 0.24.0`, `SourceSpan.getInputIndex()`) plus GFM tables and strikethrough extensions.
- **YAML 1.2 Core Schema:** `org.snakeyaml/snakeyaml-engine` behind `citena.yaml`, avoiding SnakeYAML 1.1 (`clj-yaml`) coercions of ISO dates and `on`/`no` scalars.
- **JSON and RFC 8785 JCS:** `cheshire/cheshire` plus `io.github.erdtman/java-json-canonicalization` matching Rust `serde_json_canonicalizer`.
- **Schemas and Draft 2020-12 validation:** `metosin/malli` in `src/citena/schema.clj` validated offline by `check-jsonschema` and `com.networknt/json-schema-validator`.
- **Diffs and heuristic recovery:** `io.github.java-diff-utils/java-diff-utils` and `org.bitbucket.cowwoc/diff-match-patch` (Bitap `match_main`).
- **CLI, REPL, tests, and packaging:** `babashka/cli` with static AOT-safe dispatch, `cider-nrepl`, `lambdaisland/kaocha` + `org.clojure/test.check`, `jlesquembre/clj-nix`, `numtide/devshell`, and `numtide/treefmt-nix`.

## 3. Pre-1.0 (`0.x`) unstable-API evolution posture

`citena` intentionally operates in a pre-1.0 (`0.x`) era where breaking improvements to schema fields, container selectors, plain-text walkers, and `citena pin` flags land directly without backwards-compatibility shims, dual-key aliases, multi-version migration layers, or legacy hash fallbacks.
Downstream consumers (`agent-harness-specs`, `agent-skills-citena`) stay lock-stepped through `src/citena/schema.clj`, Nix-generated `packages.<system>.schemas`, `citena schema bundle --check`, and deterministic re-pinning via `citena pin` until real-world drift feedback stabilizes and v1 freezes.

- **Rejected — dual-key aliases and legacy hash fallbacks:** multiplies conformance matrices across Clojure and Rust and preserves noisy legacy hashing modes indefinitely.
- **Rejected — freezing v1 immediately:** locks in false-drift bugs discovered during downstream trials and pushes brittle workarounds into consuming repositories.

## 4. Authoritative offline Draft 2020-12 schema export and bundling

`src/citena/schema.clj` is the sole checked-in schema source of truth; Nix generates `packages.<system>.schemas` purely offline (including `defs.schema.json`), and `citena schema bundle` (`citena.schema/bundle-schema`) resolves `urn:citena:schema:<name>#/$defs/<Def>` references inside consumer Draft 2020-12 templates into a single self-contained schema with sorted keys and zero `/nix/store` paths or remote `$id` URLs.
Standalone `citena` schemas remain strictly `additionalProperties: false`, while `--open-allof` / `:closure-mode :unevaluated-properties` opts bundled extension targets into Draft 2020-12 `unevaluatedProperties: false`.

- **Rejected — vendored schema copies or relative symlinks into `/nix/store`:** re-introduces schema drift in Git or breaks relative resolution across Nix sandboxes and editor schema associations.
- **Rejected — custom Python `referencing` wrappers around `check-jsonschema`:** forces every downstream repository to maintain bespoke validator wrappers instead of running stock `check-jsonschema --schemafile`.
- **Rejected — switching all standalone schemas globally to `unevaluatedProperties: false`:** weakens compatibility with Draft-07-leaning editor validators for consumers that only embed `$defs` as object properties.

## 5. Hybrid B authoring frontend, extension seams, and non-blocking runtime matrix

- **Hybrid B first, Hybrid A deferred:** standard CommonMark does not parse Pandoc/PHP-Extra `{#node-id}` block attributes, so Phase 1 implements Hybrid B (YAML rule tree + Markdown micro-template bodies with `{{ref:id}}` slots) lowering into `citena.ir` rather than building a bespoke attribute grammar before pilots validate ergonomics.
- **Typed core extension seams (`citena.api`):** domain-specific concepts stay out of core via `:leaf-handlers`, `:node-classifier`, and `:primary-output`, while `citena.privacy` redacts private `local_file` paths and copyrighted excerpts uniformly across all outputs unless `--show-private` is passed interactively.
- **Non-blocking runtime matrix:** alternative JVM/Leyden/GraalVM packaging (excluding `x86_64-darwin` for GraalVM 25), `hyperfine`/`nix-fast-build` benchmarking, and `kaihowl/git-perf` tracking (see [ADR 0005](0005-runtime-packaging-and-benchmarking.md)) remain decoupled from core delivery; classic AppCDS (superseded by JDK 25 Leyden) and `criterium` loop micro-benchmarks are omitted.
