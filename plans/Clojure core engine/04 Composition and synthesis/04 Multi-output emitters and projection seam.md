---
state: implemented
needs:
  - locked-synthesis-and-synth-lock
  - ancestry-graph-and-provenance-queries
touches:
  - src/citena/emit.clj
  - src/citena/emit/markdown.clj
  - src/citena/emit/rationale.clj
  - src/citena/emit/provenance.clj
  - src/citena/schema.clj
  - schemas/
  - test/citena/emit_test.clj
---

# Multi-output emitters and projection seam

## Observed state

No deterministic Markdown, `RATIONALE.md`, or `PROVENANCE.json` emitters, primary-output customization seam, or client projector registry exist in `src/citena/`.

## Desired state

- `src/citena/emit.clj` orchestrates pure multi-output projection returning a deterministic sorted map `{relative-path -> utf8-content}` (never performing disk I/O), validating that all emitted relative paths are normalized and duplicate-free:
  - **`src/citena/emit/markdown.clj`:** exposes `render` emitting the clean primary composed Markdown document (one sentence per line where preserved, valid ATX headings, zero `maintainer` reasons, zero inline hashes or border selectors).
  - **`src/citena/emit/rationale.clj`:** emits `RATIONALE.md` documenting included maintainer rationale, `omitted`/`rejected`/`superseded` items (including `:node-classifier` omission reasons), `rejected_alternatives`, and `diverge` notes, applying `citena.privacy` redaction to every private witness reference.
  - **`src/citena/emit/provenance.clj`:** registers `PROVENANCE.json` in `citena.schema` and emits canonical RFC 8785 JCS `PROVENANCE.json` containing canonical works, `citena.privacy`-redacted witnesses, nested hashes, `traces_to` edges, `author-clusters`, `first-party-frontier`, synthesis lock metadata, and observation ledger summaries.
- **Primary-output and client projection seams:**
  - **`:primary-output`:** accepts `{:path "SKILL.md" :transform (fn [md resolved-ctx] md)}` so clients can rename and wrap the primary Markdown document (for example prepending `SKILL.md` YAML frontmatter) without colliding with `citena`'s default primary path; callers emitting multi-profile layouts (`profiles/<profile>/SKILL.md` sharing one `RATIONALE.md` and `PROVENANCE.json`) may pass `:emit-primary? false` and invoke `citena.emit.markdown/render` from their own `:projectors`.
  - **`:projectors`:** accepts caller-registered functions `(fn [resolved-ctx] {relative-path utf8-content})` for additional outputs (such as Nix linter fragments or cross-harness matrices), failing fast on duplicate target paths or escaping relative paths (`..` or leading `/`).
- `test/citena/emit_test.clj` verifies byte-identical deterministic output across repeated runs, universal `citena.privacy` redaction across both `RATIONALE.md` and `PROVENANCE.json`, `:primary-output` frontmatter wrapping, `:emit-primary? false` multi-profile layouts, and duplicate/escaping path rejection.

## Transition

- Implement `citena.emit.markdown`, `citena.emit.rationale`, `citena.emit.provenance`, and the `:primary-output` / `:projectors` orchestration in `citena.emit`.
- Register `PROVENANCE.json` in `citena.schema` and update exported offline Draft 2020-12 schemas.
- Add deterministic snapshot, privacy redaction, `:primary-output`, and multi-profile projector tests in `test/citena/emit_test.clj`.
