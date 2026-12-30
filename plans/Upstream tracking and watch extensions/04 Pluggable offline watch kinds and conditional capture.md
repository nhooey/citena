---
state: implemented
needs:
  - fragment-routing-and-structured-thread-snapshots
  - mutable-ref-cursors-and-rewrite-provenance
touches:
  - src/citena/watch.clj
  - src/citena/schema/definitions.clj
  - src/citena/schema/invariants.clj
  - src/citena/shell/fs.clj
  - src/citena/shell/capture_cmd.clj
  - src/citena/cli/snapshot.clj
  - src/citena/drift.clj
  - src/citena/api.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/
observed-commit: ff009e1
---

# Pluggable offline watch kinds and conditional capture

## Observed state

`citena.watch` is closed to single-tree `file_glob` rules with baselines hand-edited inside `watch.yaml`, and `citena.shell.capture-cmd` sends no `ETag` (`If-None-Match`) / `If-Modified-Since` conditional headers from `$XDG_CACHE_HOME/citena/fetch-cache.yaml` and cannot handle `304 Not Modified` responses.

## Desired state

- `WatchEntry` in `src/citena/schema/definitions.clj` and `src/citena/watch.clj` dispatches on `:kind` (defaulting to `:file_glob`) across four pure offline VCS/forge-neutral built-in watch kinds plus a caller-registered `:watch-evaluators` plugin seam (matching `:source-providers` and `:parsers`):
  - `file_glob`: file inventory glob matching (`:added`, `:modified`).
  - `vcs_refs`: pinned vs. observed `{ref_name -> rev}` map plus optional ref glob (`refs/tags/*`, `refs/heads/*`, bookmarks) detecting `:added`, `:deleted`, `:fast_forward`, and `:non_fast_forward` updates across any VCS.
  - `thread`: pinned watermark (`state`, `labels`, `draft`, `merged_at`, `last_comment_id`, `comment_count`) vs. observed canonical structured thread snapshot detecting `:state_changed`, `:labels_changed`, and `:comments_added` across any forge or mailing list.
  - `json_collection`: generic keyed-array diff (`pointer`, `key_field`, `pinned_keys` / `pinned_hashes`) over any canonical JSON snapshot so external account/repo/gist/search feeds plug into `citena watch` cleanly without network logic in core.
- `citena` supports inline pinned baselines in `watch.yaml` (concise convention for small repos) alongside an optional committed `watch.lock.yaml` (mirroring `synth.lock.yaml`) separating authored watch rules from machine-updatable cursors and watermarks.
- `citena.shell.capture-cmd` resolves fetch URLs via provider `fetch_url_template` / `presentation_url_template` (zero hardcoded GitHub URLs), reads `etag` / `last_modified` from `$XDG_CACHE_HOME/citena/fetch-cache.yaml` for `conditional_http` providers, forwards them alongside `previous_rev` and resolved `stores` hints in the plugin request JSON, updates the cache on response, and handles `{not_modified: true}` (`304`) cleanly without slicing, hashing, or writing snapshots.

### Check

- Unit and property tests in `test/citena/watch_test.clj` verify all four built-in watch kinds (`file_glob`, `vcs_refs`, `thread`, `json_collection`), custom `:watch-evaluators` registration, and `watch.lock.yaml` merging purely offline with deterministic sorting and zero network I/O.
- `test/citena/capture_cmd_test.clj` and `test/citena/cli_test.clj` verify template-driven fetch URL resolution, `If-None-Match` (`etag`) cache forwarding, and `not_modified: true` no-op refresh behavior with zero mutations to `sources.yaml`.
- `checks.<system>.schemas` validates updated `watch.schema.json`, `watch-lock.schema.json` (if exported), and `drift-report.schema.json` fixtures.

## Transition

1. Extend `:citena/WatchEntry` and `:citena/WatchGap` in `src/citena/schema/definitions.clj` with `:kind` (`file_glob`, `vcs_refs`, `thread`, `json_collection`, plus custom evaluator kinds) and add optional `watch.lock.yaml` loading in `citena.shell.fs` / `citena.frontends.manifests`.
2. Implement pure offline evaluators for `vcs_refs`, `thread`, and `json_collection` plus `:watch-evaluators` dispatch in `src/citena/watch.clj` and wire snapshot-backed watch inputs in `citena.api` / `citena.drift`.
3. Wire provider `fetch_url_template` and `$XDG_CACHE_HOME/citena/fetch-cache.yaml` into `citena.shell.capture-cmd` request/response handling (`etag`, `last_modified`, `previous_rev`, `stores`, `not_modified`, `ancestry_status`) and update `citena.cli.snapshot` refresh reporting.
4. Add unit, schema, and CLI conformance tests and update `spec/SPEC.md`.
