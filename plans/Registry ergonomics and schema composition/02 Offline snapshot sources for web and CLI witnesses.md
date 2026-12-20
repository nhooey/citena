---
state: implemented
needs:
  - unanchored-witness-drift-classification
touches:
  - src/citena/schema.clj
  - src/citena/drift.clj
  - src/citena/privacy.clj
  - src/citena/shell/sources.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/drift_test.clj
  - test/citena/schema_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Offline snapshot sources for web and CLI witnesses

## Observed state

`src/citena/schema.clj` defines optional `:snapshot_sha256`, `:retrieved_at`, and `:archive_url` on `:citena/WebDocWitness` with no HTTP cache metadata (`etag`, `last_modified`), and defines no snapshot digest fields on `:citena/LocalCliWitness`.
`src/citena/drift.clj` ignores `:snapshot_sha256` during drift evaluation and requires `:span` and `:hashes` on every mounted citation, rejecting unanchored snapshot-only witnesses as `:invalid-anchor`.
`src/citena/privacy.clj` (`redact-map-fields`) replaces `:path` only for `local_file` witnesses rather than private `web_doc` or `local_cli` snapshot entries.

## Desired state

- `:citena/WebDocWitness` accepts optional `etag` and `last_modified` string metadata alongside `url`, `snapshot_sha256`, `retrieved_at`, and `archive_url`, and `:citena/LocalCliWitness` accepts optional `snapshot_sha256` (captured stdout digest) and `stderr_sha256`.
- A `web_doc` or `local_cli` source entry that declares a relative `path` and is mounted via read-only `--source <id>=<dir>` resolves strictly inside `citena.shell.sources` path, symlink, and `limits.max_file_bytes` containment with zero network I/O and zero subprocess execution.
- Tier 1 webpage snapshots captured as clean Markdown (upstream `.md` / `llms.txt` or external capture-time article extraction) anchor directly with Markdown AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) and border `span` selectors with zero additional parser dependencies; raw HTML DOM-subset container anchoring lives in [06 HTML DOM-subset container anchoring](06%20HTML%20DOM-subset%20container%20anchoring.md).
- When a mounted `web_doc` or `local_cli` snapshot citation declares an anchor (`span` + `hashes`, with optional `container` or `output_scope`), `citena.drift` evaluates the standard 4-state nested-envelope hash truth table against the mounted snapshot bytes rather than hard-failing on `snapshot_sha256` mismatch:
  - Level 1 compares observed raw snapshot bytes against `hashes.file_sha256` (and, when `witness.snapshot_sha256` is also declared, requires both to match for `file-match? = true`, treating `snapshot_sha256` as the Level 1 whole-snapshot provenance baseline).
  - Whole-file or `snapshot_sha256` divergence caused by non-cited webpage refresh churn (CSRF nonces, analytics hashes, `"Updated 2m ago"` timestamps, nav chrome, cookie banners) with unchanged container and quote hashes classifies as `ambient-update` (`:ambient-edit`, exit `0`) rather than `quote-drift`.
  - Strict whole-snapshot integrity workflows escalate whole-file churn to failure via `drift.fail_on: [quote-drift, ambient-update]` or unanchored snapshot-only witnesses.
- `quote-drift` with reason `:snapshot-mismatch` (exit `1`) is reserved strictly for unanchored snapshot-only witnesses (mounted `web_doc` or `local_cli` snapshot carrying `snapshot_sha256` with `container`, `span`, and `hashes` all omitted) whose raw mounted bytes diverge from `snapshot_sha256`; matching bytes classify as `fresh` (`:unchanged`, exit `0`).
- Malformed partial anchors (declaring `container` or `span` without required `span` + `hashes`) still fail deterministically as `quote-drift` / `:invalid-anchor`.
- When no `--source` mount is provided for a `web_doc` or `local_cli` witness without local anchor hashes (or when a mounted snapshot carries neither `snapshot_sha256` nor anchor `hashes`), `citena.drift` retains the `:unanchored` classification.
- Private `web_doc` and `local_cli` snapshot entries redact `:path` in `citena.privacy` consistently alongside `local_file` witnesses.

### Check

- `check-jsonschema` and `com.networknt/json-schema-validator` validate `test/fixtures/schemas/sources.{valid,invalid}.yaml` and `test/fixtures/schemas/drift-report.{valid,invalid}.yaml` against Nix-generated `packages.<system>.schemas` covering `WebDocWitness` (`snapshot_sha256`, `etag`, `last_modified`), `LocalCliWitness` (`snapshot_sha256`, `stderr_sha256`), and `:snapshot-mismatch`.
- Drift unit and property tests in `test/citena/drift_test.clj` confirm:
  - Anchored mounted `web_doc` and `local_cli` snapshots (Markdown AST container + border `span` and whole-file `span`) classify as `fresh` on matching bytes, `ambient-update` (`:ambient-edit`, exit `0`) when outer webpage bytes / `snapshot_sha256` churn while container and quote digests hold, `context-drift` on container edits outside the quote, and `quote-drift` when the quote changes.
  - Unanchored snapshot-only witnesses (`snapshot_sha256` with no `container`/`span` + `hashes`) classify as `fresh` on matching bytes and `quote-drift` / `:snapshot-mismatch` (exit `1`) on raw byte edits.
  - Adding `ambient-update` to `drift.fail_on` fails anchored snapshots on whole-file churn when strict whole-snapshot integrity is requested.
- Containment and privacy tests confirm vendored snapshot paths reject `..` traversal, escaping symlinks, and files exceeding `limits.max_file_bytes` with exit code `2`, and redact private `web_doc` / `local_cli` `:path` values.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli`.

## Transition

1. Finalize the vendored-snapshot binding convention and `snapshot_sha256` Level 1 baseline semantics in [`_1-decisions.md`](_1-decisions.md#offline-vendored-snapshot-layout-and-snapshot_sha256-semantics) and extend `:citena/WebDocWitness`, `:citena/LocalCliWitness`, and `:citena/DriftReason` in `src/citena/schema.clj`.
2. Update `citena.drift` so anchored mounted snapshots (`span` + `hashes`) run the 4-state nested-envelope hash table with `snapshot_sha256` folded into Level 1 `file-match?` (`ambient-update` on non-cited churn), while unanchored snapshot-only witnesses (`snapshot_sha256` with no `container`/`span` + `hashes`) compare raw bytes directly (`fresh` vs. `quote-drift` / `:snapshot-mismatch`).
3. Update `citena.privacy` (`redact-map-fields`) so private `web_doc` / `local_cli` snapshot entries redact `:path` consistently alongside `local_file` witnesses (`citena.schema/decode` handles witness decoding automatically via `malli.transform/json-transformer`).
4. Update `test/fixtures/schemas/sources.{valid,invalid}.yaml` and `test/fixtures/schemas/drift-report.{valid,invalid}.yaml` (validated against Nix-generated `packages.<system>.schemas` under `checks.<system>.schemas`), add offline snapshot and webpage-churn conformance fixtures (`case.yaml`) under `spec/fixtures/`, and document Tier 1 Markdown snapshot conventions and `snapshot_sha256` semantics in `spec/SPEC.md`.
