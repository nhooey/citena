# ADR 0005 — Runtime packaging and benchmarking

- **Status:** Accepted (updated: after `citena-graal` became the default runtime in [ADR 0006](0006-defer-native-rust-port.md), the historical benchmark variants `citena-jvm-tiered1`, `citena-custom-jdk`, and `citena-leyden` plus `tools/gen-graal-config.clj` were retired; `flake.nix` now ships `citena-graal` and `citena-jvm`, falling back to `citena-jvm` on `x86_64-darwin`, with minimal resource metadata under `resources/META-INF/native-image/`).
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Multi-runtime Nix package matrix and platform gating

`flake.nix` exposes five comparable Clojure runtime distributions built on `jlesquembre/clj-nix` (`mkCljApp` with explicit `jdkRunner = pinnedJdk` and `customJdk.jdkBase = pinnedJdk`) and OpenJDK 25 tooling:

- **`citena-jvm` (aliased to `citena` and `default`):** base AOT uberjar (`nativeImage.enable = false`, `customJdk.enable = false`, `jdkRunner = pinnedJdk`).
- **`citena-jvm-tiered1`:** AOT uberjar wrapped with `java-opts = [ "-XX:TieredStopAtLevel=1" ]` to skip C2 JIT warmup on short CLI invocations.
- **`citena-custom-jdk`:** `clj-nix.lib.mkCljApp` with `customJdk.enable = true` and `customJdk.jdkBase = pinnedJdk`, producing a `jlink`-trimmed minimal JRE closure.
- **`citena-leyden`:** JDK 25 Project Leyden AOT cache distribution (JEP 483 / 514) launched with `-XX:AOTCache`.
- **`citena-graal` (platform-gated):** `clj-nix.lib.mkCljApp` with `nativeImage.enable = true`, consuming `resources/META-INF/native-image/` generated mechanically via the official GraalVM tracing agent (`tools/gen-graal-config.clj` exercising `spec/fixtures/` plus error, `recover`, `pairs`, and `synth` paths).

`packages.<system>.citena-graal` is exposed only when `!(stdenv.hostPlatform.isDarwin && stdenv.hostPlatform.isx86_64)` because GraalVM 25 dropped Intel macOS while `nix-systems/default` includes `x86_64-darwin`.
Every runtime variant supported on the host platform is verified by an explicit `checks.<system>.conformance-<variant>` derivation invoking `test/citena/conformance_test.clj --bin ${pkg}/bin/citena` with no ambient environment variables.

- **Rejected — exposing `citena-graal` unconditionally across `nix-systems/default`:** breaks `nix eval --all-systems` on `x86_64-darwin` where GraalVM 25 is unavailable.
- **Rejected — hand-maintaining `resources/META-INF/native-image/` reflection metadata:** drifts silently as Clojure dependencies evolve compared with regenerating metadata mechanically via the GraalVM tracing agent.
- **Rejected — maintaining a zero-`:deps` Babashka copy of core namespaces:** duplicates engine logic and drops JVM library parity (`commonmark-java`, `org.jsoup/jsoup`, `clj-yaml`, Malli).

## 2. JDK 25 Project Leyden AOT cache training and macOS ASLR caveat

`citena-leyden` installs the timestamp-normalized uberjar to `$out/share/java/citena.jar` first, then trains `-XX:AOTCacheOutput=$out/share/java/citena.aot` against that exact `$out` jar path with pinned GC, heap, and tiered-compilation flags over a representative `spec/fixtures/` `verify` run so runtime paths match byte-for-byte.
The runtime wrapper invokes `-XX:AOTCache=$out/share/java/citena.aot` with identical JVM flags, and `checks.<system>.conformance-leyden` verifies execution under `-XX:AOTMode=on` so any cache invalidation fails loudly instead of silently falling back under default `-XX:AOTMode=auto`.

OpenJDK 25.0.5.1 HotSpot's `early_serialized_data` table still exhibits macOS ASLR pointer-order variance during `AOTMode=create`, so bit-for-bit `nix build --rebuild` cannot be guaranteed on `aarch64-darwin` even though `citena.aotconf` is deterministic and `$out` self-references are eliminated.

- **Rejected — training `-XX:AOTCacheOutput` against a temporary build-directory jar before copying to `$out`:** classpath or jar-timestamp mismatches silently disable the AOT cache under default `-XX:AOTMode=auto`.
- **Rejected — packaging classic AppCDS (`-XX:SharedArchiveFile`):** superseded in JDK 25 by Project Leyden's unified `-XX:AOTCache` workflow (JEP 483 / 514).

## 3. Devshell closure isolation

`devShells.<system>.default` includes zero compiled `citena-*` package derivations.
Sorted `build` (`build-jvm`, `build-tiered1`, `build-custom-jdk`, `build-leyden`, `build-graal`, `build-all`, `gen-graal-config`) and `bench` commands pass flake attribute strings (never derivations) to `nix build`, `nix path-info`, and `tools/` scripts so `nix develop` and `direnv` remain instant and never trigger uberjar, Leyden, or GraalVM builds on shell entry.

- **Rejected — putting compiled `citena-*` packages into `devShells.<system>.default` `packages`:** forces slow uberjar and `native-image` rebuilds whenever `direnv` reloads after editing a single source file.

## 4. Delegated benchmarking, historical `git-perf` stats, and deterministic `$out`

Generic benchmarking, Nix evaluation profiling, commit-linked metric storage, and Kaocha JUnit reporting are delegated to shared flake modules rather than duplicated in local scripts:

- **`nhooey/nix-perf` (`inputs.nix-perf.flakeModules.default` in `dev/flake-module.nix`):** provides `bench-variants` (`hyperfine` startup and fixture-run comparison across `clojure -M` and built runtime variants plus `nix path-info --json -S` closure sizes), `bench-build` (`nix-fast-build` per-derivation eval and build timing), `bench-eval-flamegraph` (`nix eval --no-eval-cache --eval-profiler flamegraph` rendered via `inferno-flamegraph`), and `kaihowl/git-perf` (`perf-record`, `perf-audit`, `perf-report`, `perf-sync` storing metrics in `refs/notes/perf-v3` without rewriting commit hashes).
- **`nhooey/clojure-repl-nix` (`clojureRepl.junit` in `dev/flake-module.nix`):** provides `tests-junit` wrapping `lambdaisland/kaocha-junit-xml`, invoked by `perf-record` to import suite and per-test durations via `git perf import junit`.
- **Zero tracked-file or `$out` timing writes:** `bench-*`, `tests-junit`, and `perf-*` write ephemeral outputs only into per-run `mktemp -d` or `${XDG_CACHE_HOME:-$HOME/.cache}/citena/` directories (never predictable `/tmp/citena-*` paths, tracked files, or Nix `$out`), while `nix flake check` prints Kaocha `:profiling` summaries only to stdout for `nix log`.

- **Rejected — bespoke statistical harnesses, custom time-series databases, or vendored `git-perf` wrappers:** duplicates upstream maintenance already owned by `nhooey/nix-perf`, `nhooey/clojure-repl-nix`, `hyperfine`, `nix-fast-build`, and `kaihowl/git-perf`.
- **Rejected — nanosecond `criterium` loop micro-benchmarks:** CLI cold startup dominates real `citena` user latency; macro startup and build benchmarks measure the actual bottleneck.
- **Rejected — requiring an external SaaS server or Docker database for local benchmark tracking:** `git-perf` attaches metrics directly to `git notes` (`refs/notes/perf-v3`) with zero server infrastructure while leaving CI services such as `bencher-cli` optional.
