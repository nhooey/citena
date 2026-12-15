---
state: proposed
needs:
  - startup-and-build-benchmarking
touches:
  - flake.nix
  - flake.lock
  - nix/git-perf.nix
  - tools/record-stats.clj
  - tools/stats-report.sh
  - tests.edn
---

# Historical build and test stats

## Observed state

Test timings and build or startup benchmarks are ephemeral terminal output with no commit-linked historical record, regression auditing, or trend visualization over time, and `pkgs.git-perf` does not exist in `nixpkgs`.

## Desired state

- `nix/git-perf.nix` packages **`kaihowl/git-perf`** cleanly from a pinned `git-perf-src` flake input (`flake = false`) using `pkgs.rustPlatform.buildRustPackage` and exposes it inside `devshells.default.packages` (never assuming `pkgs.git-perf` in `nixpkgs`).
- Historical tracking pairs `git-perf` (`git notes` under `refs/notes/perf-v3`, zero external server and zero commit-hash rewrites) with **`lambdaisland/kaocha`** (`:kaocha.plugin/profiling` + `lambdaisland/kaocha-junit-xml`):
  - **Test suite and per-test statistics:** Kaocha writes JUnit XML with `:profiling` durations into a per-run directory under `${XDG_CACHE_HOME:-$HOME/.cache}/citena/stats/<run-id>/junit.xml` (never inside Nix `$out`), and `git perf import junit` imports suite and individual test-case durations directly into the current commit's `git-perf` note.
  - **Build, closure, and startup statistics:** a thin standalone Babashka adapter (`tools/record-stats.clj`) reads `<run-dir>/hyperfine.json`, `<run-dir>/nfb.json`, and `nix path-info -S` outputs and forwards canonical metric names (`cli.<variant>.verify_ms`, `cli.<variant>.help_ms`, `build.<attr>.duration_s`, `closure.<variant>.bytes`) straight into `git perf add` with zero bespoke storage or statistical code.
  - **Regression auditing and trend reports:** `git perf audit` flags statistically significant regressions against historical commit baselines, and `git perf report` renders self-contained HTML trend charts into `<run-dir>/perf-report.html`.
- `devshells.default` exposes a sorted `stats` command category (`stats-record`, `stats-audit`, `stats-report`, `stats-sync` for opt-in fetch/push of `refs/notes/perf-v3`).
- `nix flake check` keeps `$out` strictly deterministic (printing Kaocha `:profiling` summaries only to stdout for `nix log`, never writing JUnit XML or timestamps to `$out`).

## Transition

- Add the pinned `git-perf-src` (`github:kaihowl/git-perf`, `flake = false`) input to `flake.nix` and create `nix/git-perf.nix` using `pkgs.rustPlatform.buildRustPackage`.
- Configure `tests.edn` with `:kaocha.plugin/profiling` (always on for stdout timing) and a CLI flag / profile toggle enabling `:kaocha.plugin/junit-xml` targeting the caller's per-run output path.
- Write `tools/record-stats.clj` and `tools/stats-report.sh` and wire `stats-record`, `stats-audit`, `stats-report`, and `stats-sync` under `category = "stats"` in `flake.nix`.
- Verify end-to-end recording, `git perf audit`, and `git perf report` locally without modifying tracked files or Nix `$out` determinism.
