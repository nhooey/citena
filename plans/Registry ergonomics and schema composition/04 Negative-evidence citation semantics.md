---
state: implemented
needs:
  - Clojure core engine/goal
touches:
  - src/citena/schema.clj
  - src/citena/graph.clj
  - src/citena/compose.clj
  - src/citena/emit/provenance.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/graph_test.clj
  - test/citena/compose_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Negative-evidence citation semantics

## Observed state

`src/citena/schema.clj` limits `:citena/Mode` to `:transclude`, `:cite`, and `:diverge`.
`src/citena/graph.clj` (`validate-verification-status`) permits zero or more citations on `:verification_status :unsupported` nodes, but cannot distinguish positive evidence (an upstream statement declaring non-support) from negative evidence (an exhaustive upstream catalog, table, or CLI output that omits the capability).

## Desired state

- `:citena/Mode` includes `:absence` alongside `:transclude`, `:cite`, and `:diverge` (or the settled alternative recorded in `_1-decisions.md`) across Nix-generated `citations.schema.json` and `ir.schema.json` (`src/citena/schema.clj`, `packages.<system>.schemas`).
- `citena.graph/validate-graph` enforces mode-versus-status invariants:
  - `mode: absence` is valid on nodes and citations with `verification_status: unsupported` (and `partial` when paired with positive evidence or documenting an unsupported aspect).
  - `mode: absence` is rejected with a structured `:graph/` error on `verification_status: verified` (which requires positive confirmation) and `verification_status: unverified` (which forbids citations).
- `citena.compose` treats `mode: absence` as non-transcludable matching `cite` and `diverge`, stripping `{{ref:id}}` slot markers cleanly (`{:ok true}`) without interpolating excerpts.
- `citena.drift` still verifies anchors on `mode: absence` citations against their cited exhaustive container, table, or scoped CLI snapshot so upstream additions surface as `context-drift` or `quote-drift` for maintainer re-audit.
- `provenance.json` and `citena pairs` preserve `mode: absence` explicitly so downstream consumers and review reports distinguish absence-from-enumeration proofs from positive citations.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/citations.{valid,invalid}.yaml` and `test/fixtures/schemas/ir.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas`, accepting `mode: absence` and rejecting unknown modes.
- Graph tests in `test/citena/graph_test.clj` confirm `mode: absence` passes on `unsupported` and `partial` claims, fails with structured `:graph/` errors on `verified` and `unverified` claims, and preserves `mode` in `claim-source-pairs` and `provenance.json`.
- Composition tests in `test/citena/compose_test.clj` confirm `interpolate-slots` strips `{{ref:id}}` markers on `mode: absence` citations cleanly (`{:ok true}`, matching `cite` and `diverge`) and never interpolates absent-catalog excerpts into composed output.
- Drift conformance fixtures confirm edits to an exhaustive catalog cited via `mode: absence` trigger `context-drift` or `quote-drift` deterministically.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Settle `mode: absence` versus an orthogonal citation polarity field in [`_1-decisions.md`](_1-decisions.md#negative-evidence-citation-semantics) before modifying `:citena/Mode` in `src/citena/schema.clj`.
2. Add mode-versus-`verification_status` validation rules to `validate-verification-status` and citation resolution in `src/citena/graph.clj`, keeping error codes namespaced under `:graph/`.
3. Verify `citena.compose` (`interpolate-slots`), `citena.emit.provenance`, and `citena.drift` handle `:absence` explicitly (stripping `{{ref:id}}` markers without transclusion and preserving `mode: absence` in `pairs` and `provenance.json`).
4. Update `test/fixtures/schemas/citations.{valid,invalid}.yaml` and `test/fixtures/schemas/ir.{valid,invalid}.yaml` (validated against Nix-generated `packages.<system>.schemas` under `checks.<system>.schemas`), add negative-evidence fixtures (`case.yaml`) under `spec/fixtures/`, and document the semantics in `spec/SPEC.md`.
