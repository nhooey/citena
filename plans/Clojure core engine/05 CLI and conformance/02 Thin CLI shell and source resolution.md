---
state: implemented
needs:
  - public-clojure-library-facade
touches:
  - flake.nix
  - src/citena/cli.clj
  - src/citena/shell/fs.clj
  - src/citena/shell/sources.clj
  - src/citena/shell/synth_cmd.clj
  - test/citena/cli_test.clj
---

# Thin CLI shell and source resolution

## Observed state

No executable CLI entrypoint, hardened `--source` filesystem store, atomic artifact writer, or base `clj-nix` package output exists in the repository.

## Desired state

- `src/citena/shell/sources.clj` resolves `--source ID=PATH` directories (and Nix store paths) into a read-only `:source-store` adapter enforcing strict path and symlink containment:
  - Rejects absolute paths, `..` traversal segments, and `NUL` bytes in manifest/citation paths.
  - Resolves symlinks with `Path.toRealPath()` and rejects any target escaping the canonical `--source` root (while permitting symlinks whose resolved targets remain inside the root or declared read-only Nix store paths).
- `src/citena/shell/fs.clj` reads project YAML/JSON files strictly via `citena.yaml`/`cheshire` and writes emitted `{relative-path -> utf8-content}` maps safely:
  - Rejects any target path that is absolute, contains `..`, or traverses a pre-existing symlink escaping `--out DIR`.
  - Writes changed files atomically via a temporary file in the target directory followed by `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` without rewriting unchanged files.
- `src/citena/shell/synth_cmd.clj` implements the out-of-band external synthesizer adapter safely:
  - Accepts command specification strictly via explicit CLI argv (`--cmd`) or user-level config, never from untrusted project manifests.
  - Executes via `ProcessBuilder` argv vector (never `sh -c`), scrubs unrelated environment variables (passing only an explicit allowlist), and enforces configurable timeouts and stdout byte limits from `resources/citena/defaults.yaml`.
- `src/citena/cli.clj` (`:main` namespace) parses arguments declaratively via `babashka/cli` using static AOT-safe `:require` dispatch (no dynamic `requiring-resolve`, keeping GraalVM `native-image` compatibility intact) and aligns subcommands and flags with `agent-skills-citena`:
  - `citena verify [--source ID=PATH]... [--as-of ISO] [--strict] [--show-private] [--format human|json]`
  - `citena build [--out DIR] [--source ID=PATH]... [--as-of ISO] [--check]`
  - `citena drift [--source ID=PATH]... [--show-private] [--format human|json]`
  - `citena recover [--source ID=PATH]... [--show-private] [--format human|json]`
  - `citena synth [--check | --write] [--node ID]... [--cmd ARGV...]`
  - `citena pairs [--source ID=PATH]... [--show-private] [--format human|json]`
  - `citena provenance [--query clusters|frontier|blast-radius] [--target ID] [--show-private] [--format human|json]`
  - `citena schema export [--out DIR]` (emitting the authoritative offline Draft 2020-12 schema set: `citations.schema.json`, `sources.schema.json`, `ledger.schema.json`, plus IR, drift-report, `synth.lock.json`, and `PROVENANCE.json` schemas)
- Exit codes follow an explicit `(outcome, --strict) -> exit-code` contract:
  - **`0`:** fresh, `ambient-update`, or non-strict `context-drift` / `:watch` gap / `inconclusive` ledger row.
  - **`1`:** `quote-drift`, stale/missing/corrupt `synth.lock.json`, broken graph/cycle, `changed` or expired observation ledger, or `--strict`-escalated `context-drift`, `:watch` gap, or `inconclusive` ledger row.
  - **`2`:** CLI usage error, YAML/JSON schema validation failure, I/O error, or path/symlink containment violation.
- `flake.nix` exposes `packages.<system>.citena-jvm` built via `clj-nix.lib.mkCljApp` (`jdkRunner = pinnedJdk`, `nativeImage.enable = false`, `customJdk.enable = false`) and aliases `packages.<system>.citena` and `packages.<system>.default` to `citena-jvm` (keeping `devShells.default` free of the built package).
- `flake.nix` publishes the complete canonical offline Draft 2020-12 schema bundle (`schemas/citations.schema.json`, `schemas/sources.schema.json`, `schemas/ledger.schema.json`, plus IR, drift-report, `synth.lock.json`, and `PROVENANCE.json` schemas) as `packages.<system>.schemas` and verifies in `checks.<system>` that `citena schema export` reproduces `schemas/` and `packages.<system>.schemas` byte-for-byte so downstream clients—including data-only repositories like `agent-harness-specs` and Clojure clients like `agent-skills-citena`—consume `citena`'s canonical schemas directly rather than maintaining parallel hand-written copies.
- `test/citena/cli_test.clj` tests every subcommand, exit code (`--strict` vs default), JSON output, `schema export` parity, `--source` symlink/traversal rejection, `--out` escape rejection and atomic writes, and `synth_cmd` argv/timeout/env-scrubbing behavior.

## Transition

- Implement `citena.shell.sources`, `citena.shell.fs`, and `citena.shell.synth-cmd` with containment, atomic-write, and process-safety invariants.
- Implement `src/citena/cli.clj` using `babashka/cli` and static AOT-safe dispatch.
- Wire `packages.<system>.citena-jvm`, `packages.<system>.citena`, `packages.<system>.default`, and the `packages.<system>.schemas` vs. `citena schema export` parity check in `flake.nix` (`jdkRunner = pinnedJdk`), and add CLI integration and security tests in `test/citena/cli_test.clj`.
