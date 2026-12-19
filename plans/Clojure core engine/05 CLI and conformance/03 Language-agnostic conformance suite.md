---
state: implemented
needs:
  - thin-cli-shell-and-source-resolution
touches:
  - flake.nix
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/conformance_test.clj
  - tools/verify-pulldown-cmark-parity.rs
---

# Language-agnostic conformance suite

## Observed state

No formal `spec/SPEC.md` specification, standalone language-agnostic conformance fixtures, or cross-language `pulldown-cmark` container-span parity verification exists.

## Desired state

- `spec/SPEC.md` specifies the exact language-agnostic algorithms and wire formats:
  - UTF-8 byte-offset indexing, canonical trimmed container slicing, nested `blockquote`/`list_item` prefix stripping, heading slugification, Setext-to-ATX rebasing, and the normative AST plain-text walker for `rendered_text`.
  - Container-kind-aware whitespace normalization for `container_norm_sha256` and RFC 8785 JCS canonicalization for `synth.lock.json` and `PROVENANCE.json`.
  - Strict border-selector extraction (`prefix`, `exact` / `start`..`end`, `suffix`, `occurrence`, `raw_markdown` vs `rendered_text`) across logical Markdown AST containers and Phase 1 whole-file anchoring (`file_sha256` with border `span`).
  - The 4-state drift truth table, `rejected` revision alerts, `:watch` gap rules, 4-state `verification_status`, unified observation ledger + `:as-of` rules, universal `citena.privacy` redaction, and the `(outcome, --strict) -> exit-code` contract.
- `spec/fixtures/` stores standalone tracked input and expected-output fixture directories (no inline strings in test files) covering:
  - Multi-byte UTF-8 (emoji, smart quotes, em-dashes, CJK), CRLF/LF, Setext headings, blockquotes with multi-line paragraphs and lazy continuations, nested list items, GFM tables, trailing blank inter-section lines, and byte-exact container and quote hashes.
  - All 4 drift states (`fresh`, `ambient-update`, `context-drift` prose `rewrap-only` vs semantic edit vs `fenced_code` newline edit, `quote-drift`), whole-file anchors, ambiguous duplicate spans, and `rejected` passage revisions.
  - Hybrid B composition, AST-safe ATX and Setext heading rebasing across fenced code blocks containing `#` lines, `:leaf-handlers` rendering + recursive empty-parent collapsing, `:node-classifier` omission rationale, and `:primary-output` wrapping.
  - Unified graph validation (cycles, optional `work_id`, `sources.yaml` overlays, `unsupported` status, private-witness redaction across `PROVENANCE.json`/`RATIONALE.md`/`pairs`/`drift`/`synth.lock.json`, `clusters`, `frontier`, `blast-radius`), 3-state observation ledgers with `:as-of`, and RFC 8785 JCS `synth.lock.json` hit/stale/corrupt cases.
- A minimal Rust `pulldown-cmark` parity fixture check verifies that `citena.markdown.commonmark` and Rust `pulldown-cmark` produce identical canonical container slices and SHA-256 digests across the Markdown edge-case fixtures before freezing `spec/fixtures/`.
- `test/citena/conformance_test.clj` discovers and executes every fixture directory under `spec/fixtures/` both in-process against `citena.api` and against an explicit CLI binary path argument (`--bin <path>`), wired into `flake.nix` `checks.<system>` as explicit derivations (never relying on ambient environment variables scrubbed by the Nix sandbox).

## Transition

- Author `spec/SPEC.md` aligned with `schemas/*.schema.json` and Domains `01` through `05`.
- Create the standalone tracked fixture tree under `spec/fixtures/` and verify container-span byte parity against a minimal Rust `pulldown-cmark` oracle.
- Implement `test/citena/conformance_test.clj` supporting both in-process `citena.api` and explicit `--bin <path>` execution, and wire the `citena-jvm` conformance check derivation into `flake.nix` `checks.<system>`.
