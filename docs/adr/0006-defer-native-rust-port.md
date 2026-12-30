# ADR 0006 — Defer native Rust core rewrite in favor of GraalVM native image

- **Status:** Accepted (updated: `provenance.yaml` superseded `.json` outputs, `packages.<system>.default` now selects `citena-graal` with `citena-leyden` fallback, and the unused synthesis and external parser-worker IPC subsystems were pruned in favor of pure in-process deterministic parsing).
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Keep Clojure as the sole core engine

`citena` retains the Clojure core implementation (`src/citena/`) and closes the proposed full `Native Rust port` rewrite (`01 Native Rust core rewrite` and `02 Tree-sitter code anchoring`).
Every spreading artifact—YAML 1.2 manifests, `provenance.yaml`, offline Draft 2020-12 JSON Schemas (`packages.<system>.schemas`), UTF-8 byte hashing, RFC 8785 JCS canonical JSON, and `spec/fixtures/`—remains language-agnostic, so closing the rewrite plan does not lock downstream consumers to the JVM.

Empirical `bench-variants` measurements on `aarch64-darwin` (`master` `3ed00fc`) showed that `packages.<system>.citena-graal` already satisfies the `<10 ms`, zero-JRE native CLI goals that motivated the Rust rewrite while preserving warm `nREPL` iteration during development:

| Variant             | `--help` (startup) | `verify` net | `build` net | Runtime closure |
| ------------------- | -----------------: | -----------: | ----------: | --------------: |
| `citena-jvm`        |         `637.7 ms` |   `186.6 ms` |   `91.3 ms` |     `396.8 MiB` |
| `citena-leyden`     |         `317.5 ms` |   `100.7 ms` |  `107.7 ms` |     `442.9 MiB` |
| `citena-custom-jdk` |         `718.5 ms` |   `154.6 ms` |   `82.0 ms` |      `70.1 MiB` |
| `citena-graal`      |           `8.2 ms` |    `31.0 ms` |   `14.3 ms` |      `47.9 MiB` |

- **Rejected — maintaining a parallel Rust core implementation:** duplicates anchoring, drift, provenance, and schema export logic across two languages when `citena-graal` already delivers `8.2 ms` startup (`78×` faster than `citena-jvm`) and a `47.9 MiB` closure (`8.3×` smaller) from a single Clojure codebase.

## 2. Pure in-process deterministic parsing behind `citena.parser`

All built-in content formats (`:markdown` via `commonmark-java`, `:html` via `jsoup`, `:json` via RFC 6901 + RFC 8785 JCS, and `:cli` via `citena.cli-scope`) execute strictly in-process behind `citena.parser/ContentParser` with zero external parser-worker IPC overhead.
Rust `pulldown-cmark` remains a cross-language spec-parity verifier (`checks.<system>.pulldown-cmark-parity`) rather than a runtime subprocess worker.
Future grammar backends (such as `tree-sitter` `code_form` anchoring) can be integrated directly behind `citena.parser/ContentParser` if and when downstream consumers require syntax-node anchoring beyond whole-file anchors.

## 3. Conditions that would revisit this decision

Reopening a native Rust core rewrite requires a concrete constraint that `citena-graal` cannot meet:

- **Bit-for-bit reproducible native releases:** GraalVM `native-image` snapshots a live multi-threaded JVM heap and is not currently bit-for-bit reproducible across builds; if independent rebuild verification for native binaries becomes a hard supply-chain requirement, a compiled Rust binary with a pinned toolchain has a clear advantage.
- **Native `x86_64-darwin` distribution:** GraalVM 25 dropped Intel macOS support, so `citena-graal` is unavailable on `x86_64-darwin` (see [ADR 0005](0005-runtime-packaging-and-benchmarking.md)).
- **In-process C ABI, WASM, or Python FFI embedding:** if a downstream host requires linking `citena` directly as a shared library or WebAssembly module without a CLI or stdio worker boundary.
