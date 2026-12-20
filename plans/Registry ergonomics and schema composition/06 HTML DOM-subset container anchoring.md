---
state: implemented
needs:
  - offline-snapshot-sources-for-web-and-cli-witnesses
touches:
  - deps.edn
  - deps-lock.json
  - src/citena/schema.clj
  - src/citena/html.clj
  - src/citena/anchor.clj
  - src/citena/hash.clj
  - src/citena/drift.clj
  - src/citena/recovery.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/html_test.clj
  - test/citena/anchor_test.clj
  - test/citena/drift_test.clj
  - test/citena/recovery_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# HTML DOM-subset container anchoring

## Observed state

`src/citena/schema.clj` defines `:citena/Container` strictly for Markdown AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) plus Phase 2 `code_form`, while `src/citena/anchor.clj`, `src/citena/drift.clj` (`current-container-text`), and `src/citena/recovery.clj` (`propose-candidates`) route all non-nil `:container` maps exclusively through `citena.markdown`.
Vendored raw HTML webpage snapshots therefore fall back to whole-file spans, losing Level 2 container isolation and exposing citations to false drift from unrelated HTML chrome, CSS class hashes, wrapper DOM tags, inline scripts, comments, and embedded widgets.

## Desired state

- `:citena/Container` in `src/citena/schema.clj` (exported to Nix-generated `citations.schema.json`, `sources.schema.json`, `ir.schema.json`, and `defs.schema.json` under `packages.<system>.schemas`) includes an optional closed `:citena/HtmlElementContainer` variant (`{:kind :html_element :selector non-empty-string :exclude {:optional true} [:vector {:min 1} non-empty-string] :occurrence {:optional true} [:int {:min 1}]}`).
- `src/citena/html.clj` parses UTF-8 HTML5 bytes strictly offline and in-memory via `org.jsoup/jsoup` (`1.24.1`, MIT license, zero mandatory runtime transitive dependencies; compile-time `org.jspecify/jspecify` `provided` only) pinned in `deps.edn` and `deps-lock.json`, never performing network I/O (`Jsoup.connect` forbidden) and enforcing `limits.max_file_bytes` and `limits.max_ast_nodes`.
- Both `html_element.selector` and every entry in optional `html_element.exclude` accept only the deterministic standard CSS selector subset shared between `org.jsoup/jsoup` (`1.24.1` on JVM) and Rust `scraper` (`0.29.0`, ISC license, Servo `html5ever` + `selectors` in [Native Rust port](../Native%20Rust%20port/_0-overview.md))—tag, `#id`, `.class`, attribute selectors, descendant/child/sibling combinators, and standard structural pseudo-classes—rejecting `jsoup`-proprietary and regex pseudo-selectors (`:contains`, `:matches`, `:matchesOwn`, `:has`) and malformed syntax with `:anchor/invalid-container`.
- Container resolution enforces unambiguous single selection and deterministic subtree pruning on a cloned copy of the selected element before plain-text extraction:
  - Zero matches or an out-of-range 1-based `:occurrence` returns `:anchor/missing-container`, and multiple matches without `:occurrence` return `:anchor/ambiguous-container`.
  - If any `exclude` selector matches the selected container root element itself, resolution fails closed with `:anchor/invalid-container`.
  - All descendant elements matched by default non-content tags (`<script>`, `<style>`, `<noscript>`, `<template>`) or any selector in `exclude` (for example, `[".copy-button", "nav.toc", ".last-updated", "time"]`) are collected against the intact cloned subtree before removal (order-independent across sibling selectors) and detached alongside HTML comments.
  - Zero matches for an individual `exclude` selector are valid and non-failing (so upstream removal of a noisy widget never causes drift), while pruning that leaves an empty or whitespace-only text kernel fails closed with `:anchor/invalid-container`.
