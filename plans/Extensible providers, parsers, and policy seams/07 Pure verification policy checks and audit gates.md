---
state: implemented
needs:
  - canonical-source-providers-and-execution-attestation
touches:
  - resources/citena/defaults.yaml
  - src/citena/defaults.clj
  - src/citena/schema.clj
  - src/citena/policy.clj
  - src/citena/graph.clj
  - src/citena/api.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/policy_test.clj
  - test/citena/api_test.clj
  - test/citena/cli_test.clj
  - test/fixtures/schemas/
observed-commit: 0c1ffc2
---

# Pure verification policy checks and audit gates

## Observed state

`src/citena/api.clj` (`verify`) evaluates `--public-only` (`graph/check-public-only`) as an early short-circuit before drift and unused-witness checks, and provides no pure extension hook for domain audit rules or declarative `citena.yaml` policy gates such as `min_attestation`.
Adding new repository audit requirements therefore requires ad-hoc CLI flags and duplicated JSON/human/exit-code plumbing.

## Desired state

- `src/citena/policy.clj` implements a pure, read-only verification policy engine operating strictly after core schema validation, graph cycle checks, 4-state + `:unanchored` drift evaluation, synthesis lock verification, and ledger evaluation:
  - Accepts caller-supplied `:policy-checks` on `citena.api/verify` where each check is a pure function `(fn [graph drift-report ledger-report opts] → [{:code :severity :message :path}])` (with optional `:details`, immutable `:synth`, `:unused-witnesses`, `:config`, and `:strict?` passed in `opts`) returning closed `:citena/PolicyFinding` maps (`:severity` in `#{:error :warning :info}`, qualified `:code`, non-empty `:message`, optional `:path` vector).
  - Compiles declarative `policy:` configuration in `resources/citena/defaults.yaml` and project `citena.yaml` into built-in policy checks executed through the exact same pipeline:
    - `require_public`: rejects `local_file` and non-public (`private: true`, `copyrighted: true`, or non-`public` `:visibility`) witnesses (`:policy/non-public-witness`, `:error`), unifying CLI `--public-only`.
    - `min_attestation`: enforces an ordered attestation floor (`local_claimed < local_reproducible < ci_logged < ci_signed`) on execution-backed witnesses (`ci_run`, `code_experiment`, `experiment`, `local_cli`), emitting `:policy/attestation-below-minimum` findings at configured severity (`:error` by default).
    - `forbid_unused_witnesses`: surfaces unused witnesses (`:policy/unused-witness`) as `:warning` by default (escalated to failure under `--strict`) or `:error` when `forbid_unused_witnesses: true`.
- Every finding emitted by built-in gates or custom `:policy-checks` is validated against `:citena/PolicyFinding`, scrubbed unconditionally through `citena.privacy` (unless `:show-private true`), sorted deterministically by `[:severity :code :path :message]`, and returned under `:policy_findings` in `citena.api/verify` and `citena verify --format json|human` with unified exit-code semantics:
  - Any `:error` finding sets `:passed? false` and CLI exit code `1`.
  - Any `:warning` finding reports cleanly at exit code `0` in default mode and escalates to exit code `1` under `--strict`.
  - `:info` findings never fail verification.
- Non-pluggable core invariants remain strictly unreachable from `:policy-checks`: policy functions receive immutable read-only verification outputs and can never override `citena.hash` digests, alter `citena.drift/classification-table` statuses, disable `citena.privacy` redaction, or waive `citena.graph` cycle or schema errors.
- `src/citena/schema.clj` defines closed `:citena/PolicyFinding`, `:citena/PolicySeverity`, and `:citena/PolicyConfig` schemas exported via Nix-generated `packages.<system>.schemas`, and `spec/SPEC.md` + `spec/fixtures/` specify the policy gate contract and conformance cases (`case.yaml`).

### Check

- Unit and property tests in `test/citena/policy_test.clj`, `test/citena/api_test.clj`, and `test/citena/cli_test.clj` confirm:
  - Built-in declarative `citena.yaml` gates (`require_public`, `min_attestation: ci_logged`, `forbid_unused_witnesses`) and CLI `--public-only` produce unified `:policy_findings` in JSON and human output with exact exit codes (`0` vs `1` across default and `--strict`).
  - Custom `:policy-checks` returning `:error`, `:warning`, and `:info` findings integrate seamlessly, fail closed on malformed finding shapes (`:policy/invalid-finding`), and have private paths/excerpts scrubbed by `citena.privacy` even when a custom check embeds a raw private path in `:message`.
  - A custom `:policy-checks` returning zero findings cannot suppress `quote-drift`, graph cycles, stale `synth.lock.json`, or expired ledgers.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli` with policy conformance fixtures.

## Transition

1. Settle the policy severity model and declarative gate unification in [`_1-decisions.md`](_1-decisions.md#verification-policy-checks-and-non-pluggable-invariants).
2. Add `:citena/PolicySeverity`, `:citena/PolicyFinding`, and `:citena/PolicyConfig` to `src/citena/schema.clj`, and add closed `policy:` defaults (`require_public: false`, `min_attestation: null`, `forbid_unused_witnesses: false`) to `resources/citena/defaults.yaml` and `src/citena/defaults.clj`.
3. Implement `src/citena/policy.clj` with built-in declarative checks (`require_public`, `min_attestation`, `forbid_unused_witnesses`) and pure `:policy-checks` execution, finding validation, deterministic sorting, and `citena.privacy` scrubbing.
4. Wire `citena.policy/evaluate-policies` into `src/citena/api.clj` (`verify`, unifying `--public-only` and unused-witness checks without early-returning before drift when reporting unified findings) and render `:policy_findings` in `src/citena/cli.clj`.
5. Add unit, CLI, and privacy-redaction tests (`test/citena/policy_test.clj`), schema fixtures under `test/fixtures/schemas/`, and conformance fixtures under `spec/fixtures/` and `spec/SPEC.md`.
