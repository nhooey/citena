---
state: implemented
touches:
  - src/citena/parser.clj
  - src/citena/markdown.clj
  - src/citena/markdown/commonmark.clj
  - src/citena/html.clj
  - src/citena/utf8.clj
  - src/citena/source_cache.clj
  - src/citena/anchor.clj
  - src/citena/snapshot.clj
  - src/citena/pin.clj
  - src/citena/api.clj
  - test/
observed-commit: 313106b
---

# Unified parser seam and UTF-8 utilities

## Observed state

`citena.markdown` still defines the legacy `MarkdownParser` protocol and UTF-8 decode helpers imported by non-Markdown namespaces (`citena.source-cache`, `citena.snapshot`), `citena.parser` wraps it in `MarkdownParserAdapter` with `:parser`/`:markdown-adapter` fallback shims, `citena.api` maintains duplicate `resolve-parser` and `resolve-parsers` functions, and `citena.source-cache` branches directly on `(instance? HtmlParser ...)`.

## Desired state

- `citena.parser/ContentParser` is the sole content-parser protocol across Markdown (`commonmark`), HTML (`jsoup`), JSON, CLI scopes, and external NDJSON workers, configured exclusively via `:parsers` with zero `MarkdownParser` protocol, `MarkdownParserAdapter`, or `:parser`/`:markdown-adapter` shims.
- `citena.utf8` owns `->utf8-bytes`, `decode-utf8`, and `decode-input` so `citena.source-cache`, `citena.snapshot`, `citena.html`, `citena.json-parser`, and `citena.markdown` depend on `citena.utf8` directly.
- `citena.source-cache` caches parsed documents strictly through the `citena.parser` seam (via an optional pre-parse capability on `ContentParser`) with zero `instance? HtmlParser` concrete-type checks.

### Check

- `rg` finds zero occurrences of `MarkdownParser`, `MarkdownParserAdapter`, `:markdown-adapter`, or `instance? HtmlParser` under `src/` and `test/`.
- All parser, anchor, drift, pin, snapshot, and external Rust `pulldown-cmark` NDJSON worker tests pass under `clojure -M:test` and `nix flake check`.

## Transition

1. Move `->utf8-bytes`, `decode-utf8`, and `decode-input` from `src/citena/markdown.clj` into `src/citena/utf8.clj` and update callers.
2. Add optional document-parse caching support to `citena.parser/ContentParser`, implement it on `CommonMarkAdapter` and `HtmlParser`, and delete `MarkdownParser`, `MarkdownParserAdapter`, and legacy `:parser`/`:markdown-adapter` resolution.
3. Update `src/citena/source_cache.clj`, `src/citena/anchor.clj`, `src/citena/pin.clj`, `src/citena/api.clj`, and tests to talk exclusively through `citena.parser`.