- A normative HTML plain-text walker strips irrelevant DOM hierarchy uniformly and deterministically so quotes spanning multiple elements (for example, consecutive `<p>` tags inside a section) produce an identical minimal text kernel across `org.jsoup/jsoup` and Rust `scraper`:
  - Transparent structural wrappers (`<div>`, `<section>`, `<article>`, `<main>`, `<header>`, `<footer>`, `<aside>`, `<nav>`, `<figure>`, `<details>`) flatten child blocks seamlessly, and whitespace-only inter-block text nodes between block siblings are ignored so wrapper refactors and HTML tag re-indentation produce zero byte change.
  - Block elements (`<p>`, `<h1>`–`<h6>`, `<blockquote>`, `<pre>`, `<figcaption>`, `<dt>`, `<dd>`, lists, tables) separate cleanly with `"\n\n"`, list items (`<li>` in `<ul>`/`<ol>`) and table rows (`<tr>` in `<table>`/`<thead>`/`<tbody>`/`<tfoot>`) join with `"\n"`, table cells (`<td>`/`<th>`) join with `" | "`, `<pre>` preserves internal whitespace verbatim (normalizing `\r\n`/`\r` to `\n` and trimming one trailing `\n`), inline tags (`<span>`, `<a>`, `<strong>`, `<b>`, `<em>`, `<i>`, `<code>`, `<mark>`, `<del>`, `<ins>`, `<sub>`, `<sup>`, `<small>`, `<kbd>`, `<samp>`, `<var>`, `<abbr>`, `<cite>`, `<q>`, `<time>`) flatten seamlessly via direct child concatenation, `<br>` emits `"\n"`, and leaf block or table-cell boundaries trim leading and trailing ASCII whitespace.
- Selected DOM subtrees map onto `citena`'s 3-level nested-envelope hash model and 4-state drift table purely through the stripped text kernel with zero canonical HTML markup serialization:
  - **Level 1 (`file_sha256`):** SHA-256 of the full raw UTF-8 HTML snapshot bytes (with `witness.snapshot_sha256` as Level 1 baseline), so edits outside the selected DOM subtree (CSRF nonces, analytics scripts, cookie banners, nav chrome, `"Updated 2m ago"` footers) classify as `ambient-update` (exit `0`).
  - **Level 2 (`container_exact_sha256`, `container_norm_sha256`):** `container_exact_sha256` hashes the UTF-8 bytes of the unnormalized stripped `rendered_text` kernel emitted by the normative HTML plain-text walker before prose whitespace folding, and `container_norm_sha256` hashes `citena.hash/normalize-whitespace` (`:html_element` in `prose-container-kinds`) applied to that same stripped text kernel.
    CSS class rotation (`class="css-a1b2c3"`), `data-*` attribute churn, wrapper `<div>`/`<span>` refactors, non-content `<script>`/`<style>`/`<noscript>`/`<template>`/comment edits, and mutations inside `exclude`-matched widgets inside `selector` preserve both Level 2 digests verbatim and classify as `ambient-update` (exit `0` even under `--strict`), while line-rewrapping visible prose inside the container classifies as `context-drift` (`:rewrap-only`) and visible non-cited prose edits classify as `context-drift` (`:semantic-edit`).
  - **Level 3 (`quote_sha256`):** exact or border `span` selectors match against the stripped `rendered_text` kernel (`match_mode: rendered_text`), supporting multi-element quotes across `<p>` or other block boundaries and rejecting `match_mode: raw_markdown` on `html_element` containers with `:anchor/invalid-match-mode`.
