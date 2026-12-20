---
state: implemented
needs:
  - per-source-check-policies-and-reusable-volatility-profiles
touches:
  - src/citena/policy.clj
  - src/citena/anchor.clj
  - src/citena/source_cache.clj
  - src/citena/schema.clj
  - src/citena/defaults.clj
  - resources/citena/defaults.yaml
  - src/citena/pin.clj
  - src/citena/recovery.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/policy_test.clj
  - test/citena/anchor_test.clj
  - test/citena/pin_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Bounded inline volatility normalization for un-selectable text

## Observed state

After `per-source-check-policies-and-reusable-volatility-profiles` adds site-wide and additive DOM `html_exclude`, bare dynamic inline fragments inside an otherwise relevant element or plain-text block with no wrapping HTML selector (such as `"Context limit is 200k tokens (page rendered 2026-12-20 15:04 UTC)."` inside a single `<p>`) still mutate `container_exact_sha256` and `container_norm_sha256` on every snapshot refresh.
`src/citena/schema.clj`, `src/citena/anchor.clj`, and `resources/citena/defaults.yaml` provide no regex-free, bounded inline volatile-span scrubbing step inside Level 2 text kernels.

## Desired state

- `resources/citena/defaults.yaml` and `src/citena/defaults.clj` define `limits.max_ignore_span_chars` (default `128`) as the hard upper bound on any single volatile inline span match, with zero defaults hardcoded in Clojure.
- Closed Malli definitions in `src/citena/schema.clj` (exported purely via Nix `packages.<system>.schemas`) add `:citena/IgnoreSpan` (`{:start non-empty-string :end non-empty-string :max_chars {:optional true} [:int {:min 1}]}`) and optional `:ignore_spans` (`[:vector {:min 1} [:ref :citena/IgnoreSpan]]`) on `:citena/CheckPolicy` and `:citena/SourceProfile` (inheriting via list-replace semantics and rejecting `max_chars > limits.max_ignore_span_chars` with a structured schema/policy error).
- Pure deterministic inline scrubbing in `src/citena/policy.clj` (invoked on the extracted Level 2 text kernel inside `citena.source_cache` and `citena.anchor` before computing `container_exact_sha256`, `container_norm_sha256`, and Level 3 spans) enforces strict safety and cross-language invariants:
  - Strictly regex-free literal `start` and `end` matching in linear time over the container text, applied rule-by-rule in declared order.
  - Matches strictly within a single paragraph (never spanning across `"\n\n"`) and strictly within `effective_max_chars` (inclusive of `start` and `end`); if `start` has no closing `end` within bounds before the next `"\n\n"`, that occurrence is left untouched so upstream format shifts surface deterministically as `context-drift` rather than swallowing prose.
  - Replaces every bounded match with the fixed canonical visible sentinel `"[citena:volatile]"` (never `""`, preventing accidental adjacent-word concatenation).
  - Fails closed with `:anchor/invalid-container` if scrubbing leaves an empty or whitespace-only text kernel, extends `citena.policy/validate-citation-policy` to reject `ignore_spans` on whole-file anchored citations without a Level 2 `container` or `output_scope`, and includes `:ignore_spans` in `citena.policy/extraction-policy` so `citena.graph/overlay-citation` invalidates inherited Level 2/3 hashes when citation-level `ignore_spans` differ.
  - Applies identically across `citena.drift`, `citena.recovery`, `citena.pin`, and `citena.snapshot` (through the shared `citena.source_cache` / `citena.anchor` extraction seam), and `citena pin --preview` displays both per-rule match counts and the scrubbed text kernel containing visible `"[citena:volatile]"` sentinels for human/agent audit.
- `spec/SPEC.md` and `spec/fixtures/` specify the exact single-paragraph linear scan, overlap handling, `max_chars` boundary, sentinel replacement, and cross-language conformance cases (`case.yaml`) for JVM-versus-Rust parity.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/{sources,citations,ir}.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas` covering valid `ignore_spans` and rejecting empty `start`/`end`, empty `ignore_spans` vectors, non-positive `max_chars`, or unknown keys.
- Unit and `test.check` property tests in `test/citena/policy_test.clj`, `test/citena/anchor_test.clj`, and `test/citena/pin_test.clj` confirm:
  - Mutating text inside a bounded literal `(page rendered ... UTC)` span inside `<p>` preserves `container_exact_sha256`, `container_norm_sha256`, and `quote_sha256`, while editing visible prose anywhere else inside the same `<p>` still triggers `context-drift` (`:semantic-edit`) or `quote-drift`.
  - An unclosed `start` marker, a span exceeding `max_chars`, or a span attempting to cross `"\n\n"` never deletes following prose and leaves the unmatched text untouched.
  - Replacement always inserts `"[citena:volatile]"` without merging flanking words, empty scrubbed kernels fail closed with `:anchor/invalid-container`, and `citena pin --preview` reports exact per-rule match counts and emits citations verifying immediately as `:fresh`.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Confirm whether to retain this leaf or adopt structural-only scoping in [`_1-decisions.md`](_1-decisions.md#volatile-inline-text-inside-relevant-containers) before adding `limits.max_ignore_span_chars` to `resources/citena/defaults.yaml` and `src/citena/defaults.clj`.
2. Add `:citena/IgnoreSpan` and optional `:ignore_spans` to `:citena/CheckPolicy` and `:citena/SourceProfile` in `src/citena/schema.clj`.
3. Implement the pure linear-time single-paragraph literal scrubber (`scrub-volatile-spans`) in `src/citena/policy.clj`, include `:ignore_spans` in `extraction-policy` and `validate-citation-policy` (validating `max_chars <= limits.max_ignore_span_chars` and Level 2 scope presence), and hook it into the Level 2 kernel pipeline in `src/citena/anchor.clj` and `src/citena/source_cache.clj`.
4. Surface per-rule `ignore_spans` match counts and scrubbed kernel previews in `src/citena/pin.clj` and `src/citena/recovery.clj`, update `test/fixtures/schemas/*.yaml`, and add cross-language conformance fixtures (`case.yaml`) under `spec/fixtures/` alongside `spec/SPEC.md`.
