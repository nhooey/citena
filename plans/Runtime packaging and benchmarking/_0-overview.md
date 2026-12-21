---
state: implemented
needs:
  - multi-runtime-nix-packages
  - startup-and-build-benchmarking
  - historical-build-and-test-stats
---

# Runtime packaging and benchmarking

Build comparable Clojure runtime distributions (`citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, and platform-gated `citena-graal`), benchmark startup latency, build duration, and closure size, and record commit-linked historical statistics in `git notes`.

## Observed state

`flake.nix` ships the base `packages.<system>.citena` (`citena-jvm`) package and deterministic Kaocha `:profiling` checks, with no alternative JVM/Leyden/GraalVM build matrix, `hyperfine` / `nix-fast-build` benchmark commands, or commit-linked `git-perf` history tracking yet.

## Non-goals

- Blocking core engine maintenance or downstream pilot iteration in `agent-skills-citena`; this plan runs independently on top of `packages.<system>.citena-jvm` and `spec/fixtures/`.
- Packaging classic AppCDS (superseded by JDK 25 Project Leyden `-XX:AOTCache`), running nanosecond `criterium` loop micro-benchmarks (CLI cold startup dominates), or maintaining a zero-`:deps` Babashka copy of core namespaces.
- Writing bespoke statistical analyzers, custom time-series databases, or custom plotters; every measurement and history layer reuses upstream prior art (`clj-nix`, `nhooey/nix-perf`, `nhooey/clojure-repl-nix`, `hyperfine`, `nix-fast-build`, `inferno`, `kaocha-junit-xml`, and `kaihowl/git-perf`).
- Requiring an external SaaS server or Docker database for local benchmark tracking (`git-perf` stores metrics in `git notes`; `bencher-cli` remains an optional future CI upgrade).

## Rabbit holes

> [!WARNING]
> Never write wall-clock timings, timestamps, `hyperfine` outputs, or `junit.xml` files into a Nix derivation's `$out`, and never hardcode predictable `/tmp/citena-*` paths; write ephemeral benchmark and JUnit files into per-run `mktemp -d` or `${XDG_CACHE_HOME:-$HOME/.cache}/citena/` directories before recording them into `git-perf`.

- Do not assume `pkgs.git-perf` exists in `nixpkgs`; consume `github:nhooey/nix-perf` in `dev/flake.nix`, which packages `kaihowl/git-perf` via `npins` and falls back to `pkgs.git-perf` when available.
- Do not expose `packages.<system>.citena-graal` unconditionally on `x86_64-darwin`, because GraalVM 25 dropped Intel macOS (`nix-systems/default` includes `x86_64-darwin`); gate it via `stdenv.hostPlatform`.
- Do not train JDK 25 Leyden `-XX:AOTCacheOutput` against a temporary build-dir jar before copying it to `$out`, because classpath or jar-timestamp mismatches silently disable the cache under default `-XX:AOTMode=auto`.
- Do not include compiled `citena-*` packages in `devShells.default`; invoke `nix build` and repo scripts under `tools/` from devshell commands so `direnv` stays instant.

## Architecture and domain split

This non-blocking plan builds comparable Clojure runtime distributions, measures real latency, build duration, and closure size across them, and records commit-by-commit build and test trends in `git notes`:

- **[01 Multi-runtime Nix packages](01%20Multi-runtime%20Nix%20packages.md):** `citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk` (`jlink`), `citena-leyden` (JDK 25 `-XX:AOTCache`), and platform-gated `citena-graal` (`native-image` via GraalVM tracing agent), each verified by an explicit conformance check derivation plus `build-*` devshell commands.
- **[02 Startup and build benchmarking](02%20Startup%20and%20build%20benchmarking.md):** `hyperfine` startup and fixture-run comparison, `nix-fast-build` per-derivation eval and build timing, `nix path-info --json -S` closure comparison, and Nix evaluation `inferno-flamegraph` profiling via `nhooey/nix-perf` (`bench-*` devshell commands).
- **[03 Historical build and test stats](03%20Historical%20build%20and%20test%20stats.md):** `nhooey/nix-perf` (`kaihowl/git-perf`) + `nhooey/clojure-repl-nix` (`tests-junit` with `kaocha-junit-xml`) importing test, benchmark, build, and closure metrics into `refs/notes/perf-v3` with `perf-record`, `perf-audit`, `perf-report`, and `perf-sync` devshell commands.

```mermaid
flowchart LR
  p01["01 Multi-runtime Nix packages"]
  p02["02 Startup and build benchmarking"]
  p03["03 Historical build and test stats"]

  p01 --> p02 --> p03
```

## Desired state

- `flake.nix` exposes `citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, and platform-gated `citena-graal` under `packages.<system>` alongside `build-*`, `gen-graal-config`, `bench-*`, `tests-junit`, and `perf-*` devshell commands.
- Every built runtime variant passes an explicit `checks.<system>` external-binary conformance derivation over `spec/fixtures/` (with `citena-leyden` tested under `-XX:AOTMode=on`).
- `bench-*`, `tests-junit`, and `perf-*` commands measure startup latency, Nix build time, closure size, and Kaocha JUnit test timings into per-run cache/temp directories and attach historical metrics to `refs/notes/perf-v3` via `git-perf`.

### Check

- Every runtime variant supported on the host platform passes its explicit `spec/fixtures/` conformance check inside `nix flake check`, and `citena-leyden` passes `-XX:AOTMode=on` verification (noting that OpenJDK 25.0.5.1 HotSpot's `early_serialized_data` table exhibits macOS ASLR pointer-order variance under `nix build --rebuild` on `aarch64-darwin`).
- `nix eval --all-systems` succeeds cleanly on `nix-systems/default` (including `x86_64-darwin` without failing on GraalVM 25).
- `bench-variants`, `bench-build`, `bench-eval-flamegraph`, `tests-junit`, `perf-record`, `perf-audit`, and `perf-report` run cleanly inside `nix develop` with zero writes to tracked files or Nix `$out`.