- `citena.drift` (`current-container-text` and unified diff generation) and `citena.recovery` (`propose-candidates`) dispatch `:html_element` containers through `citena.html` instead of `citena.markdown/parse-containers`, rendering stripped plain-text diffs, computing matching minimal-kernel Level 2 hashes on recovery proposals, and preserving `citena.privacy` redaction.
- `spec/SPEC.md` and `spec/fixtures/` specify the allowed standard CSS selector subset, `exclude` pruning semantics, and normative HTML plain-text walker for byte-for-byte JVM-versus-Rust conformance parity with no canonical HTML markup serializer required.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/{citations,sources,ir}.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas` covering valid `html_element` containers (with and without `exclude` and `occurrence`) and rejecting unknown keys, empty selectors, empty `exclude` vectors, or non-positive occurrences.
- Unit and `test.check` property tests in `test/citena/html_test.clj`, `test/citena/anchor_test.clj`, `test/citena/drift_test.clj`, and `test/citena/recovery_test.clj` confirm:
  - Arbitrary HTML mutations outside `selector` (rotating `<meta name="csrf-token">`, analytics `<script>` hashes, nav menus, `"Updated 2m ago"` footers) AND harmless markup churn inside `selector` (CSS class rotation `class="css-a1b2c3"`, `data-*` attributes, wrapper `<div>`/`<span>` refactors, `<script>`/`<style>`/`<noscript>`/`<template>`/comment edits, and mutations inside `exclude`-matched widgets such as `[".copy-button", "nav.toc", ".last-updated", "time"]`) leave `container_exact_sha256`, `container_norm_sha256`, and `quote_sha256` identical and classify as `ambient-update` (exit `0` even under `--strict`).
  - Quotes spanning multiple `<p>` elements (and mixed headings, lists, `<pre>`, and tables) resolve cleanly over the stripped `rendered_text` kernel; rewrapping visible prose inside the subtree classifies as `context-drift` (`:rewrap-only`), editing non-cited visible prose classifies as `context-drift` (`:semantic-edit`), and editing the cited span or breaking `selector` classifies as `quote-drift` (exit `1`).
  - Non-standard or regex pseudo-selectors (`:contains`, `:matches`, `:has`) in `selector` or `exclude`, `exclude` matching the selected root or emptying the kernel, `match_mode: raw_markdown`, zero/ambiguous matches, and DOM trees exceeding `limits.max_ast_nodes` fail closed with structured `citena.result` errors.
  - `citena.recovery/propose-candidates` handles `:html_element` containers via `citena.html` without routing raw HTML through `citena.markdown/parse-containers`, producing minimal-kernel Level 2 hashes and respecting `citena.privacy` redaction.
- `nix flake check` passes offline including `clj-nix` lock validation (`deps-lock.json`), `checks.<system>.schemas`, and `checks.<system>.conformance-cli` with HTML DOM-subset conformance fixtures (`case.yaml`) under `spec/fixtures/`.

## Transition

1. Settle Tier 1 only versus Tier 1 + Tier 2 minimal-kernel `html_element` containers in [`_1-decisions.md`](_1-decisions.md#webpage-dom-subset-scoping) before pinning `org.jsoup/jsoup` `1.24.1` in `deps.edn` and regenerating `deps-lock.json` via `deps-lock`.
2. Add `:citena/HtmlElementContainer` (including optional `:exclude`) to `:citena/Container` in `src/citena/schema.clj` and add `:html_element` to `prose-container-kinds` in `src/citena/hash.clj`.
3. Implement pure offline HTML5 parsing, standard CSS selector subset validation, cloned-subtree `exclude` and non-content pruning (`<script>`, `<style>`, `<noscript>`, `<template>`, HTML comments), and the normative HTML plain-text walker in `src/citena/html.clj`, returning canonical container nodes whose `:raw-bytes`, `:text`, and `:rendered-text` all carry the unnormalized stripped text kernel while enforcing `limits.max_ast_nodes`.
4. Dispatch `:html_element` container resolution in `src/citena/anchor.clj` (rejecting `match_mode: raw_markdown` with `:anchor/invalid-match-mode`), `src/citena/drift.clj` (`current-container-text`), and `src/citena/recovery.clj` (`propose-candidates`) so failure diffs and recovery proposals render stripped minimal-kernel text and honor `citena.privacy` redaction.
5. Update `test/fixtures/schemas/*.yaml`, add HTML DOM-subset and `exclude` conformance fixtures (`case.yaml`) under `spec/fixtures/`, and document the normative CSS subset, `exclude` pruning rules, and HTML plain-text walker in `spec/SPEC.md`.
