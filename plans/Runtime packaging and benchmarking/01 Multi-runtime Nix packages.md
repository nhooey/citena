---
state: implemented
touches:
  - flake.nix
  - dev/flake-module.nix
  - resources/META-INF/native-image/
  - tools/build-all.clj
  - tools/build-leyden
  - tools/check-conformance-cli
  - tools/gen-graal-config.clj
  - tools/stage-leyden-jar
---

# Multi-runtime Nix packages

## Observed state

Only the base `packages.<system>.citena-jvm` (aliased to `citena` and `default`) exists in `flake.nix`.
No `TieredStopAtLevel=1`, `customJdk`, JDK 25 Leyden AOT cache, or GraalVM `native-image` packages or `build-*` devshell commands exist.

## Desired state

- `flake.nix` defines reproducible `packages.<system>.*` derivations built on `jlesquembre/clj-nix` (`mkCljApp` with explicit `jdkRunner = pinnedJdk` and `customJdk.jdkBase = pinnedJdk`) and OpenJDK 25 tooling:
  - **`citena-jvm`:** base AOT uberjar (`nativeImage.enable = false`, `customJdk.enable = false`, `jdkRunner = pinnedJdk`).
  - **`citena-jvm-tiered1`:** AOT uberjar wrapped with `java-opts = [ "-XX:TieredStopAtLevel=1" ]` to skip C2 JIT warmup on short CLI invocations.
  - **`citena-custom-jdk`:** `clj-nix.lib.mkCljApp` with `customJdk.enable = true` and `customJdk.jdkBase = pinnedJdk` (`jlink`-trimmed minimal JRE closure).
  - **`citena-leyden`:** JDK 25 Project Leyden AOT cache derivation (JEP 483 / 514):
    - Installs the timestamp-normalized uberjar to `$out/share/java/citena.jar` first, then trains `-XX:AOTCacheOutput=$out/share/java/citena.aot` against that exact `$out` jar path with pinned GC/heap/tiered flags over a representative `spec/fixtures/` `verify` run so runtime paths match byte-for-byte.
    - Launches with `-XX:AOTCache=$out/share/java/citena.aot` using identical JVM flags and is verified under `-XX:AOTMode=on` in `checks.<system>` (failing loudly on cache invalidation).
    - Upstream caveat: OpenJDK 25.0.5.1 HotSpot's `early_serialized_data` table still exhibits macOS ASLR pointer-order variance during `AOTMode=create`, so bit-for-bit `nix build --rebuild` cannot be guaranteed on `aarch64-darwin` even though `citena.aotconf` is deterministic and `$out` self-references are eliminated.
  - **`citena-graal` (platform-gated):** `clj-nix.lib.mkCljApp` with `nativeImage.enable = true`, exposed only when `!(stdenv.hostPlatform.isDarwin && stdenv.hostPlatform.isx86_64)` because GraalVM 25 dropped Intel macOS; consumes `resources/META-INF/native-image/` generated mechanically via the official GraalVM tracing agent (`tools/gen-graal-config.clj` exercising `spec/fixtures/` plus error, `recover`, `pairs`, and `synth` paths).
- Each supported variant is wired into an explicit `checks.<system>.conformance-<variant>` derivation invoking `test/citena/conformance_test.clj --bin ${pkg}/bin/citena` (no ambient environment variables).
- `devshells.default` exposes a sorted `build` command category (`build-jvm`, `build-tiered1`, `build-custom-jdk`, `build-leyden`, `build-graal`, `build-all`, `gen-graal-config`) invoking `nix build` / `tools/` scripts without adding compiled packages to the devshell closure.

## Transition

- Add `tools/gen-graal-config.clj` and `tools/build-all.clj` (run via `bb`) and capture `resources/META-INF/native-image/` over the full conformance, error, recovery, and synthesis paths.
- Add `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, and platform-gated `citena-graal` packages plus explicit `checks.<system>.conformance-*` derivations and `build-*` devshell commands to `flake.nix`.
- Verify `nix flake check`, `nix build --check .#citena-leyden`, and `nix eval` across `nix-systems/default`.
