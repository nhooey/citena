---
state: proposed
needs:
  - Clojure core engine/goal
touches:
  - Cargo.toml
  - Cargo.lock
  - crates/citena/
  - flake.nix
---

# Native Rust core rewrite

## Observed state

Phase 1 delivers the `citena` engine as a Clojure (JVM) library and `clj-nix` CLI (`packages.<system>.citena` aliased to `citena-jvm`, plus optional Leyden/GraalVM variants in [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md)) to accelerate schema and IR iteration across `citena`, `agent-skills-citena`, and `agent-harness-specs`.

## The ideal

`citena` ships as a `<10 ms`, `~10 MB` native Rust library and CLI with zero runtime/GC closure in downstream `nix flake check` evaluations, compile-time exhaustive algebraic types, compiler-grade span diagnostics (`miette`), and a clean C ABI / WASM / Python FFI story for multi-language consumers.

## Done instead

Phase 1 builds `citena` in Clojure (JVM) behind authoritative offline Draft 2020-12 JSON Schemas (`packages.<system>.schemas`), YAML 1.2 Core Schema loading, canonical UTF-8 byte hashing, RFC 8785 JCS canonical JSON, and the `spec/fixtures/` conformance suite so all three repositories iterate together at REPL speed while keeping the implementation language ephemeral.

## Desired state

- `crates/citena/` implements the full `citena` specification in functional-style Rust (`pulldown-cmark`, `scraper` `0.29.0` ISC for optional `html_element` + `exclude` minimal-kernel DOM plain-text parity with `org.jsoup/jsoup` and zero canonical HTML markup serializer, `serde`, `schemars`, `serde-saphyr` or `yaml_serde`, `serde_json_canonicalizer`, `miette`, `proptest`) packaged with `crane`.
- The Rust CLI matches every subcommand, exit code, JSON report shape, privacy redaction rule, and emitted artifact defined by `spec/SPEC.md`.
- Every fixture in `spec/fixtures/` passes byte-for-byte with identical SHA-256 hashes and outputs.

## Done when

- The Rust implementation passes 100% of `spec/fixtures/` and replaces the Clojure binary in `packages.<system>.citena` and `checks.<system>` without changing downstream manifests in `agent-skills-citena` or `agent-harness-specs`.
- All Phase 1 compromise pointer comments (if any) are removed and this node closes as `implemented` (or `dropped` if the Clojure runtime variants in [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) prove permanently sufficient).

## Transition

- Scaffold `Cargo.toml` and `crates/citena/` mirroring the pure module layout of `src/citena/` (`yaml`, `privacy`, `markdown`, `html`, `anchor`, `hash`, `drift`, `recovery`, `pin`, `graph`, `rationale`, `ledger`, `ir`, `compose`, `synth`, `emit`, `cli`).
- Port each module against `spec/fixtures/` and verify identical Draft 2020-12 JSON Schema exports (`packages.<system>.schemas`) and byte-exact SHA-256 hashes.
- Switch `flake.nix` package outputs to `crane` and verify `nix flake check` on `aarch64-darwin` and `x86_64-linux`.
