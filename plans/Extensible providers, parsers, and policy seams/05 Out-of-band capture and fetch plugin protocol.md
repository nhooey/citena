---
state: implemented
needs:
  - canonical-source-providers-and-execution-attestation
  - layered-url-pattern-routing-configuration
touches:
  - resources/citena/defaults.yaml
  - src/citena/defaults.clj
  - src/citena/shell/proc.clj
  - src/citena/shell/synth_cmd.clj
  - src/citena/shell/capture_cmd.clj
  - src/citena/shell/fs.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/capture_cmd_test.clj
  - test/citena/cli_test.clj
observed-commit: 0c1ffc2
---

# Out-of-band capture and fetch plugin protocol

## Observed state

`src/citena/shell/synth_cmd.clj` implements hardened argv-only subprocess execution for `citena synth`, while `citena` has no out-of-band capture plugin protocol or CLI command (`citena capture` / `citena pin --url`) to fetch routed URLs into vendored canonical snapshots and structured witness metadata.
Users must script `git`, `gh`, `curl`, and snapshot hashing manually outside `citena` before running `citena pin` or `citena verify`.

## Desired state

- Out-of-band capture stays strictly isolated from offline verification: `verify`, `drift`, `recover`, `compose`, `build`, `pairs`, `provenance`, and default `citena pin` never invoke capture plugins or perform network I/O.
- `src/citena/shell/capture_cmd.clj` implements a hardened argv-only capture plugin protocol mirroring `src/citena/shell/synth_cmd.clj`:
  - Resolves target URLs through `citena.routes/match-url` into `{:provider :params :target :presentation_url}`, then looks up the allowlisted capture `argv` vector for `:provider` strictly from Nix wrappers, explicit CLI `--capture-cmd <provider>=<argv>` flags, or user-owned `$XDG_CONFIG_HOME/citena/config.yaml`—never from untrusted project manifests (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`), failing closed with `:capture/untrusted-command` if a project file tries to declare capture executables.
  - Invokes capture executables strictly via `ProcessBuilder` `argv` vectors (never `sh -c`), passing canonical JSON `{protocol_version, provider, route_id, url, presentation_url, params, target}` on stdin, scrubbing the environment to `default-env-allowlist` plus explicitly user-configured SecretSpec/auth variable names, enforcing `capture.timeout_seconds` and `capture.max_stdout_bytes` from `resources/citena/defaults.yaml`, and terminating the full process tree on timeout or overflow.
  - Expects a closed wire JSON response `{payload_utf8 | payload_base64, format, suggested_rel_path, witness, attestation?, presentation_url?, etag?, last_modified?}` validated locally by `capture_cmd`'s closed Malli wire schema, constructs and validates the resulting `:citena/SourceEntry` (including `:citena/Witness` and optional `:citena/Attestation`) against `citena.schema`, computes exact `snapshot_sha256` (`citena.hash`), and rejects path escapes or oversized payloads before writing any bytes.
- `src/citena/cli.clj` exposes two explicit, AOT-safe capture entry points (with zero `requiring-resolve` and `babashka.cli/format-opts` help):
  - `citena capture <url> --out-dir <dir> [--source-id <id>] [--format yaml|json|human]`: routes `<url>`, invokes the allowlisted capture plugin, atomically writes the vendored canonical snapshot strictly inside `--out-dir` (via `citena.shell.sources` containment), and emits a schema-validated YAML 1.2 or JSON `SourceEntry` snippet (carrying canonical witness fields, `presentation_url`, `snapshot_sha256`, and any `attestation`) to stdout.
  - `citena pin --url <url> --out-dir <dir> [...]`: runs the identical out-of-band capture step to vendor the canonical snapshot first, then delegates straight into pure offline `citena.pin` over the captured bytes to emit a round-trip `:fresh`-verified citation snippet.
- `spec/SPEC.md` and `spec/fixtures/` specify the capture plugin stdin/stdout JSON contract, allowlist trust rules, and offline stub-plugin conformance tests (`case.yaml`) requiring zero network access in CI.

### Check

- Unit and CLI tests in `test/citena/capture_cmd_test.clj` and `test/citena/cli_test.clj` using local stub capture binaries confirm:
  - `citena capture` and `citena pin --url` route URLs across layered routes, invoke stub argv-only capture plugins, write canonical snapshots atomically under containment, preserve `presentation_url` without HTML scraping, attach `attestation` metadata, and emit `:citena/SourceEntry` / `:citena/Citation` snippets that pass offline `citena verify`.
  - Project manifests declaring capture commands fail closed with exit `2` (`:capture/untrusted-command`); non-allowlisted environment variables are scrubbed; timeouts, stdout overflow, invalid JSON responses, and `..` `suggested_rel_path` escapes fail closed with zero partial files written.
  - Offline commands (`verify`, `drift`, `recover`, `build`, `pin` without `--url`) never execute capture plugins even when user capture config is present.
- `nix flake check` passes offline with stub-plugin capture conformance fixtures and zero network access.

## Transition

1. Settle the capture command discovery and trust boundary in [`_1-decisions.md`](_1-decisions.md#out-of-band-capture-trust-boundary).
2. Add closed `capture` timeout and byte-limit defaults to `resources/citena/defaults.yaml` and `src/citena/defaults.clj` (rejecting executable commands in project overrides).
3. Implement `src/citena/shell/capture_cmd.clj` over the shared `src/citena/shell/proc.clj` subprocess-isolation helpers extracted from `src/citena/shell/synth_cmd.clj` (extracting them first if `02` has not yet landed).
4. Wire AOT-safe `citena capture` and `citena pin --url` in `src/citena/cli.clj` using atomic contained writes in `src/citena/shell/fs.clj`.
5. Add offline stub-plugin tests (`test/citena/capture_cmd_test.clj`, `test/citena/cli_test.clj`), conformance fixtures under `spec/fixtures/`, and wire-protocol documentation in `spec/SPEC.md`.
