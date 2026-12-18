---
state: proposed
needs:
  - multi-runtime-nix-packages
touches:
  - flake.nix
  - tools/bench-variants.clj
  - tools/bench-build.clj
  - tools/bench-eval-flamegraph.sh
---

# Startup and build benchmarking

## Observed state

No reproducible startup comparison, Nix evaluation/build duration profiler, or closure-size matrix exists in the repository.

## Desired state

- `devshells.default` adds off-the-shelf upstream profiling tools (`pkgs.hyperfine`, `pkgs.nix-fast-build`, `pkgs.flamegraph`) and exposes a sorted `bench` command category writing all ephemeral reports into a per-run directory under `${XDG_CACHE_HOME:-$HOME/.cache}/citena/bench/<run-id>/` (or `mktemp -d`, never predictable `/tmp/citena-*` filenames):
  - **`bench-variants` (`tools/bench-variants.clj`):** runs `hyperfine` (`--warmup`, `--export-json`, `--export-markdown`) comparing `clojure -M` (uncompiled), `citena-jvm`, `citena-jvm-tiered1`, `citena-custom-jdk`, `citena-leyden`, and (on supported platforms) `citena-graal` across `--help`, `verify`, and `build` on `spec/fixtures/`, alongside `nix path-info -Sh` and raw-byte `-S` closure sizes.
  - **`bench-build` (`tools/bench-build.clj`):** runs `nix-fast-build --no-nom --eval-workers 2 --eval-max-memory-size 2048 --result-file <run-dir>/nfb.json` across `packages.<system>.*` and `checks.<system>.*` (following `nix-flakes` three-layer profiling), ranking `EVAL` and `BUILD` durations and `cacheStatus` via `jq`.
  - **`bench-eval-flamegraph` (`tools/bench-eval-flamegraph.sh`):** runs `nix eval --no-eval-cache --eval-profiler flamegraph` and pipes into `flamegraph.pl` (`pkgs.flamegraph`) writing `<run-dir>/eval.svg`.
- No custom statistical harness or `criterium` loop suite is introduced; `hyperfine` and `nix-fast-build` own statistical analysis and timing capture.

## Transition

- Add `pkgs.hyperfine`, `pkgs.nix-fast-build`, and `pkgs.flamegraph` to `devshells.default.packages` in `flake.nix`.
- Author standalone scripts `tools/bench-variants.clj`, `tools/bench-build.clj`, and `tools/bench-eval-flamegraph.sh` writing strictly into per-run cache/temp directories.
- Wire `bench-variants`, `bench-build`, and `bench-eval-flamegraph` under `category = "bench"` in `flake.nix` and run each command locally inside `nix develop`.
