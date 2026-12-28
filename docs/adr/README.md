# Architectural decision records

This directory preserves settled architectural decisions, design trade-offs, and rejected alternatives promoted from completed plans.
Normative behavioral contracts, hashing algorithms, and CLI exit codes live in [`spec/SPEC.md`](../../spec/SPEC.md).

## Index

| ADR | Topic | Scope |
| --- | --- | --- |
| [0001 — Phase 1 Clojure engine, prior art, and schema governance](0001-phase1-clojure-engine-and-prior-art.md) | Language choice, reuse map, `0.x` evolution, offline schema export and bundling, authoring frontend, extension seams | Core engine, `packages.<system>.schemas`, `citena.api` |
| [0002 — Structural anchoring and minimal-kernel hashing](0002-structural-anchoring-and-minimal-kernel-hashing.md) | Strict structural anchoring, cross-language Markdown slicing, `match_mode`, HTML minimal-kernel DOM scoping, regex-free CLI `output_scope`, read-only `citena pin` | `citena.anchor`, `citena.markdown`, `citena.html`, `citena.cli-scope`, `citena.pin` |
| [0003 — Drift semantics, volatility policies, and offline snapshots](0003-drift-semantics-volatility-policies-and-snapshots.md) | `:unanchored` classification, `mode: absence`, vendored snapshots, pure per-run caching, layered short-circuiting, volatility profiles, bounded `ignore_spans`, quiet suppression, `citena snapshot check` | `citena.drift`, `citena.policy`, `citena.snapshot`, `citena.graph` |
| [0004 — Extensible providers, parsers, and policy seams](0004-extensible-providers-parsers-and-policy-seams.md) | Non-pluggable core invariants, persistent stdio NDJSON vs. Panama FFM parser transport, canonical providers and orthogonal `attestation`/`code_ref`, 3-layer regex-free URL routing, out-of-band capture trust boundary, `citena.frontend` seam, unified `:policy-checks` | `citena.parser`, `citena.provider`, `citena.routes`, `citena.frontend`, `citena.policy`, `citena.shell` |
| [0005 — Runtime packaging and benchmarking](0005-runtime-packaging-and-benchmarking.md) | Multi-runtime Nix package matrix excluding `citena-graal` on `x86_64-darwin`, JDK 25 Leyden `-XX:AOTCache` training and macOS ASLR caveat, devshell closure isolation, delegated `nhooey/nix-perf` + `nhooey/clojure-repl-nix` benchmarking and `git-perf` stats with zero `$out` or tracked-file timing writes | `flake.nix`, `dev/flake-module.nix`, `packages.<system>.*`, `devShells.<system>.default` |
| [0006 — Defer native Rust core rewrite](0006-defer-native-rust-port.md) | Closing the proposed Rust rewrite based on `citena-graal` (`8.2 ms` startup, `47.9 MiB` closure) measurements, targeted Rust offloading via `citena.parser` external workers, and revisit triggers | `src/citena/`, `citena.parser`, `packages.<system>.citena-graal` |
