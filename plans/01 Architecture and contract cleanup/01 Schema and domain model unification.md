---
state: implemented
touches:
  - src/citena/schema.clj
  - src/citena/graph.clj
  - src/citena/drift.clj
  - src/citena/provider.clj
  - src/citena/pin.clj
  - src/citena/snapshot.clj
  - src/citena/policy.clj
  - src/citena/ir.clj
  - src/citena/compose.clj
  - src/citena/synth.clj
  - src/citena/emit/provenance.clj
  - resources/citena/defaults.yaml
  - spec/SPEC.md
  - spec/fixtures/
  - test/
observed-commit: 313106b
---

# Schema and domain model unification

## Observed state

`src/citena/schema.clj` and `src/citena/graph.clj` carry overlapping witness kinds (`git_span`/`git_blob`, `experiment`/`code_experiment`), an unimplemented `:code_form` container, duplicated `:json_pointer` across `OutputScope` and `Container`, `output_scope` mixed into `LocalCliWitness`, mixed `kebab-case`/`snake_case` external keys and enums, dual field aliases (`:id`/`:citation_id`, `:quote`/`:pinned_text`, bare-vector `WatchDocument`, 5 duplicate lock-ref key pairs), mandatory redundant `witness_id` on 1:1 sources, and top-level `:works`/`:witnesses` inputs outside `sources.yaml`.

## Desired state

- `:citena/Witness` exposes one non-redundant set of witness kinds (`git_file`, `github_issue`, `github_pr`, `github_pr_comment`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`), collapsing `git_span`/`git_blob` → `git_file` and `code_experiment`/`experiment` → `experiment`.
- `:citena/Container` omits dead `:code_form`; `:citena/OutputScope` contains strictly CLI projections (`columns`, `border_section`) without duplicate `:json_pointer`; `:citena/LocalCliWitness` omits `output_scope` so slicing lives solely on `SourceEntry` and `Citation`.
- Every external YAML/JSON manifest key, report field, and enum token uses uniform `snake_case` (`ambient_update`, `context_drift`, `quote_drift`, `outer_churn_only`, `stale_inputs`, `rewrap_only`, etc.).
- Every schema uses one canonical field and envelope shape with zero aliases: `IrCitation` uses `:id` and `:pinned_text`; `WatchDocument` requires `{:schema_version 1 :watch [...]}`; `graph.clj` accepts strictly `:node_ids`, `:source_ids`, `:witness_ids`, `:work_ids`, and `:synthesis_locks`.
- `sources.yaml` is the sole owner of `works`, `profiles`, and `sources` (zero top-level `:works`/`:witnesses` on `raw-project`), and `witness_id` is optional on `SourceEntry.witness` (defaulting to the `source_id` map key when omitted).

### Check

- `checks.<system>.schemas` exports valid offline Draft 2020-12 JSON Schemas with zero `kebab-case` keys or enum values and validates all updated YAML 1.2 positive/negative fixtures.
- `nix flake check` passes all Kaocha tests, property tests, and multi-runtime conformance suites after updating `spec/fixtures/` and `spec/SPEC.md`.
- `rg` finds zero references to `git_span`, `code_experiment`, `code_form`, `ambient-update`, `context-drift`, `quote-drift`, or `outer-churn-only` in `src/`, `resources/`, `spec/`, and `test/`.

## Transition

1. Update core Malli definitions, invariants, and `resources/citena/defaults.yaml` (`drift.fail_on: [quote_drift]`) in `src/citena/schema.clj`.
2. Update `src/citena/graph.clj`, `src/citena/drift.clj`, `src/citena/provider.clj`, `src/citena/pin.clj`, `src/citena/snapshot.clj`, `src/citena/policy.clj`, `src/citena/ir.clj`, `src/citena/compose.clj`, `src/citena/synth.clj`, and `src/citena/emit/provenance.clj` to match the unified keys, witness kinds, and optional `witness_id` defaulting.
3. Update `spec/SPEC.md`, `spec/fixtures/`, and `test/` fixtures to the canonical schema and verify all tests in warm `nREPL` before running `nix flake check`.
