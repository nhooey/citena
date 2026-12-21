---
state: implemented
needs:
  - content-parser-protocol-and-built-in-backends
touches:
  - resources/citena/defaults.yaml
  - src/citena/defaults.clj
  - src/citena/shell/proc.clj
  - src/citena/shell/synth_cmd.clj
  - src/citena/shell/parser_worker.clj
  - src/citena/cli.clj
  - tools/verify-pulldown-cmark-parity.rs
  - tools/pulldown-cmark-parity/Cargo.toml
  - tools/pulldown-cmark-parity/Cargo.lock
  - flake.nix
  - dev/flake-module.nix
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/parser_worker_test.clj
observed-commit: 0c1ffc2
---

# Cross-language external parser transport

## Observed state

`tools/verify-pulldown-cmark-parity.rs` already implements `citena`'s Rust Markdown container extractor and plain-text walker as a batch fixture verifier, but `citena` cannot invoke external Rust parsers (`pulldown-cmark`, `scraper`, or `tree-sitter` `code_form`) from the Clojure runtime.
External parser plugins have no wire protocol, persistent worker pool, or Nix/user binary allowlist.

## Desired state

- `src/citena/shell/parser_worker.clj` implements `citena.parser/ContentParser` over a **persistent stdio NDJSON worker** (Babashka-pod / LSP style) that starts one child process per configured parser format for the lifetime of a `citena` run (closed deterministically via `java.io.Closeable` / `with-open`) and streams N documents over newline-delimited JSON requests (`hello`, `list_containers`, `extract_container`, `render_plain_text`, `shutdown`) with zero per-citation fork overhead.
- External parser execution enforces strict offline isolation modeled on `src/citena/shell/synth_cmd.clj`:
  - Worker `argv` commands are resolved strictly from Nix wrappers, explicit CLI `--parser-worker <format>=<argv>` flags, or user-owned `$XDG_CONFIG_HOME/citena/config.yaml`—never from untrusted project manifests (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`), failing closed with `:parser/untrusted-command` if a project file attempts to declare worker commands.
  - Subprocesses launch strictly via `ProcessBuilder` `argv` vectors (never `sh -c`) with scrubbed environments (`default-env-allowlist`), per-request timeouts, bounded frame/stdout byte caps (`limits.max_file_bytes` / `parser_worker.timeout_seconds` from `resources/citena/defaults.yaml`), and full process-tree teardown on crash, overflow, or timeout.
  - Worker processes receive UTF-8 document bytes over stdin rather than arbitrary host file paths, keeping external parsers strictly offline and incapable of bypassing `citena.shell.sources` containment.
- `tools/verify-pulldown-cmark-parity.rs` exposes a `--serve-ndjson` worker mode (packaged cleanly in Nix alongside `verify-pulldown-cmark-parity`) serving the `:markdown` format over the NDJSON protocol so Clojure `citena` can run 100% of Markdown conformance fixtures through Rust `pulldown-cmark` directly.
- Every external parser backend (Rust `pulldown-cmark`, future Rust `scraper` for `:html`, and future Rust `tree-sitter` for `:code_form`) validates against the exact same `spec/fixtures/` conformance cases byte-for-byte with identical container slices, rendered plain text, and `citena.hash` digests.
- `spec/SPEC.md` specifies the versioned NDJSON parser-worker wire protocol (`protocol_version: 1`, Base64 or UTF-8 payload framing, canonical error codes matching `:anchor/*`) so both JVM Clojure and Phase 2 Rust `citena` share one portable external parser plugin contract.

### Check

- Conformance test in `test/citena/parser_worker_test.clj` and `nix flake check` runs every Markdown fixture in `spec/fixtures/` through both built-in `commonmark-java` and the Rust `pulldown-cmark` NDJSON worker, asserting byte-identical container slices, rendered plain text, digests, and drift classifications.
- Worker lifecycle and security tests verify one worker handles 50+ sequential documents without respawning, recovers or fails closed cleanly on worker crash/EOF/timeout/oversized frame, scrubs non-allowlisted environment variables, and rejects worker command declarations inside project `citena.yaml`.
- `nix flake check` passes offline on `aarch64-darwin` and `x86_64-linux` with zero network access and zero `--enable-native-access` JVM flags required.

## Transition

1. Settle persistent stdio NDJSON worker versus JDK 25 Panama FFM in [`_1-decisions.md`](_1-decisions.md#cross-language-parser-transport-persistent-stdio-ndjson-vs-jdk-25-panama-ffm) before finalizing the wire protocol.
2. Add closed `parser_worker` timeout and frame-limit defaults to `resources/citena/defaults.yaml` and `src/citena/defaults.clj` (rejecting executable commands in project config overrides).
3. Extract shared argv validation, env scrubbing (`apply-env-allowlist!`), bounded stream draining (`read-bounded-drain`), and process-tree teardown (`destroy-process-tree!`, `destroy-and-cancel!`) helpers from `src/citena/shell/synth_cmd.clj` into `src/citena/shell/proc.clj`, then implement `src/citena/shell/parser_worker.clj` over `citena.shell.proc` behind `citena.parser/ContentParser` + `Closeable`.
4. Add `--serve-ndjson` mode to `tools/verify-pulldown-cmark-parity.rs` (keeping `--fixtures` batch verification intact) and wire an offline cross-backend parity check into `dev/flake-module.nix` and `test/citena/parser_worker_test.clj`.
5. Document the NDJSON framing, capability handshake, and error-code mapping in `spec/SPEC.md`.
