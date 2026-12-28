# Decisions — Architecture and contract cleanup

## Reuse and dependency verification

This cleanup deletes custom adapters, reflection helpers, and duplicated glue while staying strictly on pinned libraries already in `deps.edn` with zero new Maven or Nix dependencies.

| Sub-capability | Tier | Pinned library / tool | Verified public API entry point |
| --- | --- | --- | --- |
| Schema registry, decoding, Draft 2020-12 export | 3 | `metosin/malli` (pinned in `deps.edn`) | `malli.core/schema`, `malli.core/decode`, `malli.json-schema/transform` |
| Strict UTF-8 decoding and bounded file reads | 2 | `citena.utf8`, `citena.shell.containment` | `citena.utf8/decode-strict`, `citena.shell.containment/read-bounded-bytes` |
| YAML 1.2 Core Schema parsing and emission | 3 | `org.snakeyaml/snakeyaml-engine` via `citena.yaml` | `citena.yaml/parse-string`, `citena.yaml/emit-string` |
| Unified content parsing seam | 2 | `citena.parser` (`ContentParser` protocol) | `citena.parser/list-containers`, `citena.parser/extract-container`, `citena.parser/render-plain-text` |
| Filesystem walking and atomic writes | 3 | `babashka/fs` `0.5.35` (pinned in `deps.edn`) | `babashka.fs/walk-file-tree`, `babashka.fs/real-path`, `babashka.fs/exists?` |
| CLI subcommand dispatch and option parsing | 3 | `babashka/cli` (pinned in `deps.edn`) | `babashka.cli/dispatch`, `babashka.cli/format-command-help` |

## Implicit models and duplication evidence (`observed-commit: 313106b`)

Every breaking cleanup targets a concrete duplicated source of truth, dual protocol, or reflection hack observed directly in `src/citena/`:

- **Overlapping witness types (`src/citena/schema.clj:309-324`, `369-382`, `432-443`):** `:git_span` and `:git_blob` duplicate `(repo, rev, path, accessed_at)`, and `:experiment` and `:code_experiment` are identical except optional `command` and `snapshot_sha256`.
- **Dead container variant (`src/citena/schema.clj:480-486`):** `:citena/CodeFormContainer` (`:code_form`) has zero parser, zero implementation, and zero fixtures after [ADR 0006](../../docs/adr/0006-defer-native-rust-port.md).
- **Duplicated slicing schema (`src/citena/schema.clj:403-407`, `426`, `496-500`; `src/citena/graph.clj:137-160`):** `:json_pointer` is defined twice (in `OutputScope` and `Container`), and `output_scope` is overlaid across three layers (`Witness`, `SourceEntry`, `Citation`).
- **Dual field and envelope aliases (`src/citena/schema.clj:679-684`, `738-741`; `src/citena/graph.clj:40-48`, `71-74`; `src/citena/api.clj:236-254`):** `IrCitation` accepts both `:id` and `:citation_id` plus `:quote` → `:pinned_text`; `WatchDocument` accepts bare vector or `{:schema_version 1 :watch [...]}`; `graph.clj` accepts 5 duplicate lock-ref key pairs (`:node_ids`/`:nodes`, `:source_ids`/`:sources`, `:witness_ids`/`:witnesses`, `:work_ids`/`:works`, `:synthesis_locks`/`:locks`).
- **Mixed external casing (`src/citena/schema.clj:592-598`, `687-690`, `700`, `798`):** external YAML/JSON keys and enums mix `kebab-case` (`:ambient-update`, `:context-drift`, `:quote-drift`, `:outer-churn-only`, `:stale-inputs`) beside `snake_case` (`:suppressed_outer_churn`, `:watch_gaps`, `:ci_signed`, `:outer_churn_suppressed`).
- **Redundant `witness_id` + top-level `:witnesses`/`:works` (`src/citena/graph.clj:76-114`; `src/citena/api.clj:210-218`):** 1:1 sources must invent both `source_id` and `witness_id`, and `collect-witnesses` reconciles collisions between `sources.yaml` and ad-hoc top-level `:witnesses`.
- **Dual parser protocols and leaky concrete type checks (`src/citena/markdown.clj:18-29`; `src/citena/parser.clj:99-107`, `211-221`; `src/citena/api.clj:41-50`; `src/citena/source_cache.clj:81`, `155`, `187`):** `MarkdownParser` coexists with `ContentParser`, `api.clj` resolves both `:parser`/`:markdown-adapter` and `:parsers`, `source_cache.clj` imports `citena.markdown` for UTF-8 decoding and checks `(instance? HtmlParser ...)`.
- **Duplicated manifest loading and reflection adapter (`src/citena/shell/fs.clj:152-249`; `src/citena/frontends/manifests.clj:58-224`; `src/citena/api.clj:74-103`):** both `fs.clj` and `manifests.clj` duplicate `.yaml`/`.yml`/`.json` fallback tables; `raw-project` accepts 3–4 alias keys per artifact; `adapt-source-store` uses `java.lang.reflect.Method` (`fn-accepts-3-args?`) inside a GraalVM native-image codebase.
- **CLI inconsistency and monolith (`src/citena/cli.clj:1484`, `1505`, `1-1693`):** `--no-drift` duplicates `--graph-only`; `capture` uses `--out-dir` while all other commands use `--out`; `capture` sits at top level apart from `snapshot`; ~700 LOC of pure formatting live inside `cli.clj`.

