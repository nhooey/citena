---
state: implemented
needs:
  - multi-runtime-nix-packages
touches:
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
---

# Startup and build benchmarking

## Observed state

No reproducible startup comparison, Nix evaluation/build duration profiler, or closure-size matrix exists in the repository.

## Desired state

- `dev/flake-module.nix` imports `github:nhooey/nix-perf` (`inputs.nix-perf.flakeModules.default`) and enables `nixPerf` with `devShell.name = "default"`, exposing a sorted `bench` command category writing all ephemeral reports into a per-run directory under `${XDG_CACHE_HOME:-$HOME/.cache}/citena/bench/<run-id>/` (never predictable `/tmp/citena-*` filenames and zero `citena-*` derivations in `devShells.<system>.default`):
  - **`bench-variants`:** runs `hyperfine` (`--warmup`, `--export-json`, `--export-markdown`) comparing `clojure -M` (`extraRunners.clojure-m`), `citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, and (on supported platforms) `citena-graal` across `--help`, `verify`, and `build` on `spec/fixtures/`, alongside `nix path-info --json -S` closure sizes.
  - **`bench-build`:** runs `nix-fast-build --no-nom --eval-workers 2 --eval-max-memory-size 2048 --result-file <run-dir>/nfb.json` across `packages.<system>.*` and `checks.<system>.*` (following `nix-flakes` three-layer profiling), ranking `EVAL` and `BUILD` durations and `cacheStatus` via `jq`.
  - **`bench-eval-flamegraph`:** runs `nix eval --no-eval-cache --eval-profiler flamegraph` and renders `<run-dir>/eval.svg` via `inferno-flamegraph`.
- No custom statistical harness, local duplicated benchmark scripts, or `criterium` loop suite is introduced; `nhooey/nix-perf`, `hyperfine`, and `nix-fast-build` own statistical analysis and timing capture.

## Transition

- Add `nix-perf` (`github:nhooey/nix-perf`) to `dev/flake.nix` with `inputs.nixpkgs.follows = "dev-nixpkgs"`.
- Import `inputs.nix-perf.flakeModules.default` in `dev/flake-module.nix` and configure `nixPerf.bench.variants` with flake attribute strings (never derivations), `extraRunners.clojure-m`, and `spec/fixtures/` workloads.
- Verify `bench-variants`, `bench-build`, and `bench-eval-flamegraph` locally inside `nix develop` with zero `citena-*` package derivations in `devShells.<system>.default`.
