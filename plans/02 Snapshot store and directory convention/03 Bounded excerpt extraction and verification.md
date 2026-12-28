---
state: implemented
needs:
  - snapshot-store-schema-and-offline-auto-mounting
touches:
  - src/citena/schema.clj
  - src/citena/snapshot.clj
  - src/citena/drift.clj
  - spec/SPEC.md
  - test/citena/snapshot_test.clj
  - test/citena/drift_test.clj
observed-commit: 313106b
---

# Bounded excerpt extraction and verification

## Observed state

`citena.snapshot` and `citena.drift` assume every local snapshot file is a verbatim copy of the upstream artifact, forcing maintainers to hand-author ad-hoc Markdown excerpts whenever an upstream file is oversized or contains secret-like fixtures that trip `gitleaks`.

## Desired state

- `SourceEntry.snapshot.excerpt` supports deterministic pure extraction specs in `src/citena/schema.clj`:
  - `lines`: inclusive 1-based `[start, end]` line range (`start >= 1`, `end >= start`), normalizing line endings deterministically.
  - `container`: optional structural container selector reusing `:citena/Container` and `citena.parser/extract-container` for extracting only the cited section of an upstream document.
- `citena.snapshot` exposes a pure `extract-excerpt` function that slices candidate upstream UTF-8 bytes deterministically according to `snapshot.excerpt` and returns `{:bytes excerpt-bytes :sha256 ... :upstream_sha256 ...}`.
- During offline `citena.drift` and `citena.snapshot/check-snapshot`, `mode: excerpt` snapshots verify the stored excerpt bytes against `snapshot.sha256` (and any nested container/quote anchors inside the excerpt), while `check-snapshot` applies the declared `excerpt` spec to incoming full-file candidates before comparing hashes and volatility policies.

### Check

- Property and unit tests in `test/citena/snapshot_test.clj` verify `extract-excerpt` determinism, out-of-bounds line range errors, and exclusion of sensitive lines outside the declared `[start, end]` window.
- Drift tests in `test/citena/drift_test.clj` confirm `mode: excerpt` snapshots report `fresh`, `ambient_update`, `context_drift`, and `quote_drift` identically to verbatim snapshots and fail closed on `snapshot.sha256` mismatch.

## Transition

1. Add the closed `excerpt` schema (`lines` / `container`) to `SourceEntry.snapshot` in `src/citena/schema.clj` and require `excerpt` whenever `snapshot.mode` is `excerpt`.
2. Implement pure `extract-excerpt` in `src/citena/snapshot.clj`, delegating structural excerpts cleanly through `citena.parser/extract-container`.
3. Update `citena.snapshot/check-snapshot` and `citena.drift` to apply `extract-excerpt` to full-file refresh candidates while verifying stored excerpt bytes directly offline.
4. Add unit and property tests covering line-range excerpts, container excerpts, and secret-adjacent upstream fixtures.
