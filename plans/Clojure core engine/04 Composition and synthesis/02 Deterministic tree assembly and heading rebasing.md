---
state: implemented
needs:
  - hybrid-b-frontend-and-shared-ir
  - dispositions-and-observation-ledgers
touches:
  - src/citena/compose.clj
  - test/citena/compose_test.clj
---

# Deterministic tree assembly and heading rebasing

## Observed state

No mechanical composition engine, extension-leaf Markdown renderer, inline quote interpolator, AST-aware heading rebaser, or empty-parent pruner exists in `src/citena/`.

## Desired state

- `src/citena/compose.clj` transforms a validated `citena.ir` tree plus resolved excerpts, `:leaf-handlers`, and `:node-classifier` into an assembled document tree deterministically:
  - Evaluates `citena.rationale` disposition rules and any caller-supplied `:node-classifier`, tagging pruned nodes as `:omitted` with structured omission reasons preserved for `RATIONALE.md` and `PROVENANCE.json`.
  - Renders custom extension leaves through `:leaf-handlers` `:render-markdown` `(fn [node ctx] string-or-nil)` so leaves such as `agent-skills-citena`'s `linter_rule` project cleanly into Markdown when configured (`rule_name` or `agent_reason`) or return `nil` (`omit`) without breaking tree structure.
  - Interpolates `{{ref:id}}` slots verbatim for `transclude` citations while preserving local prose for `cite` and `diverge` citations, ignoring literal `{{ref:...}}` text inside fenced code blocks or inline code spans.
  - Rebases Markdown heading levels (`rebase-headings`) using `citena.markdown`'s exact AST heading spans—converting 2-line Setext headings cleanly into ATX headings when shifted past H2, clamping or reporting overflow past H6, and leaving `#` lines inside fenced code blocks completely untouched.
  - Recursively collapses parent sections whose visible child blocks all pruned away (including sections containing only omitted nodes or custom leaves whose `:render-markdown` returned `nil`) so emitted documents never contain orphan headings.
  - Emits optional inline `agent` reasons where configured while stripping all `maintainer` reasons completely.
- `test/citena/compose_test.clj` verifies `:leaf-handlers` rendering + collapse interaction, `:node-classifier` omission rationale, quote interpolation, fenced-code preservation and Setext-to-ATX conversion during heading rebasing, and multi-level empty-parent collapsing.

## Transition

- Implement AST-aware ATX and Setext heading rebasing, `:leaf-handlers` rendering, and inline quote-slot substitution in `src/citena/compose.clj`.
- Wire `citena.rationale` `:node-classifier` pruning and recursive empty-section collapsing into the pure assembly pass.
- Add unit tests in `test/citena/compose_test.clj` covering extension leaves, Setext headings, fenced `#` code blocks, and empty-branch pruning.
