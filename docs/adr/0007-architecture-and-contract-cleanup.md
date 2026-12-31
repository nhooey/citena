# ADR 0007 — Clean-break 0.x architecture and contract cleanup

- **Status:** Accepted (updated: emitted artifacts standardized on YAML 1.2 — `provenance.yaml` and `drift-report.yaml` — while exported JSON Schemas remain `.schema.json`, and the unused `citena.synth` / synthesis-lockfile subsystem was subsequently pruned).
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Unified witness set, provenance/slicing separation, and `snake_case` contracts

During `citena`'s 0.x unstable era, accumulated overlapping witness types, mixed key casings, and legacy aliases were removed outright rather than carried behind compatibility shims:

- **Non-redundant witness kinds:** `git_span` and `git_blob` collapsed into `git_file`, `code_experiment` and `experiment` collapsed into `experiment`, and dead `:code_form` was removed from `:citena/Container` (deferred in [ADR 0006](0006-defer-native-rust-port.md)).
- **Provenance separated from slicing:** `output_scope` was removed from `LocalCliWitness` and duplicate `json_pointer` was removed from `OutputScope` (remaining solely in `:citena/Container`), so `Witness` describes upstream artifact provenance only while `SourceEntry` and `Citation` own anchoring and slicing.
- **Optional `witness_id` and single catalog owner:** `sources.yaml` is the sole owner of `works`, `profiles`, and `sources` (dropping top-level `:works` and `:witnesses` inputs), and `witness_id` is optional on `SourceEntry.witness` (defaulting to the `source_id` map key for 1:1 sources).
- **Uniform `snake_case` external contracts and zero field aliases:** all external YAML/JSON keys and enum tokens use `snake_case` (`ambient_update`, `context_drift`, `quote_drift`, `outer_churn_only`, `stale_inputs`); `IrCitation` uses `id` and `pinned_text`; `WatchDocument` requires `{schema_version: 1, watch: [...]}`; and `citena.graph` accepts strictly canonical lock-reference keys (`node_ids`, `source_ids`, `witness_ids`, `work_ids`, `synthesis_locks`).

- **Rejected — keeping mixed `kebab-case`/`snake_case` keys or deprecated field aliases:** forces downstream JSON/YAML consumers (`jq`, Nix, Python, Rust) to quote inconsistent keys and doubles validation/maintenance branches.

## 2. Single `ContentParser` seam and `citena.utf8` utilities

The legacy `citena.markdown/MarkdownParser` protocol, `MarkdownParserAdapter`, and `:parser`/`:markdown-adapter` shims were removed in favor of `citena.parser/ContentParser` (plus optional `CachedContentParser` for pre-parsed document reuse across `CommonMarkAdapter` and `HtmlParser`, eliminating `instance? HtmlParser` checks in `citena.source-cache`).
UTF-8 byte conversion and strict decoding (`->utf8-bytes`, `decode-utf8`, `decode-input`) moved from `citena.markdown` into `citena.utf8`.

## 3. YAML-only human manifests, unified loading pipeline, and 1-arg `:source-store`

Human-authored manifests standardize strictly on `.yaml` (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`, `watch.yaml`, `watch.lock.yaml`, `ledger.yaml`, `ledgers/*.yaml`), while emitted artifacts (`provenance.yaml`, `drift-report.yaml`) later standardized on YAML 1.2 as well (and the unused synthesis lockfile was pruned), keeping `.json` strictly for exported Draft 2020-12 JSON Schemas.
`citena.shell.fs/read-project-dir` feeds one pure `citena.frontend` + `citena.api/load-project` pipeline (deleting duplicated `.yml`/`.json` probing and `:*-yaml`/`:*-json`/`:synth_lock`/`:ledger` aliases), and `:source-store` uses one reflection-free contract — a nested map `{source-id {rel-path bytes-or-str}}` or a 1-arg `(fn [{:keys [source-id path overlay]}] bytes-or-nil)` — deleting `java.lang.reflect.Method` (`fn-accepts-3-args?`) from the GraalVM `native-image` path.

## 4. Consolidated `citena snapshot` CLI and deep-module internal splits

- **CLI consolidation:** `citena capture` moved to `citena snapshot capture --out` (unifying `--out` across all commands and removing `--out-dir` and `--no-drift`), and pure rendering moved into `src/citena/cli/format.clj` behind the thin `src/citena/cli.clj` dispatch shell.
- **Deep-module splits:** oversized core namespaces delegate cleanly to focused internal modules behind their existing public facades — `citena.schema` (`schema.json-schema`, `schema.bundle`), `citena.graph` (`graph.query`), and `citena.drift` (`citena.watch`).
