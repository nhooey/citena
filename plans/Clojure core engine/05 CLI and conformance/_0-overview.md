---
state: implemented
needs:
  - public-clojure-library-facade
  - thin-cli-shell-and-source-resolution
  - language-agnostic-conformance-suite
---

# CLI and conformance

## Observed state

No public Clojure library facade (`citena.api`), hardened offline CLI shell (`citena.cli`), base `clj-nix` package output, or language-agnostic specification and conformance fixture suite (`spec/`) exists in the repository.

## Non-goals

- Alternative runtime packages (`TieredStopAtLevel=1`, `customJdk`, JDK Leyden AOT cache, GraalVM `native-image`), `hyperfine`/`nix-fast-build` benchmarking, and `git-perf` historical statistics belong to [Runtime packaging and benchmarking](../../Runtime%20packaging%20and%20benchmarking/_0-overview.md).
- Skill-specific CLI subcommands (`ablation`, `skill-init`, `nix-lint-emit`) belong to `agent-skills-citena`.

## Rabbit holes

> [!WARNING]
> Keep `spec/fixtures/` strictly in standalone tracked files (never inline heredoc strings inside `.clj` test files), verify container-span parity against a minimal Rust `pulldown-cmark` oracle before freezing fixtures, and pass alternate binaries into conformance checks via explicit Nix check arguments rather than ambient environment variables.

- Do not use dynamic `requiring-resolve` in `citena.cli`, because it breaks GraalVM `native-image`'s closed-world analysis when [Runtime packaging and benchmarking](../../Runtime%20packaging%20and%20benchmarking/_0-overview.md) builds `citena-graal`.
- Do not let `citena verify` or `citena build` open network sockets, consult wall-clock time without explicit `--as-of`, read paths outside `--source`, write outside `--out`, or execute shell commands read from untrusted project manifests.

## Subsystem contract

`05 CLI and conformance` wraps the pure core in a deep Clojure library facade (`citena.api`), adds a hardened thin `babashka/cli` shell packaged as `packages.<system>.citena` via `clj-nix` alongside `packages.<system>.schemas` export-parity checks, and locks down the entire cross-language contract in `spec/SPEC.md` and `spec/fixtures/`.

## Desired state

- `citena.api` provides the single stable, deep public Clojure library interface (`load-project`, `verify`, `drift`, `recover`, `compose`, `build`, `synth-plan`, `synth-lock`, `provenance`, `pairs`, `export-schemas`) with full extension seams (`:leaf-handlers`, `:node-classifier`, `:primary-output`, `:projectors`, `:ledger-detail-schemas`, `:as-of`, `:show-private`, `:synthesizer`, `:source-store`).
- `citena.cli` provides a hardened, static AOT-safe offline CLI (`verify`, `build`, `drift`, `recover`, `synth`, `pairs`, `provenance`, `schema export`) packaged as `packages.<system>.citena` / `default` (`citena-jvm`, `jdkRunner = pinnedJdk`), enforcing path/symlink containment, atomic writes, argv-only non-manifest synthesis execution, a documented exit-code truth table, and byte-for-byte parity between `citena schema export` and the authoritative `packages.<system>.schemas` flake artifact (`citations.schema.json`, `sources.schema.json`, `ledger.schema.json`, plus IR, drift-report, `synth.lock.json`, and `PROVENANCE.json` schemas).
- `spec/SPEC.md` and `spec/fixtures/` specify every normative algorithm and wire format, verified inside `nix flake check` by Kaocha and cross-checked against a minimal Rust `pulldown-cmark` container-span parity oracle.

### Check

- Downstream Clojure tests can invoke every operation in `citena.api` completely in memory with zero disk or network I/O, including mock `agent-skills-citena` `:leaf-handlers`, `:node-classifier`, `:primary-output`, and `:as-of` extensions.
- Security tests verify `--source` symlink/path escape rejection, `--out` escape rejection and atomic writes, and argv-only non-manifest `citena synth --cmd` timeout and env scrubbing.
- `test/citena/conformance_test.clj` runs every fixture under `spec/fixtures/` inside `nix flake check` with 100% pass rate against both in-process `citena.api` and the built `packages.<system>.citena` binary.
