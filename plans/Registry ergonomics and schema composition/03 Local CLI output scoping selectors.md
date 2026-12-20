---
state: implemented
needs:
  - offline-snapshot-sources-for-web-and-cli-witnesses
touches:
  - src/citena/schema.clj
  - src/citena/anchor.clj
  - src/citena/drift.clj
  - src/citena/graph.clj
  - src/citena/api.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/anchor_test.clj
  - test/citena/drift_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Local CLI output scoping selectors

## Observed state

`:citena/LocalCliWitness` in `src/citena/schema.clj` records only invocation metadata (`command`, `tool`, `version`, `observed_at`, `exit_code`) with no structured stdout projection selector, and `src/citena/anchor.clj` resolves only Markdown AST containers and whole-file spans.
Whole-file anchoring over multi-column CLI output (such as `codex features list`, where stable feature stage columns sit beside host-config-dependent effective state) triggers false `quote-drift` whenever local configuration toggles on a different machine.

## Desired state

- `:citena/LocalCliWitness` (and optional `SourceEntry` / `Citation` overlays, pending placement sign-off) supports an optional closed discriminated `output_scope` union with three deterministic, regex-free projection kinds:
  - `columns`: splits lines by explicit `whitespace` or literal single-character `delimiter`, optionally skips/reads a header row, optionally filters by a literal `row_key` in `key_column`, and emits canonical single-space or tab-joined selected columns in declared order.
  - `json_pointer`: decodes UTF-8 JSON stdout, resolves an RFC 6901 JSON Pointer (`pointer`), and serializes the selected value via RFC 8785 JCS canonical JSON.
  - `border_section`: extracts the UTF-8 substring bounded by literal `start` and `end` markers (with optional `prefix`, `suffix`, and 1-based `occurrence`) using the same deterministic border semantics as `BorderSpan`.
- `citena.anchor` and `citena.drift` apply `output_scope` to mounted `local_cli` snapshot bytes before hashing the scoped projection (`quote_sha256` or container-equivalent scoped digest), isolating stable tool capabilities from host-local columns, timestamps, or unrelated JSON fields.
- Changes outside the declared `output_scope` (for example, flipping a host-local `enabled` column while `feature` and `stage` stay identical) never cause `quote-drift`; changes inside the scoped projection fail deterministically as `quote-drift` with unified diffs over the scoped text.
- Invalid JSON Pointer paths, out-of-range column indices, or missing/ambiguous `border_section` markers return structured `citena.result` errors without crashing or falling back to fuzzy heuristics.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/*.yaml` against Nix-generated `packages.<system>.schemas` covering valid and invalid `output_scope` definitions across `columns`, `json_pointer`, and `border_section`.
- Unit and `test.check` property tests in `test/citena/anchor_test.clj` and `test/citena/drift_test.clj` verify deterministic column projection (including a multi-column `features list` fixture where flipping an unselected column preserves the scoped hash and changing a selected column triggers `quote-drift`), RFC 6901 + RFC 8785 JCS invariance under JSON key reordering, and fail-closed errors on missing pointers or out-of-bounds columns.
- `spec/SPEC.md` and `spec/fixtures/` (`case.yaml` manifests) specify the exact projection normalization rules so a native Rust port reproduces every scoped digest byte-for-byte.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Settle selector primitives and witness-versus-overlay placement in [`_1-decisions.md`](_1-decisions.md#local-cli-output-scoping) before adding `:citena/OutputScope` variants to `src/citena/schema.clj`.
2. Implement pure deterministic stdout projection functions (column splitting, RFC 6901 JSON Pointer + `citena.hash/canonical-json`, and literal `border_section`) in `src/citena/anchor.clj` (or a dedicated pure `citena.cli-scope` namespace invoked by `citena.anchor` and `citena.drift`).
3. Integrate `output_scope` into `citena.drift` (`merge-source-overlay` and snapshot evaluation), `citena.api` transclusion/recovery anchor resolution, and `citena.graph/overlay-citation` (propagating `:output_scope` through `:citena/IrCitation` when citation-level overrides remain enabled, with decoding handled by `citena.schema/decode`), while ensuring diff output compares scoped text and respects `citena.privacy` redaction.
4. Update `test/fixtures/schemas/*.yaml` so Nix-generated `packages.<system>.schemas` passes `checks.<system>.schemas`, add cross-language scoping conformance fixtures (`case.yaml`) under `spec/fixtures/`, and document exact normalization edge cases (CRLF, empty lines, RFC 6901 `~0`/`~1` unescaping) in `spec/SPEC.md`.
