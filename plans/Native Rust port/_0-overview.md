---
state: proposed
needs:
  - native-rust-core-rewrite
  - tree-sitter-code-anchoring
---

# Native Rust port

Replace the Phase 1 Clojure (JVM) runtime with a `<10 ms`, zero-JRE native Rust library and CLI passing 100% of `spec/fixtures/` byte-for-byte, and add Phase 2 `tree-sitter` code-form anchoring.

## Observed state

Phase 1 implements `citena` in Clojure (JVM) under `src/citena/` to maximize REPL-driven iteration speed across `citena`, `agent-skills-citena`, and `agent-harness-specs` while focusing on Markdown, HTML, YAML 1.2, and JSON documents.
Neither a native Rust implementation nor `tree-sitter` code-form anchoring exists yet.

## Non-goals

- Changing manifest syntax, canonical offline Draft 2020-12 JSON Schemas (`packages.<system>.schemas`), UTF-8 container slicing, RFC 8785 JCS canonicalization, or `provenance.json` / `synth.lock.json` contracts during the port; downstream manifests in `agent-skills-citena` and `agent-harness-specs` must remain unchanged.
- Rewriting declarative data repositories (`agent-harness-specs`) into Rust.

## Rabbit holes

> [!WARNING]
> Do not start the Rust rewrite before `spec/fixtures/` stabilizes across real pilot compositions in `agent-skills-citena` and `agent-harness-specs`, and use empirical startup/closure measurements from [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) to decide when the port pays for itself.

- Do not use archived `serde_yaml` or unsound `serde_yml`; use maintained pure-Rust `serde-saphyr` or `yaml_serde` configured for YAML 1.2 Core Schema.
- Do not introduce language-specific drift heuristics or JSON canonicalization differences that diverge from `spec/SPEC.md` and RFC 8785 JCS (`serde_json_canonicalizer`).

## Architecture and domain split

This plan tracks the recorded ideal-state compromise from [ADR 0001](../../docs/adr/0001-phase1-clojure-engine-and-prior-art.md) alongside Phase 2 source-code anchoring:

- **[01 Native Rust core rewrite](01%20Native%20Rust%20core%20rewrite.md):** reimplement `citena` in Rust (`pulldown-cmark`, `scraper` `0.29.0` ISC for optional `html_element` + `exclude` minimal-kernel DOM plain-text parity with zero canonical HTML markup serializer, `serde`, `schemars`, `serde-saphyr`, `serde_json_canonicalizer`, `miette`, `crane`) passing 100% of `spec/fixtures/` byte-for-byte with `<10 ms` native startup and cross-language FFI capability.
- **[02 Tree-sitter code anchoring](02%20Tree-sitter%20code%20anchoring.md):** extend the container anchor specification and conformance fixtures with `tree-sitter` code-form anchors across Clojure, Nix, Rust, Python, and shell source files (upgrading source files from Phase 1 whole-file anchoring to syntax-node container anchoring).

```mermaid
flowchart LR
  rs["01 Native Rust core rewrite"]
  ts["02 Tree-sitter code anchoring"]

  rs --> ts
```

## Desired state

- A native Rust `citena` library crate and CLI binary replace the JVM runtime in `packages.<system>.citena` and `nix flake check` with `<10 ms` cold startup, a small native closure, and zero JRE dependency.
- `citena` supports Markdown AST container anchors (`pulldown-cmark`), optional minimal-kernel `html_element` + `exclude` DOM container anchors (`scraper` / Servo `html5ever` + `selectors` implementing the normative HTML plain-text walker with no canonical HTML markup serializer) and `citena pin` when adopted in `spec/SPEC.md`, and `tree-sitter` code-form anchors across Clojure, Nix, Rust, Python, and shell source files.
- Every downstream manifest in `agent-skills-citena` and `agent-harness-specs` verifies and builds with identical hashes and outputs.

### Check

- The Rust implementation passes 100% of `spec/fixtures/` (Markdown and `tree-sitter` suites) with zero diffs against expected hashes, drift classifications, `provenance.json`, and composed outputs.
- `nix flake check` passes on `aarch64-darwin` and `x86_64-linux` with no JDK in the runtime closure of `packages.<system>.citena`.
