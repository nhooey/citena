---
state: implemented
needs:
  - core-schemas-and-json-schema-export
touches:
  - src/citena/graph.clj
  - test/citena/graph_test.clj
---

# Ancestry graph and provenance queries

## Observed state

No `Work`/`Witness`/`sources.yaml` registry validator, universal private-witness redaction policy, `traces_to` graph engine, or provenance query functions exist in `src/citena/`.

## Desired state

- `src/citena/graph.clj` validates the full provenance graph as pure data and applies `citena.privacy` redaction across query outputs:
  - Accepts optional `work_id` on `Witness` (validating that any declared `work_id` resolves to a canonical `Work` while allowing standalone witnesses with no `Work` wrapper) and resolves claim-level `citations` referencing shared `sources.yaml` entries via `source_id` plus overlay selectors.
  - Verifies `traces_to` edges form an acyclic DAG (reporting exact cycle paths on error) and zero dangling work, source, or witness IDs exist.
  - Enforces 4-state `verification_status` integrity aligned with `agent-harness-specs`: `verified` and `partial` require at least one structured citation when strict provenance checks are enabled, `unverified` forbids fabricated citations, and `unsupported` permits optional citations without requiring them.
- `src/citena/graph.clj` exposes four pure query functions powering `PROVENANCE.json` and `citena provenance` / `citena pairs`:
  - **`author-clusters`:** aggregates and ranks recurring canonical works and sources across included and rejected items.
  - **`first-party-frontier`:** partitions local nodes into `original`, `derived`, and `untraced`.
  - **`blast-radius`:** computes reverse transitive impact from any changed upstream work, source file, or witness to all affected composition nodes, dispositions, and synthesis locks.
  - **`claim-source-pairs`:** emits structured claim-versus-pinned-source review pairs (`pairs`, redacted through `citena.privacy` when private) preserving `skill-authoring-skills` auditability.
- `test/citena/graph_test.clj` covers DAG cycles, standalone vs. FRBR witnesses, `sources.yaml` overlays, `unsupported` status, private-witness redaction in `pairs`, and all four query outputs.

## Transition

- Implement `src/citena/graph.clj` as a pure Clojure module over immutable maps and sets using `citena.privacy`.
- Add unit and property tests in `test/citena/graph_test.clj` verifying graph invariants, 4-state verification status, redaction coverage, and query determinism.
