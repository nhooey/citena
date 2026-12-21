---
state: implemented
needs:
  - content-parser-protocol-and-built-in-backends
touches:
  - resources/citena/providers.yaml
  - resources/citena/defaults.yaml
  - src/citena/schema.clj
  - src/citena/defaults.clj
  - src/citena/provider.clj
  - src/citena/drift.clj
  - src/citena/graph.clj
  - src/citena/api.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/provider_test.clj
  - test/citena/drift_test.clj
  - test/fixtures/schemas/
observed-commit: 0c1ffc2
---

# Canonical source providers and execution attestation

## Observed state

`src/citena/schema.clj` models sources across six fixed witness kinds (`git_span`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`) with no canonical forge/CI entity witnesses, no `presentation_url` separation, no declarative provider projection layer, and no structured execution attestation or `code_ref` link to experiment source revisions.
Forge URLs (GitHub blobs, issues, PRs, CI runs) therefore collapse into raw `web_doc` HTML witnesses, and self-reported experiments cannot be distinguished mechanically from CI-attested runs or flagged stale when their probe code changes.

## Desired state

- `src/citena/schema.clj` (exported purely in Nix to `packages.<system>.schemas`) cleanly separates three orthogonal axes across closed Malli schemas:
  - **Canonical entity / provider witnesses:** extends `:citena/Witness` with closed canonical variants (`git_blob`, `github_issue`, `github_pr`, `github_pr_comment`, `ci_run`, `code_experiment`) alongside `git_span`, `web_doc` (last-resort fallback), `local_file`, `local_cli`, `experiment`, and `bibliographic`, plus optional `provider` identifier and optional human-clickable `presentation_url` preserved strictly for display and provenance links (never scraped when canonical bytes exist).
  - **Canonical payload and kernel projection (`citena.provider`):** offline projection of vendored canonical bytes (Git file, forge API JSON + RFC 6901 pointer + JCS, structured CLI/artifact output, or HTML DOM fallback) into `citena`'s uniform 3-level nested-envelope anchor model via `citena.parser`.
  - **Orthogonal execution attestation (`:citena/Attestation`) and `code_ref`:** optional closed `attestation` map on execution-backed witnesses (`ci_run`, `code_experiment`, `experiment`, `local_cli`) with four ordered tiers (`ci_signed` with OIDC/SLSA digest + workflow + commit + `run_url`, `ci_logged` with CI job URL + workflow + commit, `local_reproducible` with pinned Git repo/rev + Nix/env lock digest + stdout/stderr digest, and `local_claimed` with self-reported run metadata), plus optional `code_ref` (`source_id` pointing to a `git_span` or `git_blob` witness, optionally pinning `rev` or anchor hashes).
- `src/citena/provider.clj` supports two complementary registration paths:
  - **Declarative provider descriptors (`resources/citena/providers.yaml` + sparse user/project overrides via `citena.defaults`):** define canonical `format` (`:markdown`, `:json`, `:html`, `:cli`), default kernel projection (for example, RFC 6901 pointer `/body` for `github_issue` / `github_pr_comment` JSON payloads, or direct UTF-8 file extraction for `git_blob`), optional `presentation_url` template, and expected attestation fields with zero custom Clojure code required for ~90% of forge/API entities.
  - **In-process Clojure `:source-providers` seam on `citena.api`:** mirrors `:leaf-handlers` and `:projectors`, allowing library callers to supply pure offline `(fn [source-entry raw-bytes opts] → citena.result {:format :bytes :container ...})` provider implementations for custom canonical projections.
- `citena.graph` validates `code_ref` references against `:sources` (rejecting dangling `code_ref` IDs or non-code target witnesses), and `citena.drift` flags experiment/CI citations whose `code_ref`-linked source has drifted or changed revision relative to the pinned `code_ref` without mutating the core 4-state hash truth table for the experiment artifact itself.
- `spec/SPEC.md`, `test/fixtures/schemas/*.yaml`, and `spec/fixtures/` specify canonical provider witnesses, declarative provider projection rules, `attestation` tier ordering, and `code_ref` staleness conformance fixtures (`case.yaml`).

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/{sources,citations,drift-report,provenance}.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas` covering every canonical witness kind, `presentation_url`, all four `attestation` tiers, and `code_ref` references while rejecting invalid tier combinations or unknown keys.
- Unit and property tests in `test/citena/provider_test.clj` and `test/citena/drift_test.clj` confirm:
  - Declarative JSON/Markdown providers project vendored `github_issue`, `github_pr_comment`, `ci_run`, and `git_blob` payloads through `citena.parser` into identical 3-level envelopes without scraping `presentation_url`.
  - Custom `:source-providers` callbacks on `citena.api` compose cleanly while respecting `citena.privacy` redaction and immutable `citena.hash` digests.
  - Editing the Git file referenced by a `code_experiment`'s `code_ref` flags staleness deterministically during offline `drift` and `verify`.
- `nix flake check` passes offline with `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Settle declarative provider descriptors and attestation tier schemas in [`_1-decisions.md`](_1-decisions.md#source-provider-representation-and-declarative-descriptors) and [`_1-decisions.md`](_1-decisions.md#orthogonal-execution-attestation-and-code_ref-staleness).
2. Add canonical witness variants, `presentation_url`, `:citena/Attestation`, and `code_ref` to `src/citena/schema.clj` and author shipped declarative providers in `resources/citena/providers.yaml`.
3. Implement pure offline provider resolution and declarative kernel projection in `src/citena/provider.clj` over `citena.parser`, wiring `:source-providers` into `src/citena/api.clj`.
4. Add `code_ref` referential validation in `src/citena/graph.clj` and `code_ref` staleness checks in `src/citena/drift.clj` while preserving `citena.drift/classification-table` and `citena.privacy` redaction unchanged.
5. Add schema fixtures, unit/property tests (`test/citena/provider_test.clj`), and conformance cases in `spec/fixtures/` and `spec/SPEC.md`.
