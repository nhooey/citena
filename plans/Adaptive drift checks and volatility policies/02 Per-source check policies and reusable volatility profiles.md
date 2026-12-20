---
state: implemented
needs:
  - parse-once-source-cache-and-layered-short-circuit-evaluation
  - Registry ergonomics and schema composition/citation-pinning-and-minimal-kernel-inspection
touches:
  - src/citena/policy.clj
  - src/citena/schema.clj
  - src/citena/defaults.clj
  - resources/citena/defaults.yaml
  - src/citena/graph.clj
  - src/citena/source_cache.clj
  - src/citena/drift.clj
  - src/citena/html.clj
  - src/citena/pin.clj
  - src/citena/recovery.clj
  - src/citena/api.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/policy_test.clj
  - test/citena/graph_test.clj
  - test/citena/drift_test.clj
  - test/citena/pin_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Per-source check policies and reusable volatility profiles

## Observed state

After `Registry ergonomics and schema composition` lands, `src/citena/schema.clj`, `src/citena/drift.clj` (`merge-source-overlay`), and `src/citena/graph.clj` (`overlay-citation`) still treat every source with one uniform check procedure and replace `:container` wholesale whenever a citation overrides its source's default container.
Projects citing multiple dynamic pages from the same website cannot share reusable volatility profiles (`outer_churn`, site-wide `html_exclude`) across `sources.yaml` entries or add citation-local DOM widget exclusions without repeating the entire site exclusion list on every citation, and `citena pin` has no awareness of source-level volatility policies.

## Desired state

- `resources/citena/defaults.yaml` and `src/citena/defaults.clj` ship baseline named profiles under `drift.profiles` (`static-file` with `outer_churn: report`, `volatile-web` with `outer_churn: suppress`, `volatile-cli` with `outer_churn: suppress`) following definitions-and-uses without `enabled` flags or code-embedded defaults.
- Closed Malli definitions in `src/citena/schema.clj` (exported purely via Nix `packages.<system>.schemas` into `sources.schema.json`, `citations.schema.json`, `ir.schema.json`, and `defs.schema.json`) define:
  - `:citena/OuterChurnPolicy` (`[:enum :report :suppress]`).
  - `:citena/CheckPolicy` (`{:outer_churn {:optional true} :html_exclude {:optional true} :html_exclude_extra {:optional true}}`) with CSS selector validation reusing `citena.html`'s cross-language CSS subset rules.
  - `:citena/SourceProfile` (`{:extends {:optional true} :outer_churn {:optional true} :html_exclude {:optional true} :html_exclude_extra {:optional true}}`).
  - Optional top-level `:profiles` (`[:map-of non-empty-string [:ref :citena/SourceProfile]]`) on `:citena/SourcesCatalog`, optional `:profile` and `:check_policy` on `:citena/SourceEntry`, optional sparse `:check_policy` on `:citena/Citation` and `:citena/IrCitation`, and optional `:inherit_exclude` (`:boolean`, default `true`) on `:citena/HtmlElementContainer`.
- Pure namespace `src/citena/policy.clj` resolves effective policy deterministically in strict precedence order (`static-file` baseline → acyclic `extends` profile chain across shipped and catalog-local profiles → `SourceEntry.check_policy` → `Citation.check_policy`):
  - `html_exclude` replaces inherited `html_exclude` (preserving config list-replace semantics so an entry can clear defaults), while `html_exclude_extra` appends additional exclusions in deterministic deduplicated order.
  - For `:html_element` containers, effective DOM exclusions union the resolved `check_policy` exclusions with `container.exclude` (deduplicated preserving order: policy → container) unless `container.inherit_exclude` is `false`.
