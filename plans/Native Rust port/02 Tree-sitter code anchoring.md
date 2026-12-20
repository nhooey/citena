---
state: proposed
needs:
  - native-rust-core-rewrite
touches:
  - crates/citena/src/treesitter.rs
  - spec/SPEC.md
  - spec/fixtures/
---

# Tree-sitter code anchoring

## Observed state

Phase 1 supports logical Markdown AST containers and whole-file anchors; source code files cannot yet anchor individual syntax forms (functions, Nix attribute bindings, structs, shell functions) independently of surrounding line shifts.

## Desired state

- `citena` supports a `code_form` container anchor kind backed by `tree-sitter` across Clojure, Nix, Rust, Python, and shell grammars.
- Code-form anchors identify syntax nodes by structural path, node kind, and symbol identifier (never raw line numbers), computing `container_exact_sha256`, `container_norm_sha256`, and sub-form `quote_sha256` through the same 4-state drift engine used for Markdown containers.
- `spec/SPEC.md`, `packages.<system>.schemas`, and `spec/fixtures/` include language-agnostic code-form anchoring and drift conformance cases for all five languages.

## Transition

- Extend the container anchor schema and `spec/SPEC.md` with the `code_form` variant and structural addressing rules.
- Implement `tree-sitter` grammar loading and UTF-8 byte-range extraction in `crates/citena/src/treesitter.rs`.
- Add conformance fixtures covering untouched moves, ambient edits, context drift, and quote drift across `.clj`, `.nix`, `.rs`, `.py`, and `.sh` sources.
