---
state: implemented
needs:
  - hybrid-b-frontend-and-shared-ir
  - deterministic-tree-assembly-and-heading-rebasing
  - locked-synthesis-and-synth-lock
  - multi-output-emitters-and-projection-seam
---

# Composition and synthesis

## Observed state

No authoring frontend, canonical composition IR, AST-aware heading rebaser, FOD-style synthesis lock verifier, or multi-output emitter exists in `src/citena/`.

## Non-goals

- Hybrid A prose-first authoring (`*.src.md` with custom `{#node-id}` block attributes and sidecar YAML) is deferred until Phase 1 Hybrid B validates real pilot skills and harness specs, avoiding a bespoke Markdown attribute parser before real ergonomics are proven.
- Authoring skill-specific frontmatter (`name`, `description`), linter-fragment schemas (`ruff`, `shellcheck`, `clippy`, `clj-kondo`, `nix`), or `agent-skills-nix` packaging belongs to `agent-skills-citena`, which plugs into `citena`'s extension seams.
- Bundling vendor-specific LLM SDKs directly into `citena`'s pure core is out of scope; `citena.synth` accepts an injected synthesis adapter so offline `verify` and `build` never touch the network.

## Rabbit holes

> [!WARNING]
> Never rebase Markdown heading levels with regex line substitution; `#` lines inside fenced code blocks must stay untouched by using `citena.markdown`'s AST heading spans, and 2-line Setext headings shifted past H2 must convert cleanly into ATX headings.

- Never require YAML boilerplate beyond a minimal rule/block body; every metadata field (`disposition`, `reasons`, `traces_to`, `citations`, `rejected_alternatives`) must remain optional to prevent authoring ceremony.
- Never assemble a single prose sentence from separate YAML list items, and never embed hashes, border selectors, private witness paths, or `maintainer` reasons inline in agent-facing prose.

## Subsystem contract

`04 Composition and synthesis` lowers Hybrid B (YAML rule tree + Markdown micro-template bodies) into canonical `citena.ir`, executes deterministic assembly with `:leaf-handlers` and AST-aware heading rebasing, verifies locked synthesis nodes against RFC 8785 JCS `synth.lock.json` keys, and projects pure in-memory output artifact maps through `:primary-output` and `:projectors` seams.

## Desired state

- `citena.frontends.yaml-tree` (Hybrid B) lowers YAML 1.2 rule trees with Markdown micro-template bodies into canonical `citena.ir` while validating caller-registered `:leaf-handlers` schemas.
- `citena.compose` resolves inline `{{ref:id}}` slots, renders extension leaves via `:leaf-handlers` `:render-markdown`, rebases ATX and Setext heading levels via `citena.markdown` AST spans, applies `:node-classifier` disposition pruning, and recursively collapses empty parent sections (including sections containing only non-rendered custom leaves).
- `citena.synth` hashes deterministic child inputs, prompt templates, and model/param configs via RFC 8785 JCS (`citena.hash/sha256-canonical-json`) verified offline against `synth.lock.json` with `citena.privacy` guards, isolating out-of-band LLM invocation behind a pluggable runner seam.
- `citena.emit` produces deterministic in-memory `{relative-path -> utf8-content}` artifact maps for the primary composed Markdown document (customizable via `:primary-output` path/transform or `:emit-primary? false`), `RATIONALE.md`, `PROVENANCE.json`, and client-registered `:projectors`, applying `citena.privacy` redaction across all outputs.

### Check

- Unit tests verify Hybrid B lowering, `:leaf-handlers` Markdown rendering driving recursive empty-parent collapsing, AST-safe ATX and Setext heading rebasing over fenced code blocks, RFC 8785 JCS `synth.lock.json` hit/stale/missing states with zero network calls, `:primary-output` frontmatter wrapping and multi-profile emission without duplicate-path collisions, and private-witness redaction across all artifacts.