- `citena.graph/validate-graph` enforces fail-closed policy invariants with `:graph/` errors and updates `overlay-citation` hash invalidation by delegating policy checks to `citena.policy`:
  - Rejects unknown `profile` or `extends` aliases and inheritance cycles (including self-`extends`, emitting canonical cycle paths matching `traces_to` validation).
  - Rejects any resolved anchored citation (declaring `span` or `hashes`) whose effective `outer_churn` is `:suppress` when that citation has neither a Level 2 `container` nor a `local_cli` `output_scope` (preventing silent suppression on whole-file anchors lacking a container context boundary while keeping unanchored and snapshot-only witnesses on volatile profiles valid).
  - Delegates extraction-policy equality (`citena.policy/extraction-policy`) and whole-file boundary validation (`citena.policy/validate-citation-policy`) to `citena.policy` so `overlay-citation` invalidates inherited Level 2 and Level 3 `hashes` whenever a citation-level `check_policy` or `inherit_exclude` override alters effective extraction rules relative to its `SourceEntry`.
- `citena.source_cache`, `citena.drift`, `citena.pin` (`citena pin --sources sources.yaml --source-id <id>`, passing `:check-mode :full` explicitly during round-trip `:fresh` self-verification), and `citena.recovery` share `citena.policy/resolve-effective-policy` so container cache keys incorporate effective exclusions and pinned digests always match verification digests byte-for-byte.
- `spec/SPEC.md` and `spec/fixtures/` specify profile resolution order, `html_exclude` versus `html_exclude_extra` and `inherit_exclude` merge semantics, and whole-file suppression rejection.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/{sources,citations,ir}.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas` covering `profiles`, `profile`, `check_policy`, and `inherit_exclude: false`, rejecting unknown keys and invalid `outer_churn` values.
- Unit and `test.check` property tests in `test/citena/policy_test.clj`, `test/citena/graph_test.clj`, `test/citena/drift_test.clj`, and `test/citena/pin_test.clj` confirm:
  - Profile inheritance resolves deterministically across shipped and catalog-local profiles, fails closed on unknown aliases and cycles, and honors `html_exclude` replacement versus `html_exclude_extra` / `container.exclude` additive composition and `inherit_exclude: false` opt-out.
  - A citation overriding `container.selector` (for example, `"#tier-table"`) or adding one local `exclude` selector (for example, `".currency-toggle"`) inherits all site-wide `html_exclude` selectors from its source's profile without duplicating them.
  - `citena.graph/validate-graph` rejects `outer_churn: suppress` on resolved anchored citations (declaring `span` or `hashes`) lacking `container` and `output_scope`, while allowing both explicit citation-level `check_policy: {outer_churn: report}` overrides on mixed sources and unanchored or snapshot-only witnesses referencing a `volatile-web` or `volatile-cli` source.
  - `citena pin --sources sources.yaml --source-id <id>` applies the exact inherited `html_exclude` selectors, reports effective exclusions in `--preview`, forces `:check-mode :full` during round-trip self-verification, and emits citations that evaluate immediately as `:fresh` in `citena.drift` and `citena.recovery`.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Settle profile placement, `html_exclude` inheritance rules, and the whole-file Level 2 boundary requirement in [`_1-decisions.md`](_1-decisions.md#per-source-volatility-profiles-and-additive-exclusion) before adding `drift.profiles` to `resources/citena/defaults.yaml` and `src/citena/defaults.clj`.
2. Add `:citena/OuterChurnPolicy`, `:citena/CheckPolicy`, `:citena/SourceProfile`, and closed fields on `:citena/SourcesCatalog`, `:citena/SourceEntry`, `:citena/Citation`, `:citena/IrCitation`, and `:citena/HtmlElementContainer` in `src/citena/schema.clj`.
3. Implement pure acyclic profile resolution and deterministic exclusion merging in `src/citena/policy.clj`, then add alias, cycle, CSS-subset, and Level 2 boundary checks to `src/citena/graph.clj`.
4. Wire `citena.policy/resolve-effective-policy` into `citena.source_cache`, `citena.drift` (`merge-source-overlay`), `citena.pin` / `citena.cli` (`--sources` + `--source-id` policy resolution and explicit `:check-mode :full` self-check), and `citena.recovery`, updating `test/fixtures/schemas/*.yaml`, `spec/SPEC.md`, and `spec/fixtures/`.
