---
state: proposed
needs:
  - nested-envelope-resolver-and-hasher
touches:
  - src/citena/drift.clj
  - src/citena/recovery.clj
  - src/citena/schema.clj
  - schemas/
  - test/citena/drift_test.clj
  - test/citena/recovery_test.clj
---

# Four-state drift and heuristic recovery

## Observed state

No 4-state drift classifier, upstream `:watch` gap detector, unified container diff generator, or interactive Bitap re-anchoring module exists in `src/citena/`.

## Desired state

- `src/citena/drift.clj` registers its drift-report schema in `citena.schema` and evaluates pinned citations (including `sources.yaml` `source_id` + claim-level overlays) against an offline source store using a pure data-driven classification table mapping `(file-match?, container-exact-match?, container-norm-match?, quote-match?)`:
  - **`fresh`:** file, container, and quote hashes all match.
  - **`ambient-update`:** file hash changed while container and quote hashes match (soft notice).
  - **`context-drift`:** container hash changed while quote hash still matches, distinguishing `rewrap-only` (`container_norm_sha256` unchanged on prose containers) from semantic surrounding edits (review trigger, optionally escalated by `--strict`).
  - **`quote-drift`:** quote hash changed or container/span missing (hard verification failure carrying unified container diff context generated via `io.github.java-diff-utils/java-diff-utils`, redacted via `citena.privacy` whenever the witness is private unless interactive `--show-private` is set).
  - **Rejected-passage revision alerts:** detects when an upstream passage marked `disposition: rejected` changes so maintainers can re-evaluate previously rejected advice.
  - **Watchlist gap checks (`:watch`):** compares pinned source file inventories/changelogs against declared watch patterns to surface newly added or modified upstream files not yet triaged, and propagates soft `:line-range-fallback` warnings for Phase 1 `line_range` anchors.
- `src/citena/recovery.clj` lives in a strictly separate namespace invoked only by interactive `citena recover` / `drift --recover` workflows:
  - Uses **`org.bitbucket.cowwoc/diff-match-patch`** (Bitap `match_main` approximate-substring matching matching Hypothes.is's re-anchoring strategy) and `io.github.java-diff-utils/java-diff-utils` to propose ranked candidate containers, updated border selectors, recomputed hashes, and unified diffs for human approval.
  - Never mutates files and is never imported by `citena.drift` or offline `verify`.
- `test/citena/drift_test.clj` and `test/citena/recovery_test.clj` verify every drift matrix cell, `rewrap-only` vs. semantic edit distinction, `rejected` revision notices, `:watch` gap detection, private-witness diff redaction, and Bitap candidate ranking.

## Transition

- Implement `src/citena/drift.clj` using a declarative classification table and `java-diff-utils` unified diffs, registering its report schema in `citena.schema`.
- Implement `src/citena/recovery.clj` using `org.bitbucket.cowwoc/diff-match-patch` and `java-diff-utils`, keeping it strictly decoupled from `citena.drift`.
- Add comprehensive unit tests in `test/citena/drift_test.clj` and `test/citena/recovery_test.clj`.