## Uniform `snake_case` external contracts

- **Decision:** Use `snake_case` for every external YAML/JSON field name and enum token across all schemas, manifests, and reports (`ambient_update`, `context_drift`, `quote_drift`, `outer_churn_only`, `stale_inputs`), keeping idiomatic `kebab-case` strictly for internal Clojure symbols and function options.
- **Drivers:** Eliminates mixed-case structs like `DriftSummary` (which currently mixes `ambient-update` and `watch_gaps` in the same JSON object) and matches JSON Schema / YAML / jq / SQL / Nix attribute-name precedent (`jq .summary.quote_drift` works without quotes).

### Alternatives Considered

- **Keep mixed `kebab-case` statuses and `snake_case` fields:** Rejected because JSON/YAML consumers (`jq`, Nix, Python, Rust) must quote hyphenated keys (`."quote-drift"`) inconsistently beside unquoted `watch_gaps`.
- **Switch all external JSON/YAML keys to `kebab-case`:** Rejected because the overwhelming majority of existing keys (`schema_version`, `source_id`, `file_sha256`, `container_exact_sha256`, `watch_gaps`, `ci_signed`) already follow `snake_case`.

## Separate provenance from slicing

- **Decision:** Keep `Witness` strictly about upstream artifact provenance (identity, repo/rev/path, URL, command, etag, attestation, `code_ref`), remove `output_scope` from `LocalCliWitness`, remove duplicate `json_pointer` from `OutputScope`, and place all anchoring/slicing (`path`, `output_scope`, `container`, `span`, `hashes`, `check_policy`) strictly on `SourceEntry` and `Citation`.
- **Drivers:** Removes a third inheritance layer from `overlay-citation`, eliminates duplicate RFC 6901 schema definitions, and prepares a clean boundary where [02 Snapshot store and directory convention](../02%20Snapshot%20store%20and%20directory%20convention/_0-overview.md) attaches local vendored `snapshot` storage directly onto `SourceEntry` rather than duplicating `snapshot_sha256` across eight witness schemas.

### Alternatives Considered

- **Merge `OutputScope` (`columns`, `border_section`) directly into `Container` as a single vector `containers`:** Rejected for now because `local_cli` stdout commonly chains a CLI projection (`border_section` or `columns`) before a Markdown/HTML/JSON container parse; keeping `output_scope` (CLI-only) distinct from `container` (document AST) keeps the 2-step pipeline explicit without duplicating `json_pointer`.

## YAML-only human manifests

- **Decision:** Accept strictly `.yaml` for human-authored manifests (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`, `watch.yaml`, `ledger.yaml`, `ledgers/*.yaml`), while keeping `.json` strictly for machine-generated lockfiles, reports, and exported schemas (`synth.lock.json`, `provenance.json`, `drift-report.json`, `*.schema.json`).
- **Drivers:** Matches the repository's YAML-everywhere uniformity rule, removes `.yml`/`.json` fallback precedence ambiguity across `citena.shell.fs` and `citena.frontends.manifests`, and shrinks the manifest-loading surface significantly.

### Alternatives Considered

- **Keep `.yml` and `.json` fallbacks on human manifests:** Rejected because fallback chains hide silent shadowing when both `sources.yaml` and `sources.json` exist and double the parsing branches in `fs.clj` and `manifests.clj`.

## Unified `citena snapshot` command group and flag names from precedent

- **Decision:** Move `citena capture` to `citena snapshot capture`, rename `--out-dir` to `--out`, and delete `--no-drift` (retaining `--graph-only`).
- **Precedent:** `citena` already uses `--out` on `build`, `schema export`, and `schema bundle` (matching GNU/POSIX `--out`/`--output` convention); grouping `capture`, `check`, `fetch`, and `refresh` under `citena snapshot` follows `git`/`cargo`/`nix` noun-verb subcommand trees.

### Alternatives Considered

- **Keep `citena capture` as a top-level command beside `citena snapshot fetch`:** Rejected because users have to guess whether acquiring a remote artifact belongs under `capture` or `snapshot`.

## Reflection-free single-shape `:source-store` contract

- **Decision:** Replace `adapt-source-store`'s `java.lang.reflect.Method` arity probe (`fn-accepts-3-args?`) with one canonical `:source-store` contract: either a nested map `{source-id {rel-path bytes-or-str}}` or a 1-arg function `(fn [{:keys [source-id path overlay]}] bytes-or-nil)`.
- **Drivers:** Eliminates Java reflection from a GraalVM `native-image` hot path, makes store composition (`(some-fn explicit-store snapshot-store)`) trivial for [02 Snapshot store and directory convention](../02%20Snapshot%20store%20and%20directory%20convention/_0-overview.md), and lets future fields (`:snapshot`) flow through the request map without changing arity.

### Alternatives Considered

- **Keep 2-arg and 3-arg function overloads via a protocol:** Rejected because a single map-argument function is idiomatic Clojure, extensible without arity breaks, and directly composable with `some-fn`.
