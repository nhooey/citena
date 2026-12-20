---
state: proposed
needs:
  - Registry ergonomics and schema composition/goal
touches:
  - src/citena/schema.clj
  - src/citena/hash.clj
  - src/citena/parser.clj
  - src/citena/markdown.clj
  - src/citena/markdown/commonmark.clj
  - src/citena/html.clj
  - src/citena/json_parser.clj
  - src/citena/cli_scope.clj
  - src/citena/anchor.clj
  - src/citena/drift.clj
  - src/citena/recovery.clj
  - src/citena/pin.clj
  - src/citena/api.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/parser_test.clj
  - test/citena/anchor_test.clj
  - test/fixtures/schemas/
observed-commit: 0c1ffc2
---

# Content parser protocol and built-in backends

## Observed state

At `0c1ffc2`, `src/citena/markdown.clj` defines a Markdown-only `MarkdownParser` protocol (`parse-containers`, `extract-headings`, `render-plain-text`) consumed directly by `src/citena/anchor.clj`, `src/citena/drift.clj`, and `src/citena/recovery.clj`, while `src/citena/schema.clj` closes `:citena/Container` over Markdown/code-form kinds and `src/citena/hash.clj` (`normalize-whitespace`) throws on unregistered container kinds.
Prerequisite [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md) adds `citena.html`, `local_cli` `output_scope`, and `citena.pin` on separate format-specific call paths without a unified format-indexed parser registry or a standalone JSON container parser.

## Desired state

- `src/citena/parser.clj` defines one deep, pure `ContentParser` protocol operating strictly on UTF-8 `byte[]` and closed selector maps, returning canonical `citena.result` envelopes:
  - `(list-containers parser raw-bytes opts)` lists addressable containers with format-specific addresses, offsets, and kernel previews for `citena pin --list-containers`.
  - `(extract-container parser raw-bytes selector opts)` resolves a single unambiguous container into `{:kind :address :raw-bytes :text :rendered-text :normalization-mode}` (failing closed on `:anchor/missing-container`, `:anchor/ambiguous-container`, `:anchor/invalid-container`, or `limits.max_file_bytes` / `limits.max_ast_nodes` violations).
  - `(render-plain-text parser raw-bytes selector opts)` produces deterministic plain text for `match_mode: rendered_text` spans and human-readable drift diffs.
- `citena.parser` maintains an immutable format-indexed parser registry (`{:markdown ... :html ... :json ... :cli ...}`) resolved by container `:kind` or explicit source `:format`, allowing callers to inject or override format backends via `:parsers` on `citena.api` while keeping `citena.hash` and `citena.drift/classification-table` strictly outside the parser seam.
- Built-in JVM backends implement `ContentParser` with zero behavioral regressions:
  - `:markdown` (`src/citena/markdown/commonmark.clj`) wraps `commonmark-java` behind `ContentParser` while keeping `citena.markdown` UTF-8 slicing, heading slugification, and byte-replacement utilities intact.
  - `:html` (`src/citena/html.clj`) exposes minimal-kernel `html_element` + `exclude` extraction through `ContentParser`.
  - `:json` (`src/citena/json_parser.clj`) parses UTF-8 JSON offline and resolves closed `:citena/JsonPointerContainer` (`:kind :json_pointer`) selectors registered in `src/citena/schema.clj` and `src/citena/hash.clj` (RFC 6901 pointer projected to RFC 8785 JCS canonical JSON bytes via `citena.hash/canonical-json` for both exact and normalized container kernels, supporting scalar strings and canonical JSON subtrees).
  - `:cli` (`src/citena/cli_scope.clj`) exposes regex-free `output_scope` (`columns`, `json_pointer`, `border_section`) projections through `ContentParser`.
- `src/citena/anchor.clj`, `src/citena/drift.clj`, `src/citena/recovery.clj`, `src/citena/pin.clj`, and `src/citena/api.clj` route all container listing, extraction, and plain-text rendering through `citena.parser` rather than branching on concrete format namespaces.
- `spec/SPEC.md` and `spec/fixtures/` specify the `ContentParser` contract, format dispatch table, and JSON pointer + JCS container conformance cases (`case.yaml`).

### Check

- Unit and `test.check` property tests in `test/citena/parser_test.clj` and `test/citena/anchor_test.clj` verify format registry dispatch, built-in `:markdown`, `:html`, `:json`, and `:cli` backends, caller `:parsers` overrides on `citena.api`, and fail-closed errors for unknown formats, malformed UTF-8, or oversized inputs.
- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/{citations,sources,ir}.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas` covering `:citena/JsonPointerContainer` and rejecting malformed RFC 6901 pointers or unknown keys.
- JSON pointer container fixtures confirm key-reordered or whitespace-reformatted JSON outside the pointed path classifies as `ambient-update` (exit `0`), while edits inside the pointed JCS subtree classify as `context-drift` or `quote-drift`.
- `nix flake check` passes offline with zero regressions across `checks.<system>.tests`, `checks.<system>.schemas`, and `checks.<system>.conformance-cli`.

## Transition

1. Define `ContentParser`, the canonical container result map, and the immutable format registry lookup in `src/citena/parser.clj` before touching callers.
2. Add `:citena/JsonPointerContainer` to `:citena/Container` in `src/citena/schema.clj` (with valid/invalid YAML 1.2 fixtures under `test/fixtures/schemas/`) and register `:json_pointer` in `src/citena/hash.clj` (`normalize-whitespace`) before implementing `ContentParser` adapters for `:markdown` (`commonmark-java`), `:html` (`citena.html`), `:cli` (`output_scope`), and `:json` (`src/citena/json_parser.clj`).
3. Refactor `src/citena/anchor.clj`, `src/citena/drift.clj`, `src/citena/recovery.clj`, `src/citena/pin.clj`, and `src/citena/api.clj` to dispatch exclusively through `citena.parser` and accept `:parsers` in API options.
4. Add `test/citena/parser_test.clj`, JSON container conformance fixtures under `spec/fixtures/`, and protocol documentation in `spec/SPEC.md`.
