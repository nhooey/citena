---
state: implemented
needs:
  - markdown-ast-and-utf-8-offset-adapter
touches:
  - src/citena/hash.clj
  - src/citena/anchor.clj
  - test/citena/hash_test.clj
  - test/citena/anchor_test.clj
---

# Nested envelope resolver and hasher

## Observed state

No deterministic SHA-256 hashing utilities, container-kind-aware whitespace canonicalizer, RFC 8785 JCS canonical JSON hasher, or 3-level nested-envelope anchor resolver exist in `src/citena/`.

## Desired state

- `src/citena/hash.clj` provides pure, deterministic hashing helpers backed by `java.security.MessageDigest` (`SHA-256`, lowercase hex with `sha256:` prefix):
  - `sha256-bytes` over raw UTF-8 bytes for `file_sha256`, `container_exact_sha256`, and `quote_sha256`.
  - **Container-kind-aware `normalize-whitespace`** powering `container_norm_sha256`:
    - For prose containers (`heading_section`, `paragraph`, `list_item`, `blockquote`): converts CRLF/CR to LF, trims trailing per-line spaces, preserves paragraph breaks (`\n\n+` collapsed to `\n\n`), folds single soft line breaks (`\n`) to a single space, and collapses runs of inline horizontal whitespace so rewrapping prose from 80 to 100 columns leaves `container_norm_sha256` identical.
    - For line-sensitive containers (`fenced_code`, `table`): converts CRLF/CR to LF and trims trailing per-line spaces while preserving all newlines and indentation so semantic code/table indentation edits are never masked.
  - `sha256-canonical-json` serializing data through `cheshire/cheshire` and **`io.github.erdtman/java-json-canonicalization`** (RFC 8785 JCS) so `synth.lock.json` digests match Rust `serde_json_canonicalizer` byte-for-byte across key ordering, numbers, and Unicode escapes.
- `src/citena/anchor.clj` implements strictly deterministic 3-level nested-envelope resolution over raw UTF-8 document bytes and a `citena.markdown` adapter:
  - **Level 1 (File):** computes `file_sha256` over the pinned source file bytes.
  - **Level 2 (Container, optional for whole-file anchors):** locates the logical Markdown AST container by structural address and computes `container_exact_sha256` and `container_norm_sha256`; when `container` is omitted for Phase 1 whole-file anchoring, Level 3 resolves the border `span` directly against the full UTF-8 file bytes verified by `file_sha256` and `quote_sha256` (omitting `container_exact_sha256` and `container_norm_sha256`).
  - **Level 3 (Sub-container span):** extracts the quoted substring inside the container (or whole file) using border-based selectors (`prefix`, `exact` or `start`..`end`, `suffix`, optional `occurrence` index) in the explicit `match_mode` (`raw_markdown` or `rendered_text`), returning structured errors on missing, ambiguous (unindexed duplicate), or mismatched borders with zero fuzzy guessing.
- `test/citena/hash_test.clj` and `test/citena/anchor_test.clj` verify RFC 8785 JCS canonical vectors, prose rewrap invariance vs. code/table newline sensitivity, whole-file anchoring, ambiguous occurrence rejection, and `raw_markdown` vs `rendered_text` extraction via unit and `test.check` property tests.

## Transition

- Implement `src/citena/hash.clj` using `MessageDigest`, container-kind-aware whitespace normalization, and `io.github.erdtman/java-json-canonicalization`.
- Implement `src/citena/anchor.clj` using `citena.markdown`, `citena.hash`, and `citena.result` with zero filesystem I/O.
- Add unit and property tests in `test/citena/hash_test.clj` and `test/citena/anchor_test.clj`.
