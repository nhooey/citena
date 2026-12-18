---
state: implemented
needs:
  - markdown-ast-and-utf-8-offset-adapter
  - nested-envelope-resolver-and-hasher
  - four-state-drift-and-heuristic-recovery
---

# Anchoring and drift

## Observed state

No Markdown AST parser adapter, canonical UTF-8 container slicer, nested-envelope hasher, 4-state drift classifier, or interactive recovery module exists in the repository.

## Non-goals

- `tree-sitter` code-form anchoring across programming-language source files belongs to [Native Rust port/02 Tree-sitter code anchoring](../../Native%20Rust%20port/02%20Tree-sitter%20code%20anchoring.md).
- Raw line-number and `line_range` fallback anchors are intentionally excluded; Phase 1 supports strictly logical Markdown AST containers and whole-file anchoring (`file_sha256` with border `span`).
- Network fetching of upstream repositories or web pages is out of scope; all verification operates strictly over caller-supplied UTF-8 document bytes or offline `--source` trees.

## Rabbit holes

> [!WARNING]
> Keep strictly deterministic verification (`citena.anchor` and `citena.drift`) completely separate from fuzzy recovery (`citena.recovery`), and never assume raw `commonmark-java` per-line `SourceSpan`s match Rust `pulldown-cmark` contiguous ranges without canonical container-span trimming and blockquote/list prefix normalization.

- Do not parse Markdown containers with regular expressions; use `org.commonmark/commonmark >= 0.24.0` (`SourceSpan.getInputIndex()`) behind the `citena.markdown` seam.
- Do not fold single newlines blindly inside `fenced_code` or `table` containers when computing `container_norm_sha256`, and do not leave single soft line wraps unfolded in prose containers (`heading_section`, `paragraph`, `list_item`, `blockquote`).

## Subsystem contract

`02 Anchoring and drift` splits into three deep modules stacked along clean seams: the Markdown AST + canonical UTF-8 container adapter, the deterministic 3-level nested-envelope resolver and RFC 8785 JCS hasher, and the 4-state drift classifier paired with an isolated Bitap (`diff-match-patch`) heuristic recovery module.

## Desired state

- `citena.markdown` isolates `commonmark-java >= 0.24.0` (`getInputIndex()`) behind a pure interface returning logical Markdown containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) with canonical trimmed UTF-8 byte spans, deterministic heading slugs, normative AST plain text, and Setext/ATX heading metadata.
- `citena.hash` and `citena.anchor` compute raw UTF-8 SHA-256 digests, container-kind-aware `container_norm_sha256`, and RFC 8785 JCS canonical JSON digests, resolving 3-level nested envelopes (`raw_markdown` vs `rendered_text`) deterministically over logical Markdown AST containers and whole-file anchors (`file_sha256` with border `span`).
- `citena.drift` classifies every citation into the 4-state drift matrix (`fresh`, `ambient-update`, `context-drift`, `quote-drift`), flags revisions to `rejected` passages and `:watch` paths, redacts private witnesses in diffs, and `citena.recovery` proposes human-reviewable candidate re-anchors via `java-diff-utils` and `org.bitbucket.cowwoc/diff-match-patch`.

### Check

- `test.check` property tests verify UTF-16-to-UTF-8 byte-range translation, trimmed container bounds across blockquotes/lists/tables/Setext headings/CRLF/emoji/CJK, container-kind-aware whitespace normalization, RFC 8785 JCS canonical hashing, and repeated-substring border disambiguation.
- Unit tests verify every cell of the 4-state drift matrix, `rewrap-only` prose rewrapping, whole-file anchoring, `rejected` upstream change alerts, `:watch` gap detection, private-witness diff redaction, and strict isolation of heuristic recovery from `verify`.
