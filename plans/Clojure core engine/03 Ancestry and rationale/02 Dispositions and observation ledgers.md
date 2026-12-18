---
state: implemented
needs:
  - ancestry-graph-and-provenance-queries
touches:
  - src/citena/rationale.clj
  - src/citena/ledger.clj
  - test/citena/rationale_test.clj
  - test/citena/ledger_test.clj
---

# Dispositions and observation ledgers

## Observed state

No structured disposition classifier, dual-audience reason partitioner, or deterministic 3-state observation ledger validator exists in `src/citena/`.

## Desired state

- `src/citena/rationale.clj` implements pure disposition classification and dual-audience reason partitioning:
  - Evaluates first-class `disposition` (`included`, `omitted`, `rejected`, `superseded`) composed with an optional caller-supplied **`:node-classifier`** `(fn [node ctx] {:disposition :included|:omitted :reason {:audience :maintainer :text str}})` (or `nil` to retain the node's declared disposition) so downstream clients such as `agent-skills-citena` can prune rules by model-tier profile (`frontier`, `small`, `legacy`) while attaching structured profile-specific omission reasons for `RATIONALE.md` and `PROVENANCE.json`.
  - Splits each node's canonical `reasons` vector (`[{:audience :maintainer|:agent :text str}]`) strictly into `maintainer` reasons (compiled out of primary output at zero runtime token cost and routed to `RATIONALE.md` and `PROVENANCE.json` alongside `rejected_alternatives` and non-included dispositions) and `agent` reasons (optionally emitted inline in primary prose when configured).
- `src/citena/ledger.clj` evaluates unified offline observation ledgers against current targets with zero wall-clock or network dependencies:
  - Validates base ledger entries (`observed_at` ISO-8601 instant, 3-state `outcome` in `confirmed | changed | inconclusive`, `artifact_hashes`, optional `max_age_days`, optional unified `release_range` with `since`, `changed_in`, `differs_in`, `fails_in`, plus caller-typed `:details` extension schemas for `agent-harness-specs` experiments and `agent-skills-citena` ablations).
  - Accepts an optional deterministic **`:as-of`** ISO-8601 instant (default `nil`): when `:as-of` is supplied and `max_age_days` is present, flags expired entries deterministically; when `:as-of` is `nil`, validates hashes, `outcome`, and `release_range` without consulting the system clock so `nix flake check` remains bit-for-bit deterministic.
- `test/citena/rationale_test.clj` and `test/citena/ledger_test.clj` prove zero leakage of `maintainer` reasons or non-included dispositions into emitted views and test `:node-classifier`, release-range checks, 3-state outcomes, and deterministic `:as-of` expiration.

## Transition

- Implement `src/citena/rationale.clj` and `src/citena/ledger.clj` as pure Clojure modules returning `citena.result` envelopes.
- Add unit tests in `test/citena/rationale_test.clj` and `test/citena/ledger_test.clj` covering `:node-classifier`, vector `reasons` splits, unified `release_range` checks, caller `:details` validation, and `:as-of` age staleness.
