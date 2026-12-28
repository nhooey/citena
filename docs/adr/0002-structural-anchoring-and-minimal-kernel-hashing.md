# ADR 0002 — Structural anchoring and minimal-kernel hashing

- **Status:** Accepted.
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Strict structural anchoring (no raw line-number or `line_range` anchors)

Phase 1 anchors Markdown via logical AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`), HTML via minimal-kernel DOM containers (`html_element`), CLI stdout via `output_scope`, and non-Markdown files via whole-file anchoring (`file_sha256` plus border `span` and `quote_sha256`), deferring source-code syntax-node anchoring (`tree-sitter` `code_form`) to a future `citena.parser` external worker if needed (see [ADR 0006](0006-defer-native-rust-port.md)).

- **Rejected — raw line-number / `line_range` fallback:** any unrelated insertion, deletion, or rewrapping above a cited passage shifts line numbers, turning harmless ambient edits into false `quote-drift` or silently slicing unrelated lines while leaking warning and exit-code special cases across resolver, drift, CLI, and conformance specs.

## 2. Canonical cross-language Markdown slicing and explicit `match_mode`

`commonmark-java` emits per-line UTF-16 `SourceSpan`s excluding trailing newlines, whereas Rust `pulldown-cmark` `into_offset_iter()` yields contiguous UTF-8 byte `Range<usize>` slices that commonly include trailing newlines and blank separators.
To guarantee identical SHA-256 digests across Clojure and Rust:

- `citena.markdown.commonmark` builds a UTF-16-to-UTF-8 byte offset table once per document and slices raw UTF-8 bytes with canonical trimmed trailing bounds and consistent outer quote/list prefix stripping, verified by the Rust `pulldown-cmark` parity test over `spec/fixtures/`.
- `container_norm_sha256` is container-kind-aware: prose containers fold soft line breaks and inline whitespace runs so rewrapping stays `rewrap-only`, whereas line-sensitive containers (`fenced_code`, `table`) normalize line endings and trailing spaces without folding newlines.
- Border span matching makes `match_mode` explicit (`raw_markdown` default to preserve inline formatting during `transclude`; `rendered_text` optional for semantic `cite`/`diverge` tolerant of cosmetic Markdown syntax edits like `*em*` vs. `_em_`).

## 3. Two-tier webpage DOM-subset scoping (`html_element` + `exclude`)

Webpage snapshots use a two-tier model centered on minimal-kernel content hashing:

- **Tier 1 (preferred when available):** clean Markdown snapshots (`.md` / `llms.txt`) anchored via Markdown AST containers with zero extra parser dependencies.
- **Tier 2 (raw HTML minimal-kernel container):** closed `:citena/HtmlElementContainer` (`:kind :html_element`, `:selector`, optional `:exclude`, optional `:occurrence`) backed by `org.jsoup/jsoup` (MIT, zero mandatory runtime transitive dependencies) on JVM and paired with Rust `scraper` (ISC, Servo `html5ever` + `selectors`) in Phase 2.
  Both `selector` and `exclude` are restricted to the deterministic standard CSS selector subset common to `jsoup` and `scraper`.
  `container_exact_sha256` hashes the UTF-8 bytes of the unnormalized stripped `rendered_text` kernel (after pruning `<script>`, `<style>`, `<noscript>`, `<template>`, comments, and `exclude`-matched descendants on a cloned subtree) and `container_norm_sha256` hashes whitespace-normalized text of that same kernel, with Level 3 spans matching in `match_mode: rendered_text`.

- **Rejected — hashing canonical HTML markup for `container_exact_sha256`:** breaks on CSS-in-JS class hash rotation (`class="css-a1b2c3"`), `data-*` attributes, and wrapper `<div>`/`<span>` refactors, causing false `context-drift` under `--strict` while forcing both Clojure and Rust to maintain byte-identical canonical HTML serializers.
- **Rejected — Tier 1 only (external HTML-to-Markdown conversion):** couples hash stability to third-party HTML-to-Markdown converter heuristics and leaves raw HTML snapshots without Level 2 `context-drift` isolation.
- **Rejected — regex tag stripping or `jsoup`-specific pseudo-selectors (`:contains()`, `:matches()`, `:has()`):** fails on malformed HTML5/entities, introduces backtracking hazards, and breaks byte-for-byte parity with Rust `scraper`.

## 4. Regex-free `local_cli` output scoping (`output_scope`)

`:citena/LocalCliWitness` (and per-citation overrides) supports an optional closed discriminated union `output_scope` with three deterministic, regex-free projection modes: `columns` (1-based indices or header names with explicit `whitespace` or single-character `delimiter` and optional literal row-key match), `json_pointer` (RFC 6901 serialized via RFC 8785 JCS), and `border_section` (literal `start`/`end` line markers).

- **Rejected — regex capture groups (`pattern` + `group`):** introduces catastrophic backtracking hazards and subtle dialect divergence between `java.util.regex` and Rust `regex`.
- **Rejected — JSONPath / jq query languages:** drags a heavy query grammar into both Clojure and Rust conformance suites when RFC 6901 + RFC 8785 JCS covers deterministic projection cleanly.
- **Rejected — witness-only `output_scope` without per-citation overrides:** forces registries to duplicate the same `LocalCliWitness` entry once per claimed feature row or help section.
- **Rejected — folding CLI scoping into `:citena/Container`:** leaks non-document CLI projection fields into `citations.schema.json`'s document container union even when one canonical projection applies to the whole source entry.

## 5. Offline read-only `citena pin` kernel inspection and YAML 1.2 emission

`citena pin` combines container discovery (`--list-containers`), kernel preview (`--preview`, including per-selector `exclude` match counts), optional deterministic `--auto-borders` (only when paired with explicit `--occurrence N`), structured ambiguity diagnostics, and verified YAML 1.2 snippet emission (via `org.snakeyaml/snakeyaml-engine` `Dump`) into one read-only subcommand backed by pure `citena.pin`, running round-trip `:fresh` verification before returning exit `0`.

- **Rejected — in-place manifest editing (`citena pin --write`):** rewrites user-authored YAML comments, key ordering, and multi-file IR layouts while coupling pinning to filesystem mutation.
- **Rejected — separate `citena inspect` and `citena pin` top-level subcommands:** duplicates identical source-mounting, container, `exclude`, and `output_scope` CLI flags.
- **Rejected — auto-selecting the first occurrence on ambiguous spans:** silently risks pinning the wrong passage instead of failing closed with candidate offsets and surrounding context.
- **Rejected — hand-formatted YAML string templates:** introduces quoting bugs around multiline blocks, colons, and YAML 1.1 scalars (`yes`, `on`) when `snakeyaml-engine` `Dump` is already pinned.
