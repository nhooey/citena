---
state: implemented
needs:
  - startup-and-build-benchmarking
touches:
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
---

# Historical build and test stats

## Observed state

Test timings and build or startup benchmarks are ephemeral terminal output with no commit-linked historical record, regression auditing, or trend visualization over time, and `pkgs.git-perf` does not exist in `nixpkgs`.

## Desired state

- `github:nhooey/nix-perf` (`nixPerf.gitPerf.enable = true`) provides **`kaihowl/git-perf`** (preferring `pkgs.git-perf` when present in `nixpkgs`) and wires `perf-record`, `perf-audit`, `perf-report`, and `perf-sync` into `devshells.default` without duplicating local packaging or wrapper scripts.
- Historical tracking pairs `git-perf` (`git notes` under `refs/notes/perf-v3`, zero external server and zero commit-hash rewrites) with **`lambdaisland/kaocha`** (`:kaocha.plugin/profiling` + `lambdaisland/kaocha-junit-xml`) via `github:nhooey/clojure-repl-nix` (`clojureRepl.junit = { enable = true; projectName = "citena"; };`):
  - **Test suite and per-test statistics:** `tests-junit` runs Kaocha with `kaocha.plugin/junit-xml` writing into `${XDG_CACHE_HOME:-$HOME/.cache}/citena/junit/<run>/junit.xml` (or `--out <path>`, never inside Nix `$out`), and `perf-record` invokes `tests-junit --out <path>`, normalizes the XML, and imports suite and individual test-case durations via `git perf import junit`.
  - **Build, closure, and startup statistics:** `perf-record` reads `<run-dir>/hyperfine-*.json`, `<run-dir>/nfb.json`, and `<run-dir>/closures.json` via `jq` and forwards canonical metric names (`cli.<variant>.<workload>_ms`, `build.<attr>.duration_s`, `closure.<variant>.bytes`) straight into `git perf add` with zero bespoke storage or statistical code.
  - **Regression auditing and trend reports:** `perf-audit` runs `git perf audit` to flag statistically significant regressions against historical commit baselines, and `perf-report` runs `git perf report` to render self-contained HTML trend charts into `${XDG_CACHE_HOME:-$HOME/.cache}/citena/stats/<run-id>/perf-report.html`.
- `devshells.default` exposes a sorted `perf` command category (`perf-record`, `perf-audit`, `perf-report`, `perf-sync` for opt-in fetch/push of `refs/notes/perf-v3`) alongside `tests-junit` under `dev`.
- `nix flake check` keeps `$out` strictly deterministic (printing Kaocha `:profiling` summaries only to stdout for `nix log`, never writing JUnit XML or timestamps to `$out`).

## Transition

- Enable `clojureRepl.junit = { enable = true; projectName = "citena"; };` in `dev/flake-module.nix` (updating `clojure-repl-nix` in `dev/flake.lock`).
- Enable `nixPerf.gitPerf = { enable = true; junit.command = "tests-junit"; };` in `dev/flake-module.nix` using `github:nhooey/nix-perf`.
- Verify `tests-junit`, `perf-record`, `perf-audit`, and `perf-report` end-to-end inside `nix develop` without modifying tracked files or Nix `$out` determinism.
