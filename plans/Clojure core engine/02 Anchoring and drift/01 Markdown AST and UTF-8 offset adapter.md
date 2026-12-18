---
state: implemented
needs:
  - core-schemas-and-json-schema-export
touches:
  - src/citena/markdown.clj
  - src/citena/markdown/commonmark.clj
  - test/citena/markdown_test.clj
---

# Markdown AST and UTF-8 offset adapter

## Observed state

No Markdown parser seam, canonical UTF-8 container slicer, heading slugifier, or normative AST plain-text walker exists in `src/citena/`.

## Desired state

- `src/citena/markdown.clj` defines a small pure module interface (`parse-containers`, `extract-headings`, `render-plain-text`, `slugify-heading`) decoupled from concrete parser implementations so downstream modules depend only on canonical UTF-8 container values.
- `src/citena/markdown/commonmark.clj` implements the JVM adapter over `org.commonmark/commonmark >= 0.24.0` (with GFM tables and strikethrough extensions and `IncludeSourceSpans.BLOCKS_AND_INLINES`):
  - Builds a single UTF-16 `char`-to-UTF-8 byte lookup table per document and maps every `SourceSpan` (`getInputIndex()`, `getLength()`) into exact UTF-8 byte ranges on the raw UTF-8 byte array.
  - Implements a **canonical cross-language container-slicing contract** designed to match Rust `pulldown-cmark` byte-for-byte:
    - Trims trailing `\r`/`\n` and trailing inter-block blank separator lines from every container slice (including `heading_section`, so adding or removing blank lines before the next heading never triggers false `context-drift`).
    - Reconstructs inner blocks nested inside `blockquote` or `list_item` deterministically by stripping one canonical outer quote/list prefix per source line across all lines of the inner block (preventing asymmetric first-line-stripped vs. continuation-line-unstripped slices), while ignoring headings nested inside blockquotes or list items for top-level `heading_section` boundaries.
    - Emits deterministic structural addresses (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) using canonical heading slugs (Unicode NFKC, lowercase, inline code/link text extraction, non-alphanumeric collapse to `-`, deterministic duplicate suffix `-1`, `-2`) plus container kind and zero-based occurrence index—never raw line numbers.
    - Records exact ATX and 2-line Setext heading byte spans and heading text so AST-aware heading-level rebasing converts Setext headings cleanly into ATX headings when shifted past H2.
    - Implements a normative AST plain-text walker (`render-plain-text`) with explicit cross-language rules for soft breaks, hard breaks, inline code, links, images, and HTML entities rather than delegating to parser-specific renderers.
- `test/citena/markdown_test.clj` includes unit and `test.check` property tests covering multi-byte UTF-8 (emoji, smart quotes, CJK), duplicate heading slugs, Setext headings, blockquotes with multi-line paragraphs and lazy continuations, nested list items, fenced code blocks containing `#` lines, GFM tables, trailing blank lines, and CRLF line endings.

## Transition

- Define the pure `citena.markdown` interface and canonical slugification / plain-text / container-slicing helpers.
- Implement `citena.markdown.commonmark` over `org.commonmark/commonmark >= 0.24.0` using `SourceSpan.getInputIndex()`.
- Add unit and `test.check` property tests in `test/citena/markdown_test.clj` covering every cross-language container edge case.
