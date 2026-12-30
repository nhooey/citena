# citena specification

This document defines the language-agnostic algorithms, wire formats, privacy invariants, and CLI contract for `citena`.
Any compliant implementation—whether JVM Clojure or native Rust—must produce byte-for-byte identical outputs and SHA-256 digests across `spec/fixtures/` (each case described by `case.yaml`) and conform to the Draft 2020-12 schemas exported by `citena schema export` (published as `packages.<system>.schemas`).

## Encoding and UTF-8 byte indexing

- All source documents, manifests, and emitted artifacts are decoded strictly as UTF-8 with malformed sequences rejected.
- All byte offsets (`byte_start`, `byte_end`) are zero-based half-open `[start, end)` indices into the raw UTF-8 byte array of the document.
- Parsers whose native source spans use UTF-16 code units (such as `commonmark-java` via `SourceSpan.getInputIndex()`) must translate offsets through a per-document UTF-16-to-UTF-8 byte table before slicing raw bytes.
- All SHA-256 digests use lowercase hexadecimal prefixed with `sha256:` (`^sha256:[0-9a-f]{64}$`).

## Canonical Markdown container slicing

Compliant implementations parse Markdown with CommonMark plus GFM tables and strikethrough extensions enabled.

### Logical container kinds

| Container kind    | Addressing fields                                                                 | Notes                                                                                                    |
| ----------------- | --------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| `heading_section` | `heading_path`, optional `occurrence`                                             | Top-level heading through immediately before the next top-level heading of equal or lesser level, or EOF |
| `paragraph`       | Optional `heading_path`, `index`, optional `occurrence`                           | Includes logical paragraphs inside tight and loose list items                                            |
| `list_item`       | Optional `heading_path`, `index`, optional `occurrence`                           | Bullet or ordered list item                                                                              |
| `blockquote`      | Optional `heading_path`, `index`, optional `occurrence`                           | Single or nested blockquote                                                                              |
| `fenced_code`     | Optional `heading_path`, optional `lang`, `index`, optional `occurrence`          | Language is the first whitespace-separated token of the info string                                      |
| `table`           | Optional `heading_path`, `index`, optional `occurrence`                           | GFM table block                                                                                          |
| `html_element`    | `selector`, optional `exclude`, optional `inherit_exclude`, optional `occurrence` | Offline HTML5 DOM-subset container hashed purely via the normative HTML plain-text walker                |
| `json_pointer`    | `pointer` (RFC 6901)                                                              | Offline JSON container serialized via RFC 8785 JCS                                                       |

Raw line-number and `line_range` anchors are forbidden.

### Trimmed container bounds

Every container slice trims trailing `\r` (`0x0D`), trailing `\n` (`0x0A`), and trailing inter-block blank separator lines containing only ASCII space (`0x20`) or horizontal tab (`0x09`) bytes.
Trailing spaces on the final non-blank content line are preserved verbatim.

### Nested prefix stripping

Inner blocks nested inside `blockquote` or `list_item` ancestors are reconstructed line by line across `[first_line, last_line]`, preserving original line endings (`\r\n`, `\r`, or `\n`) and trimming trailing bounds afterward.
Each enclosing ancestor strips exactly one level per line in outer-to-inner order:

- **`blockquote`:** strip up to 3 leading ASCII spaces, a `>` marker, and either one space or one tab (expanding any remaining tab column stop at multiples of 4 into spaces); lazy continuation lines without `>` pass through unchanged.
- **`list_item` (first line):** strip up to 3 leading ASCII spaces, the bullet (`-`, `*`, `+`) or ordered (`digits` followed by `.` or `)`) marker, and up to `max(1, content_indent - after_marker)` columns of whitespace, expanding partial tabs at 4-column stops.
- **`list_item` (continuation lines):** strip up to `content_indent` columns starting at column 0, expanding partial tabs at 4-column stops.

### Tight list item parity rule

In CommonMark AST semantics, text inside tight list items represents a logical paragraph even though HTML renderers omit `<p>` tags.
Parsers that omit `Paragraph` events inside tight `ListItem` blocks (such as Rust `pulldown-cmark`) must construct an implicit `paragraph` container for each contiguous inline run directly inside a `list_item` (delimited by block children or the end of the item) and wrap those inline nodes as a paragraph during plain-text rendering.
This guarantees identical container lists, byte spans, exact digests, normalized digests, and `rendered_text` digests across `commonmark-java` and `pulldown-cmark`.

### Container ordering and indexing

- `heading_section` containers span from a top-level heading's trimmed byte start to the next top-level heading of level `<= current_level` (or EOF).
- Block containers are indexed sequentially from `0` per `(kind, heading_path)` in AST preorder.
- The combined container list sorts by `(byte_start, kind == heading_section ? 0 : 1, nested ? 1 : 0, byte_end)`.

## Heading slugification and Setext rebasing

### Heading slugification

Heading slugs are computed deterministically:

1. Apply Unicode NFKC normalization.
2. Lowercase using root locale rules (Unicode default lowercasing without locale tailoring).
3. Collapse maximal runs of non-alphanumeric code points into a single ASCII hyphen `-`.
4. Trim leading and trailing hyphens, falling back to `"section"` when empty.
5. Deduplicate colliding headings in document order by appending `-1`, `-2`, and so on, skipping candidates already claimed by literal suffixed headings.

### AST-safe heading rebasing

Heading rebasing edits only top-level `Heading` AST byte spans so lines starting with `#` inside fenced code blocks remain untouched:

- Setext headings shifted to H1 or H2 remain Setext unless `normalize-atx?` is enabled.
- Setext headings shifted to H3 through H6 always convert to ATX (`### ...`).
- Overflow mode `:clamp` clamps target levels to `1..6`; overflow mode `:error` returns an error when any shifted level falls outside `1..6`.

## Normative AST plain-text walker

`rendered_text` is computed by walking AST nodes recursively:

| Node kind                                                                                           | Output rule                                                   |
| --------------------------------------------------------------------------------------------------- | ------------------------------------------------------------- |
| `Text`, `Code`                                                                                      | Literal node text                                             |
| `SoftLineBreak`                                                                                     | Single ASCII space `" "`                                      |
| `HardLineBreak`                                                                                     | Single LF `"\n"`                                              |
| `Emphasis`, `StrongEmphasis`, `Strikethrough`, `Link`, `Image`, `Heading`, `Paragraph`, `TableCell` | Direct concatenation of children                              |
| `FencedCodeBlock`, `IndentedCodeBlock`                                                              | Literal body with one trailing `\r\n`, `\n`, or `\r` stripped |
| `TableRow` (and `pulldown-cmark` `TableHead`)                                                       | Cell outputs joined with `" \| "`                             |
| `TableHead` (when wrapping `TableRow`), `TableBody`, `TableBlock`, `BulletList`, `OrderedList`      | Non-blank child outputs joined with `"\n"`                    |
| `Document`, `BlockQuote`, `ListItem`                                                                | Non-empty child outputs joined with `"\n\n"`                  |
| `HtmlInline`, `HtmlBlock`, `ThematicBreak`                                                          | Empty string `""`                                             |

## Normalization and canonical JSON

### Container-kind-aware whitespace normalization

`container_norm_sha256` hashes the UTF-8 bytes of the normalized container text:

- **Prose (`heading_section`, `paragraph`, `list_item`, `blockquote`, `html_element`):** convert CRLF and CR to LF, strip trailing spaces and tabs on each line, collapse runs of two or more newlines to paragraph breaks `\n\n`, fold single newlines to a single space, collapse horizontal whitespace runs to a single space, trim each paragraph, drop empty paragraphs, and join with `\n\n`.
- **Line-sensitive (`fenced_code`, `table`):** convert CRLF and CR to LF and strip trailing spaces and tabs on each line while preserving all newlines and indentation.

### RFC 8785 JCS canonical JSON hashing and deterministic YAML 1.2 emission

Structured canonical JSON outputs and `json_pointer` container slices are serialized per RFC 8785 (JSON Canonicalization Scheme) using UTF-8 bytes so digests remain strictly invariant to map key ordering and numeric representation.
Citena-owned emitted reports (`provenance.yaml` and `drift-report.yaml`) are emitted as deterministic, key-sorted, block-style UTF-8 YAML 1.2 with a trailing `\n` via `citena.yaml/emit-string` for readable git diffs and pull-request reviews.

## Border selectors and whole-file anchoring

Anchors validate three concentric envelopes:

1. `file_sha256`: SHA-256 of the complete raw source file bytes.
2. Optional structural `container`: when present, both `container_exact_sha256` and `container_norm_sha256` must be present; for whole-file anchors (`container` omitted), both container hashes must be omitted.
3. `span`: either `{exact, match_mode}` or `{start, end, match_mode}`, with optional `prefix`, `suffix`, and 1-based `occurrence`.

`match_mode` is mandatory and explicit:

- `raw_markdown`: searches raw container Markdown bytes (or full decoded UTF-8 file text for whole-file anchors).
- `rendered_text`: searches the normative AST plain-text walker output.

Unbordered or ambiguous multiple matches fail with `ambiguous_span` unless `occurrence` or tighter `prefix`/`suffix` borders disambiguate a single match.

## Drift classification and watch gaps

Every structural anchor resolves into the 4-state truth table below:

| `file` match | `container_exact` match | `container_norm` match | `quote` match | Status           | Reason          | `rewrap_only` |
| ------------ | ----------------------- | ---------------------- | ------------- | ---------------- | --------------- | ------------- |
| `true`       | `true`                  | `true`                 | `true`        | `fresh`          | `unchanged`     | `false`       |
| `false`      | `true`                  | `true`                 | `true`        | `ambient_update` | `ambient_edit`  | `false`       |
| any          | `false`                 | `true`                 | `true`        | `context_drift`  | `rewrap_only`   | `true`        |
| any          | any                     | `false`                | `true`        | `context_drift`  | `semantic_edit` | `false`       |
| any          | any                     | any                    | `false`       | `quote_drift`    | `quote_changed` | `false`       |

Missing files, missing/ambiguous containers, missing/ambiguous spans, border mismatches, missing sources, and invalid anchors classify as `quote_drift` with their specific `reason`.
Whole-file anchors evaluate `container_exact` and `container_norm` as `true`.
When a citation carries `disposition: rejected` and drifts to `context_drift` or `quote_drift`, `rejected_alert` is set to `true`.
Watch rules report unpinned (`added`) or hash-changed (`modified`) files matching declared glob patterns against the source inventory.

### Parse-once source cache and layered short-circuit evaluation

Drift evaluation threads a pure, immutable per-run source cache (zero global mutable state, zero cross-run disk state) across all citations in a run:

- Each unique `(source_id, path)` is fetched from the read-only source store, validated strictly as UTF-8 within `limits.max_file_bytes`, and SHA-256 hashed at most once.
- Each Markdown AST (`citena.markdown`) or HTML5 `jsoup` DOM (`citena.html`) is lazily parsed at most once on first Level 2 or Level 3 access.
- Each distinct `(source_id, path, container, output_scope, extraction_policy)` Level 2 kernel and digest pair is computed at most once.

`drift.check_mode` (shipped default `layered` in `resources/citena/defaults.yaml`, or `full` via `--full-audit` / `:check-mode :full`) selects between layered short-circuiting and exhaustive evaluation:

- **Pre-short-circuit guards:** unanchored witnesses, snapshot-only witnesses, missing source files, invalid UTF-8 or oversized files, missing or malformed `span`/`match_mode` (including `html_element` with `raw_markdown`), malformed containers, missing `hashes`, and incomplete or mismatched container-hash pairs fail deterministically before any short-circuit is attempted (`evaluated_to: none`, `short_circuited: false`).
- **Level 1 → Level 2 short-circuit:** under `layered`, when observed `file_sha256` equals pinned `hashes.file_sha256` and also equals `SourceEntry.snapshot.sha256` whenever `snapshot.sha256` is declared, evaluation terminates immediately as `fresh` (`reason: unchanged`, `evaluated_to: file`, `short_circuited: true`) with zero AST or DOM parsing and truthful partial `observed_hashes` (`{file_sha256}`).
- **Level 2 → Level 3 short-circuit:** under `layered`, when Level 1 differs and the citation declares a Level 2 boundary (`container` or `output_scope`), evaluation resolves the cached Level 2 kernel and short-circuits before Level 3 span extraction (`evaluated_to: container`, `short_circuited: true`) if and only if the Level 2 exact digest matches AND the target is closed under Level 2 exact hashing: `raw_markdown` Markdown containers (`container_exact_sha256` match, partial `observed_hashes: {file_sha256, container_exact_sha256}`), `html_element` containers (`container_exact_sha256` match over the stripped `rendered_text` kernel), or spanless `local_cli` `output_scope` projections (`quote_sha256` match).
- **Soundness exclusions:** Level 2 never short-circuits when `container_exact_sha256` mismatches (even if `container_norm_sha256` matches, because prose rewrapping can break `raw_markdown` exact spans or mutate quote digests) and never short-circuits Markdown `match_mode: rendered_text` (because outer link-reference definitions `[ref]: url` can change rendered text inside a container without modifying raw container bytes).
- **Exhaustive `--full-audit` (`full`) mode:** retains the parse-once source and container cache while disabling both short-circuits so every applicable Level 1, Level 2, and Level 3 digest is recomputed against the 16-row truth table, catching hand-edited or corrupted manifests.
  Single-citation `citena.drift/evaluate-citation` defaults to `full` when `:check-mode` is omitted, and `citena pin` explicitly passes `:check-mode :full` during round-trip self-verification.
- **Deterministic telemetry (`DriftStats`):** every `DriftReport` emits wall-clock-free `stats` (`sources_loaded`, `files_parsed`, `containers_evaluated`, `short_circuited_file`, `short_circuited_container`, `full_span_evaluations`), and every `DriftItem` emits `evaluated_to` (`file | container | span | none`) and `short_circuited` (`boolean`) alongside truthful partial `observed_hashes` containing only digests actually computed.

### Per-source check policies and reusable volatility profiles

Reusable volatility profiles and per-source/per-citation check policies decouple static files from dynamic web and CLI snapshots without duplicating site-wide DOM exclusion lists:

- **Shipped baseline profiles (`resources/citena/defaults.yaml` under `drift.profiles`):** `static-file` (`outer_churn: report`), `volatile-web` (`outer_churn: suppress`), and `volatile-cli` (`outer_churn: suppress`), with zero defaults hardcoded in implementation code.
- **Catalog-local profiles and sparse overlays:** `sources.yaml` accepts optional top-level `profiles:` (`SourceProfile` maps with optional acyclic single-parent `extends`, `outer_churn`, `html_exclude`, and `html_exclude_extra`), `SourceEntry` accepts optional `profile` and sparse `check_policy`, and `Citation` / `IrCitation` accept optional sparse `check_policy`.
  All `html_exclude` and `html_exclude_extra` entries must conform to the deterministic standard CSS selector subset shared with `html_element`.
- **Deterministic precedence and list composition:** policies resolve strictly in order `static-file` baseline → acyclic `extends` profile chain (root to leaf) → `SourceEntry.check_policy` → `Citation.check_policy`.
  Setting `html_exclude` replaces inherited `html_exclude` (allowing `html_exclude: []` to clear defaults), whereas `html_exclude_extra` appends additional exclusions deduplicated in deterministic order.
- **Additive HTML container exclusions:** for `html_element` containers, effective DOM exclusions union the resolved policy's `html_exclude` with `container.exclude` (deduplicated preserving order: policy → container) unless the container sets `inherit_exclude: false`.
- **Fail-closed graph validation and hash invalidation:** `citena.graph` rejects unknown `profile` or `extends` aliases (`graph/unknown-profile`), `extends` inheritance cycles including self-`extends` (`graph/profile-cycle` with canonical lexicographically rotated cycle paths), and any resolved anchored citation (declaring `span` or `hashes`) whose effective `outer_churn` is `suppress` while lacking a hash-verified Level 2 boundary (`container` or spanless `output_scope`, rejecting whole-file anchors and `output_scope` + `span` anchors without a `container` via `graph/suppress-requires-level2-boundary`).
  Unanchored and snapshot-only witnesses referencing volatile profiles remain valid, and whole-file citations on mixed sources may explicitly override `check_policy: {outer_churn: report}`.
  Overriding citation-level `check_policy` or `inherit_exclude` in a way that alters effective extraction rules invalidates inherited Level 2 and Level 3 `hashes` (preserving `file_sha256`), whereas reporting-only `outer_churn` overrides preserve inherited hashes.
- **Cross-pipeline parity:** `citena.source-cache`, `citena.drift`, `citena.pin` (`citena pin --sources sources.yaml --source-id <id>`), and `citena.recovery` share the identical effective policy resolver so container cache keys incorporate effective exclusions and pinned digests match verification and recovery digests byte-for-byte.

### Bounded inline volatility normalization (`ignore_spans`)

When structural DOM `html_element.exclude` or `local_cli` `output_scope` cannot isolate a bare inline dynamic fragment inside an otherwise relevant block (such as `"(page rendered 2026-12-20 15:04 UTC)"` inside `<p>`), `CheckPolicy` and `SourceProfile` accept an optional non-empty `ignore_spans` vector of closed `IgnoreSpan` rules (`{start, end, optional max_chars}`) inheriting via list-replace semantics:

- **Hard upper bound:** `limits.max_ignore_span_chars` (default `128` in `resources/citena/defaults.yaml`) caps every rule's `max_chars` (and supplies the default when `max_chars` is omitted); rules declaring `max_chars > limits.max_ignore_span_chars` fail closed with `:policy/ignore-span-max-chars-exceeded`.
- **Level 2 boundary requirement:** `citena.graph` and `citena.policy/validate-citation-policy` reject `ignore_spans` on whole-file anchored citations lacking both `container` and `output_scope` (`graph/ignore-spans-requires-level2-boundary`), while permitting unanchored and snapshot-only witnesses.
- **Deterministic single-paragraph linear scan:** applied rule-by-rule in declared order strictly inside the extracted Level 2 text kernel prior to computing `container_exact_sha256`, `container_norm_sha256`, and Level 3 spans (and incorporated into `extraction-policy` for inherited hash invalidation and container cache keying).
  Matching is strictly regex-free literal `start` and `end` scanning in `O(n)` time per rule using monotonic lookahead pointers; a match is valid if and only if `end` occurs after `start` before the next paragraph break (`"\n\n"` or `"\r\n\r\n"`) and total span length inclusive of `start` and `end` is `<= effective_max_chars` Unicode scalar values (code points).
  Unclosed, over-limit, or cross-paragraph `start` occurrences are emitted verbatim and scanning resumes immediately after `start` so upstream format shifts surface deterministically as `context_drift` rather than swallowing prose.
- **Canonical visible sentinel and fail-closed empty kernel:** each bounded match is replaced with the fixed visible sentinel `"[citena:volatile]"` (never `""`, preventing accidental flanking-word concatenation).
  If scrubbing leaves an empty or whitespace-only semantic text kernel (either blank text or only `"[citena:volatile]"` sentinels and whitespace after matching), extraction fails closed with `:anchor/invalid-container`.
- **Cross-pipeline parity and auditing:** `citena.drift`, `citena.recovery`, `citena.pin` (including `citena pin --preview`), and `citena.snapshot` apply the identical scrubber, surfacing per-rule match counts (`ignore_span_counts`) and visible `"[citena:volatile]"` sentinels in previews and recovery candidates.

### Quiet outer-churn reporting and audit observability

When an anchored citation declares a hash-verified Level 2 boundary (`container` or spanless `output_scope`), its effective `outer_churn` policy is `suppress`, Level 1 bytes differ (`file_match == false`), Level 2 `container_exact_sha256` (or spanless `output_scope` `quote_sha256`) matches (and Level 3 holds when evaluated), and `--no-suppress` (`:no-suppress? true`) is not active:

- **Classification and summary:** `citena.drift` classifies the item with `status: fresh`, `reason: outer_churn_suppressed`, `outer_churn_suppressed: true`, and `failed: false` (even when `drift.fail_on` includes `ambient_update` and even under `--strict`), and increments `summary.suppressed_outer_churn` on `DriftSummary`.
  `context_drift` and `quote_drift` are never suppressed.
- **Quiet default human output (`citena verify`, `citena drift`):** appends `(suppressed-outer=N)` to the summary line only when `N > 0`, and omits suppressed-outer citation lines from default per-item listings while continuing to print all actionable findings (`quote_drift`, `context_drift`, unexpected `ambient_update`, `unanchored`, and `rejected_alert`).
- **Observability escape hatches:** passing `--show-suppressed` (or configuring `drift.show_suppressed: true` in `citena.yaml`, shipped default `false`) displays suppressed-outer items tagged `[outer_churn_suppressed]` without altering exit codes or statuses.
  Passing `--no-suppress` disables `outer_churn: suppress` globally so every Level 1 byte change evaluates through the raw 4-state truth table as `ambient_update` (`reason: ambient_edit`, `summary.suppressed_outer_churn == 0`).
- **Complete JSON audit trail:** `--format json` always emits `reason: outer_churn_suppressed`, `outer_churn_suppressed: true`, `evaluated_to`, `short_circuited`, truthful partial `observed_hashes`, `summary.suppressed_outer_churn`, and deterministic `stats` regardless of human verbosity flags, with universal `citena.privacy` redaction intact.

### Offline snapshot refresh gating (`citena snapshot check`)

`citena.snapshot/check-snapshot`, `citena.api/check-snapshot`, and the offline read-only `citena snapshot check` subcommand compare caller-supplied candidate UTF-8 bytes for `(source_id, path)` against all matching project citations (or the source's default `container` / `output_scope` when zero citations yet reference that file) under the effective volatility policy with zero filesystem mutation and zero network I/O:

| Verdict            | `raw_changed` | `kernel_changed` | `should_update`                                                                                                                                              | Conditions                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| ------------------ | ------------- | ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `identical`        | `false`       | `false`          | `false`                                                                                                                                                      | Candidate `file_sha256` matches every pinned `file_sha256` and declared `SourceEntry.snapshot.sha256` (or mounted baseline `file_sha256` for a zero-citation source omitting `snapshot.sha256`) with `files_parsed == 0`                                                                                                                                                                                                                                              |
| `outer_churn_only` | `true`        | `false`          | `false` when effective `outer_churn` is `suppress` (or `--kernel-only`); `true` when any matching citation has `outer_churn: report` without `--kernel-only` | Candidate bytes differ while every anchored citation on `(source_id, path)` declares a hash-verified Level 2 boundary (`container` or spanless `output_scope`) and verifies unchanged at Level 2 (or zero-citation source's Level 2 kernel matches mounted baseline kernel)                                                                                                                                                                                           |
| `kernel_changed`   | `true`        | `true`           | `true`                                                                                                                                                       | At least one citation classifies as `context_drift` or `quote_drift`, or any anchored citation lacks a hash-verified Level 2 boundary (whole-file anchor or `output_scope` + `span` without `container`) while raw bytes differ, or an unanchored snapshot-only source's bytes differ from `SourceEntry.snapshot.sha256`, or a zero-citation source lacks a mounted baseline kernel or Level 2 boundary while raw bytes differ (fail-safe even under `--kernel-only`) |

Reports conform to closed `:citena/SnapshotCheckReport` (exported as `snapshot-check.schema.json` in `packages.<system>.schemas`), attach `affected_citation_ids`, per-citation drift items with `citena.privacy`-redacted unified diffs, `observed_file_sha256`, optional VCS-neutral rewrite provenance (`ancestry_status` conforming to `:citena/AncestryStatus` `fast_forward` | `non_fast_forward` | `unrelated` | `unknown`, `previous_rev`, and `observed_rev`), and deterministic `DriftStats`.
Candidate loading enforces `citena.shell.sources` path and symlink containment, `limits.max_file_bytes`, and strict UTF-8 decoding.
`citena snapshot check` exits `0` when `should_update` is `false`, `1` when `should_update` is `true`, and `2` on CLI usage errors, unknown `source_id`, missing or oversized `--candidate`, invalid UTF-8, schema/policy errors, or path/symlink containment violations.

### Anchored vs. unanchored witness classification

Anchored citations (`vcs_file`, `local_file`, any provider with `code_ref_target: true`, witnessless structural citations, or any citation declaring local `span` + `hashes`) always evaluate strictly through the 4-state hash truth table and fail as `quote_drift` with reason `missing_file` when their source document is absent.
Unanchored non-local witnesses (`discussion`, `change_request`, `ci_run`, `web_doc`, `local_cli`, `experiment`, `bibliographic`, `external` declaring none of `container`, `span`, or `hashes`) partition before the missing-file fallback:

| Witness kind                                                                                        | Mounted local file | `snapshot.sha256`                 | Status        | Reason               | Default `failed` |
| --------------------------------------------------------------------------------------------------- | ------------------ | --------------------------------- | ------------- | -------------------- | ---------------- |
| Snapshot-backed provider (`snapshot_backed: true`, or any non-local witness with `path`/`snapshot`) | Absent             | Any                               | `unanchored`  | `no_local_snapshot`  | `false`          |
| Non-snapshot-backed witness (`bibliographic`, no `path`)                                            | Absent             | Absent                            | `unanchored`  | `unanchored_witness` | `false`          |
| Snapshot-backed witness                                                                             | Present            | Present (matches raw bytes)       | `fresh`       | `unchanged`          | `false`          |
| Snapshot-backed witness                                                                             | Present            | Present (diverges from raw bytes) | `quote_drift` | `snapshot_mismatch`  | `true`           |
| Non-local witness                                                                                   | Present            | Absent                            | `unanchored`  | `unanchored_witness` | `false`          |

Malformed partial anchors on non-local witnesses (declaring `container` or `span` without required `span` + `hashes`) fail deterministically as `quote_drift` with reason `invalid_anchor`.
`unanchored` items report `failed: false` by default (including under `--strict`) and escalate to failure only when `unanchored` is explicitly listed in `drift.fail_on`.
`DriftSummary` always reports the `unanchored` counter alongside `fresh`, `ambient_update`, `context_drift`, and `quote_drift`.

### Offline vendored snapshots for `web_doc` and `local_cli`

- `WebDocWitness` keeps `url` optional alongside `locators[]`, `archive_url`, and scholarly `accessed_at`, while vendored snapshot bytes and digests live under `SourceEntry.snapshot` and rotating HTTP freshness metadata (`etag`, `last_modified`, `fetched_at`) lives strictly in ephemeral `$XDG_CACHE_HOME/citena/fetch-cache.yaml`.
- `LocalCliWitness` accepts optional `stderr_sha256` digests alongside `command`, `tool`, `version`, `observed_at`, and `exit_code`, while captured stdout snapshot digests live under `SourceEntry.snapshot`.
- Vendored snapshots bind strictly through `citena/snapshots/` auto-mounting or read-only `--source <id>=<dir>` mounts and relative `path` containment (rejecting `..` traversal, escaping symlinks, and files exceeding `limits.max_file_bytes` with exit code `2`) with zero network I/O and zero subprocess execution.
- Tier 1 webpage snapshots stored as clean Markdown anchor directly with standard Markdown AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) and border `span` selectors.
- For anchored mounted snapshots (`span` + `hashes`, with optional `container`), Level 1 `file_match` requires raw snapshot bytes to match both `hashes.file_sha256` and (when declared) `SourceEntry.snapshot.sha256`; whole-snapshot churn outside an unchanged container and quote classifies as `ambient_update` (`ambient_edit`, exit `0`) unless callers opt into `drift.fail_on: [quote_drift, ambient_update]`.
- `quote_drift` with reason `snapshot_mismatch` (exit `1`) is reserved strictly for unanchored snapshot-only sources (mounted `web_doc` or `local_cli` carrying `SourceEntry.snapshot.sha256` with `container`, `span`, and `hashes` all omitted) whose raw mounted bytes diverge from `snapshot.sha256`.

### Local CLI output scoping selectors (`output_scope`)

`SourceEntry`, `Citation`, `IrCitation`, and `Anchor` accept an optional closed discriminated union `output_scope` (overlaid with precedence `citation` > `source_entry`) that deterministically projects raw UTF-8 `local_cli` stdout before hashing and span resolution.
Overriding `output_scope` on a citation invalidates inherited `container_exact_sha256`, `container_norm_sha256`, and `quote_sha256` while preserving `file_sha256`.
When `output_scope` is present, `file_sha256` hashes raw stdout bytes, and `quote_sha256` hashes either the matched `span` inside the projected text or the entire projected string when `span` is omitted.
Changes outside the declared `output_scope` classify as `ambient_update` (`ambient_edit`, exit `0`), whereas changes inside the projected slice classify as `quote_drift` (exit `1`) with unified diffs computed over the scoped projection and redacted per `citena.privacy`.

Two regex-free projection modes are supported:

- **`columns`:** normalize `\r\n` and `\r` to `\n`, split into lines, and skip blank lines (empty or ASCII space/tab only when `delimiter: whitespace`; empty lines `""` when `delimiter` is a literal single character).
  Split each row either on maximal runs of ASCII space (`0x20`) and horizontal tab (`0x09`) with leading/trailing horizontal whitespace trimmed (`delimiter: whitespace`), or strictly on the literal single-character `delimiter` preserving empty cells.
  When `header_row` is `true` (row `1`) or a 1-based positive integer `N`, read row `N` as header names and treat subsequent rows as data rows; named string columns in `columns` or `key_column` require `header_row` and fail closed on missing or duplicate header names.
  Optional `key_column` and `row_key` (required together) filter data rows to exact literal matches in `key_column` and fail closed on zero matches or out-of-range indices.
  Select requested 1-based indices or header names in declared order, join columns per row with `" "` (`join: space`, default) or `"\t"` (`join: tab`), and join rows with `"\n"` (no trailing newline).
- **`border_section`:** normalize `\r\n` and `\r` to `\n` and extract the literal substring bounded by `start` and `end` (with optional `prefix`, `suffix`, and 1-based `occurrence`) using the same deterministic, regex-free disambiguation rules as `BorderSpan`.

Out-of-range column indices, missing or duplicate header names, unmatched `row_key` filters, empty projections, and missing or ambiguous `border_section` markers fail closed with structured `:scope/*` errors (`quote_drift` in drift evaluation) without fuzzy heuristics.

## HTML DOM-subset container anchoring (`html_element`)

Raw HTML webpage snapshots support an optional closed container variant (`{:kind :html_element :selector "<css>" :exclude [...] :occurrence N}`) parsed strictly offline and in-memory (`org.jsoup/jsoup` on JVM paired with Rust `scraper` in Phase 2), enforcing `limits.max_file_bytes` and `limits.max_ast_nodes` with zero network I/O.

### Deterministic standard CSS selector subset

Both `html_element.selector` and every entry in optional `html_element.exclude` must conform strictly to the deterministic standard CSS selector subset shared between `org.jsoup/jsoup` and Rust `scraper`:

- **Simple selectors:** type tags (`*` or CSS identifiers without namespace prefixes), `#id`, `.class`, and attribute selectors `[attr]` or `[attr <op> value]` where `<op>` is one of `=`, `^=`, `$=`, `*=`, or `|=`.
- **Combinators and lists:** descendant whitespace, child `>`, adjacent sibling `+`, general sibling `~`, and comma-separated selector lists.
- **Structural pseudo-classes:** `:root`, `:empty`, `:first-child`, `:last-child`, `:only-child`, `:first-of-type`, `:last-of-type`, `:only-of-type`, `:nth-child(An+B)`, `:nth-last-child(An+B)`, `:nth-of-type(An+B)`, `:nth-last-of-type(An+B)`, and non-nested `:not(<selector-list>)`.
- **Forbidden syntax:** `jsoup`-proprietary and regex pseudo-selectors (`:contains`, `:containsOwn`, `:containsData`, `:containsWholeText`, `:containsWholeOwnText`, `:matches`, `:matchesOwn`, `:matchesWholeText`, `:matchesWholeOwnText`, `:has`, `:lt`, `:gt`, `:eq`, `:matchText`), pseudo-elements (`::before`, `::after`), proprietary or regex attribute operators (`[attr~=...]`, `[attr!=...]`, `[^prefix]`), `An+B of S` clauses, namespace prefixes (`ns|tag`), and malformed CSS fail closed with `:anchor/invalid-container`.

### Selection and cloned-subtree pruning

1. Zero selector matches or an out-of-range 1-based `occurrence` fail closed with `:anchor/missing-container`; multiple matches without `occurrence` fail closed with `:anchor/ambiguous-container` (exposing candidate occurrences and offsets).
2. Resolution clones the selected element before pruning so inspection and repeated evaluation never mutate the parsed DOM.
3. If any `exclude` selector matches the selected container root element itself, resolution fails closed with `:anchor/invalid-container`.
4. All default non-content descendants (`<script>`, `<style>`, `<noscript>`, `<template>`), HTML comments, and descendants matched by any `exclude` selector are collected against the intact cloned subtree before detaching so sibling `exclude` selectors are order-independent.
5. Zero matches for an individual `exclude` selector are valid and non-failing; pruning that leaves an empty or whitespace-only text kernel fails closed with `:anchor/invalid-container`.

### Normative HTML plain-text walker and minimal-kernel hashing

| HTML node or tag group                                                                                                                                                                                                                                                                                  | Output rule                                                                                                                  |
| ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------- |
| Transparent structural wrappers (`<div>`, `<section>`, `<article>`, `<main>`, `<header>`, `<footer>`, `<aside>`, `<nav>`, `<figure>`, `<details>`, `<dl>`, `<body>`, `<html>`)                                                                                                                          | Flatten child blocks seamlessly; whitespace-only inter-block text nodes between block siblings are ignored                   |
| Block elements (`<p>`, `<h1>`–`<h6>`, `<blockquote>`, `<pre>`, `<figcaption>`, `<dt>`, `<dd>`, `<summary>`, `<caption>`, lists, tables)                                                                                                                                                                 | Separate non-empty blocks with `"\n\n"`                                                                                      |
| Lists (`<ul>`, `<ol>`) and table rows (`<tr>` inside `<table>`, `<thead>`, `<tbody>`, `<tfoot>`)                                                                                                                                                                                                        | Join non-empty `<li>` items and `<tr>` rows with `"\n"`                                                                      |
| Table cells (`<td>`, `<th>`)                                                                                                                                                                                                                                                                            | Trim leading and trailing ASCII whitespace (`[ \t\n\f\r]`) per cell and join cells with `" \| "`                             |
| `<pre>`                                                                                                                                                                                                                                                                                                 | Preserve internal whitespace and indentation verbatim, normalize `\r\n` and `\r` to `\n`, and trim at most one trailing `\n` |
| Inline tags (`<span>`, `<a>`, `<strong>`, `<b>`, `<em>`, `<i>`, `<code>`, `<mark>`, `<del>`, `<ins>`, `<sub>`, `<sup>`, `<small>`, `<kbd>`, `<samp>`, `<var>`, `<abbr>`, `<cite>`, `<q>`, `<time>`, `<s>`, `<u>`, `<data>`, `<dfn>`, `<bdi>`, `<bdo>`, `<ruby>`, `<rt>`, `<rp>`, `<label>`, `<output>`) | Direct child concatenation                                                                                                   |
| `<br>`                                                                                                                                                                                                                                                                                                  | Emit `"\n"`                                                                                                                  |
| Leaf block boundaries                                                                                                                                                                                                                                                                                   | Trim leading and trailing ASCII whitespace (`[ \t\n\f\r]`)                                                                   |
| Non-content tags (`<script>`, `<style>`, `<noscript>`, `<template>`), void/media tags (`<hr>`, `<img>`, `<svg>`, etc.), and comments                                                                                                                                                                    | Emit empty string `""`                                                                                                       |

- `container_exact_sha256` hashes the UTF-8 bytes of the unnormalized stripped `rendered_text` kernel emitted by the walker (with zero canonical HTML markup serializer).
- `container_norm_sha256` hashes `citena.hash/normalize-whitespace` (`:html_element` in prose container kinds) applied to that same stripped text kernel.
- Level 3 `span` selectors match against the stripped `rendered_text` kernel (`match_mode: rendered_text`), rejecting `match_mode: raw_markdown` on `html_element` containers with `:anchor/invalid-match-mode`.
- Outer HTML chrome edits, CSS class hash rotation, `data-*` attribute churn, wrapper `<div>`/`<span>` refactors, non-content tag/comment edits, and mutations inside `exclude`-matched widgets preserve both Level 2 digests verbatim and classify as `ambient_update` (exit `0` even under `--strict`).
- Failure diffs in `citena.drift` and re-anchor candidates in `citena.recovery` operate strictly over the stripped minimal text kernel through `citena.html` without routing raw HTML through `citena.markdown`, preserving `citena.privacy` redaction.

## Citation pinning and minimal-kernel inspection (`citena pin`)

`citena.yaml/emit-string`, `citena.pin` (`citena.api/inspect-source` and `citena.api/pin`), and the read-only `citena pin` CLI subcommand close the offline citation-authoring loop with zero filesystem mutation and zero network I/O.

### Deterministic YAML 1.2 emission

`citena.yaml/emit-string` serializes Clojure data via `org.snakeyaml.engine.v2.api.Dump` with `CoreSchema` in canonical block style, lexicographically sorted string keys, keyword-to-string conversion, disabled line splitting, and dereferenced collections so emitted YAML contains zero anchors, aliases, or merge keys and round-trips cleanly through `citena.yaml/parse-string` while preserving YAML 1.2 Core Schema scalar types (`"on"`, `"off"`, `"yes"`, `"no"`, and ISO-8601 dates/timestamps remain strings).

### Inspection, pinning, ambiguity diagnostics, and deterministic auto-borders

- **Inspection (`--list-containers`, `--preview`):** lists addressable Markdown AST containers (`address`, byte offsets, `text` and `rendered_text` previews), matched `html_element` occurrences with per-selector `exclude` match counts and stripped `rendered_text` kernels, or projected `local_cli` `output_scope` slices alongside `file_sha256`, optional `container_exact_sha256`/`container_norm_sha256`, and `snapshot_sha256`.
- **Pinning:** verifies unambiguous resolution across Markdown AST containers, raw HTML `html_element` + `exclude` containers, `local_cli` `output_scope` projections, whole-file anchors, and `mode: absence` citations (deriving a whole-container or whole-file exact span when `mode: absence` omits both `--exact`/`--start`/`--end` and `output_scope`), computes deterministic `hashes` plus `snapshot_sha256`, validates the emitted map against `:citena/Citation`, and round-trip verifies `:fresh` (`:unchanged`) via `citena.drift/evaluate-citation` before returning success.
- **Ambiguity diagnostics:** repeated spans without `--occurrence` fail closed (`:anchor/ambiguous-span`, exit `1`) with candidate diagnostics listing each match's 1-based `occurrence`, offsets, and surrogate-safe surrounding `prefix`/`suffix` context.
- **Opt-in deterministic auto-borders (`--occurrence N --auto-borders`):** expands minimal Unicode code-point-safe `prefix`/`suffix` borders symmetrically outward around occurrence `N` (never splitting UTF-16 surrogate pairs) until the span resolves uniquely without `:occurrence`, failing closed if `--occurrence` is omitted (`:pin/invalid-auto-borders`, exit `2`) or if no unique border distinguishes the occurrence within the step cap (`:pin/auto-borders-ambiguous`, exit `1`).
- **Source resolution and `--source-id` contract:** `--source ID=DIR --source-id ID --path RELPATH` enforces `citena.shell.sources` containment and `--allow-store-root`, while `--file PATH` enforces `limits.max_file_bytes` and strict UTF-8; `--file` allows omitting `--source-id` only with `--list-containers` or `--preview` and fails closed with exit `2` when emitting a citation without `--source-id`.
- **Volatility policy resolution (`--sources`, `--config`, `--no-inherit-exclude`):** passing `--sources sources.yaml --source-id <id>` resolves the source's effective volatility profile and `check_policy`, applies inherited `html_exclude` additively alongside local `--exclude` (unless `--no-inherit-exclude` / `--inherit-exclude=false` is passed), displays effective exclusions in `--preview`, avoids duplicating site-wide profile exclusions into emitted `citation.container.exclude`, enforces the Level 2 boundary guard for `outer_churn: suppress`, and forces `:check-mode :full` during round-trip `:fresh` self-verification.
- **Output formats:** `--format yaml` (default) emits a ready-to-save YAML 1.2 citation snippet (or inspection payload) to stdout, `--format json` emits RFC 8785 JCS canonical JSON `{citation, resolved, inspect, snapshot_sha256}`, and `--format human` renders a readable kernel preview alongside the YAML snippet.

## Offline JSON Schema composition and bundling

`citena schema export` (published purely in Nix as `packages.<system>.schemas`) emits 13 offline Draft 2020-12 JSON Schemas with sorted keys, `#/$defs/` local pointers, and zero remote HTTP/HTTPS `$id` or `$ref` URIs: the 12 standalone manifest, configuration, and report schemas (`citations`, `config`, `drift-report`, `ir`, `ledger`, `policy`, `provenance`, `routes`, `snapshot-check`, `sources`, `verify-report`, `watch`) plus `defs.schema.json` (`$id: urn:citena:schema:defs`), which catalogs every reusable `citena.*` definition.

Downstream consumer Draft 2020-12 schemas reference reusable definitions via canonical offline URNs:

- `urn:citena:schema:<name>#/$defs/<Def>` where `<name>` is `defs` or one of the 12 manifest, configuration, or report schema names and `<Def>` is defined in that schema (for example, `urn:citena:schema:defs#/$defs/citena.Citation`, `urn:citena:schema:defs#/$defs/citena.Reasons`, `urn:citena:schema:defs#/$defs/citena.ReleaseRange`, or `urn:citena:schema:ledger#/$defs/citena.ObservationEntry`).
- `urn:citena:schema:<name>` (for the 12 standalone schemas) referring to that schema's root type.

`citena schema bundle --input <file> [--out <file>] [--check] [--open-allof]` resolves all `urn:citena:schema:` references and their transitive `citena.*` `$defs` dependencies offline into a single self-contained, sorted-key Draft 2020-12 JSON Schema containing only local `#/$defs/citena.*` pointers and zero `/nix/store`, host filesystem, or remote HTTP/HTTPS `$id`/`$ref` URIs.
Unknown URNs, remote HTTP/HTTPS or filesystem `$id`/`$ref` URIs, legacy Draft-07 `definitions`, unsupported `$schema` dialects, and consumer `$defs` name collisions fail closed with structured `:schema/*` errors (exit `2`).
Property-level `$ref` composition is the default closed-schema pattern (`additionalProperties: false` everywhere).
Passing `--open-allof` (`:closure-mode :unevaluated-properties`) allows consumers to extend `citena.*` object definitions via `allOf` by stripping `additionalProperties: false` from `allOf`-targeted definitions (emitting a dedicated `<Def>.open` copy whenever the same definition is also referenced in a closed property) and emitting Draft 2020-12 `unevaluatedProperties: false` on extending consumer objects while keeping standalone `packages.<system>.schemas` strictly `additionalProperties: false`.
`--check` compares deterministic bundled bytes against `--out` without writing and exits `0` on byte match or `1` on drift.

## Ancestry graphs, dispositions, and observation ledgers

### Unified provenance graph

- Canonical `works` entries are optional; witnesses may omit `work_id`.
- Claim-level `citations` may reference `sources.yaml` entries by `source_id` and override `path`, `container`, `span`, or `hashes`; overriding a higher envelope drops inherited lower-tier hashes automatically.
- `traces_to` edges must form an acyclic DAG; cycles report canonical lexicographically rotated paths.
- `verification_status` has four values: `verified` and `partial` require citations in strict mode, `unverified` forbids citations, and `unsupported` permits zero or more citations.
- Citation `mode` supports `transclude`, `cite`, `diverge`, and negative-evidence `absence`: `mode: absence` is valid on `unsupported` and `partial` claims (or omitted status), rejected with `graph/invalid-absence-mode` on `verified` and `unverified` nodes or citations, never transcluded by `citena.compose` (`{{ref:id}}` markers strip cleanly), preserved in `provenance.yaml` and `pairs`, and drift-checked normally against anchored exhaustive upstream catalogs.
- Provenance queries expose `author-clusters`, `first-party-frontier`, `blast-radius`, and `claim-source-pairs`.

### Composition, dispositions, and extension seams

- Hybrid B YAML 1.2 rule trees lower into canonical IR (`citena.ir`) with AST-safe `{{ref:id}}` scanning that skips fenced code blocks, indented code blocks, and inline code spans.
- Inline SHA-256 digests, `{{hash:...}}`, `{{border:...}}`, `{{reason:...}}`, `{{maintainer:...}}`, and maintainer HTML comments are rejected in agent-facing body text.
- Node dispositions (`included`, `omitted`, `rejected`, `superseded`) compose with optional `:node-classifier` hooks (which may only narrow `included` nodes to `omitted` with a `maintainer` reason).
- Extension `:leaf-handlers` validate custom leaf kinds, render projected Markdown, and participate in recursive empty-parent section collapsing when returning `nil` or blank output.
- `:primary-output` wraps primary Markdown (or disables default emission via `:emit-primary? false` for multi-profile layouts), and `:projectors` emit additional pure `{relative-path -> utf8-content}` artifacts.

### Observation ledgers

- Entries record `observed_at` (strict real-calendar ISO-8601 date or offset timestamp), `outcome` (`confirmed`, `changed`, or `inconclusive`), `artifact_hashes`, optional `max_age_days`, optional SemVer `release_range`, and optional caller-typed `details`.
- Wall-clock time is never consulted implicitly; expiration checks execute only when callers pass an explicit deterministic `--as-of` / `:as-of` instant.

## Privacy redaction policy

Witnesses of kind `local_file`, or marked `private: true`, `copyrighted: true`, or `visibility: private|copyrighted`, are redacted across `provenance.yaml`, `rationale.md`, `pairs`, `drift` diffs, `verify` JSON/YAML, `recover` proposals, and `blast-radius` unless `--show-private` / `:show-private true` is explicitly passed.
Structured path fields are replaced with `[redacted-local-file]` on `local_file` witnesses and on private/copyrighted `web_doc` and `local_cli` snapshot entries (including unanchored and `snapshot_mismatch` drift items), excerpt fields are replaced with `[redacted-excerpt]` (both configurable via `resources/citena/defaults.yaml`), and free-text fields (`notes`, `text`, `option`, `title`, `description`, `message`, `claim`) are scrubbed of collected private paths.

## CLI subcommands and exit-code contract

Supported subcommands:

- `citena verify [--source ID=PATH]... [--as-of ISO] [--target-release VER] [--strict | --no-strict] [--graph-only] [--public-only] [--full-audit] [--show-suppressed] [--no-suppress] [--show-private] [--format human|json|yaml]` (emits a closed `:citena/VerifyReport` conforming to `verify-report.schema.json` with `schema_version`, `passed`, `strict`, `drift_skipped`, `exit_code`, `snake_case` `failures[]` plus qualified policy codes, `policy_findings`, `unused_witnesses`, `drift`, and `ledgers` with per-entry `expired`; defaults to `drift.strict: true` from `resources/citena/defaults.yaml`)
- `citena build [--out DIR] [--source ID=PATH]... [--as-of ISO] [--target-release VER] [--show-private] [--format human|json|yaml] [--check]`
- `citena drift [--source ID=PATH]... [--strict | --no-strict] [--full-audit] [--show-suppressed] [--no-suppress] [--show-private] [--format human|json|yaml]` (defaults to `drift.strict: true` from `resources/citena/defaults.yaml`)
- `citena recover [--source ID=PATH]... [--show-private] [--format human|json|yaml]`
- `citena pin [--sources FILE] [--config FILE] [--file PATH | --source ID=PATH --source-id ID [--path RELPATH] | --url URL --out DIR] [--container-kind KIND | --html-selector CSS [--exclude CSS]... [--no-inherit-exclude] | --json-pointer PTR | --scope-*] [--exact TEXT | --start A --end B] [--occurrence N] [--auto-borders] [--list-containers | --preview] [--format yaml|json|human]`
- `citena snapshot check [--project DIR] [--config FILE] [--sources FILE] [--citations FILE] [--document FILE] [--source ID=PATH]... [--allow-store-root PATH]... --source-id ID [--path RELPATH] --candidate FILE [--kernel-only] [--show-private] [--format human|json|yaml]`
- `citena snapshot capture <url> --out DIR [--source-id ID] [--capture-cmd PROV=CMD]... [--env-allow VAR]... [--project DIR] [--config FILE] [--user-config FILE] [--show-private] [--format yaml|json|human]`
- `citena snapshot fetch --source-id ID [--project DIR] [--config FILE] [--user-config FILE] [--capture-cmd PROV=CMD]... [--env-allow VAR]... [--show-private] [--format human|json|yaml]`
- `citena snapshot refresh [--source-id ID] [--force] [--kernel-only] [--project DIR] [--config FILE] [--user-config FILE] [--capture-cmd PROV=CMD]... [--env-allow VAR]... [--show-private] [--format human|json|yaml]`
- `citena route <url> [--project DIR] [--config FILE] [--user-config FILE] [--show-private] [--format human|json|yaml]`
- `citena pairs [--source ID=PATH]... [--show-private] [--format human|json|yaml]`
- `citena provenance [--query report|clusters|frontier|blast-radius] [--target ID] [--show-private] [--format human|json|yaml]`
- `citena schema export [--out DIR]`
- `citena schema bundle --input FILE [--out FILE] [--check] [--open-allof] [--format human|json|yaml]`

`drift.strict` defaults to `true` in `resources/citena/defaults.yaml` and is read dynamically by `citena.api`, `citena.drift`, and `citena.cli` (pass `--no-strict` or set `drift.strict: false` in `citena.yaml` to disable strict escalation).

| Exit code | Meaning                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| --------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `0`       | Fresh (including `outer_churn_suppressed`), `ambient_update`, `unanchored` (by default, even under strict mode), unambiguous `pin` or inspection, `snapshot check` with `should_update: false`, `schema bundle --check` match, or non-strict (`--no-strict` / `drift.strict: false`) `context_drift`, `:watch` gap, or `inconclusive` ledger row                                                                                                                                                                                                             |
| `1`       | `quote_drift` (including `snapshot_mismatch`), opted-in `drift.fail_on` status (such as `unanchored` or `ambient_update`), `snapshot check` with `should_update: true`, actionable `pin` match failures (`missing_container`, `ambiguous_container`, `missing_span`, `ambiguous_span`, `border_mismatch`, `auto-borders-ambiguous`), broken graph or cycle, `changed` or expired ledger entry, `build --check` or `schema bundle --check` mismatch, or strict-mode (default) `context_drift`, `:watch` gap, `unused_witnesses`, or `inconclusive` ledger row |
| `2`       | CLI usage error, invalid CSS selector or match mode, YAML/JSON schema validation failure, `snapshot check` error (unknown `source_id`, missing/oversized `--candidate`, invalid UTF-8, or containment escape), unresolved schema bundle URN or `$defs` collision, I/O error, or path/symlink containment violation                                                                                                                                                                                                                                           |

## Content parser protocol and format dispatch

`citena.parser/ContentParser` defines one format-agnostic pure parser protocol operating strictly on UTF-8 `byte[]` and closed selector maps:

- `(list-containers parser raw-bytes opts)` enumerates addressable containers with canonical addresses, offsets, and kernels.
- `(extract-container parser raw-bytes selector opts)` resolves one unambiguous container into `{:kind :address :raw-bytes :text :rendered-text :normalization-mode}`, failing closed on `:anchor/missing-container`, `:anchor/ambiguous-container`, `:anchor/invalid-container`, or `limits.*` violations.
- `(render-plain-text parser raw-bytes selector opts)` renders deterministic plain text for `selector` or the whole document when `selector` is `nil`.

The immutable format-indexed registry maps container kinds to built-in backends while allowing callers to inject overrides via `:parsers` on `citena.api`:

| Format      | Built-in backend                                 | Container kinds                                                                   | Normalization mode                                              |
| ----------- | ------------------------------------------------ | --------------------------------------------------------------------------------- | --------------------------------------------------------------- |
| `:markdown` | `citena.markdown.commonmark` (`commonmark-java`) | `heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table` | `:prose` (prose blocks) or `:verbatim` (`fenced_code`, `table`) |
| `:html`     | `citena.html` (`org.jsoup/jsoup`)                | `html_element`                                                                    | `:prose`                                                        |
| `:json`     | `citena.json-parser` (RFC 6901 + RFC 8785 JCS)   | `json_pointer`                                                                    | `:verbatim`                                                     |
| `:cli`      | `citena.cli-scope` (`output_scope`)              | `columns`, `border_section`                                                       | `:verbatim`                                                     |

`:citena/JsonPointerContainer` (`kind: json_pointer`, `pointer: <RFC 6901>`) projects the pointed JSON subtree to RFC 8785 JCS canonical JSON bytes for both `container_exact_sha256` and `container_norm_sha256`, unwrapping scalar strings for `match_mode: rendered_text`.
Key reordering or whitespace changes outside the pointed JSON subtree classify as `ambient_update` (exit `0`), whereas edits inside the pointed JCS subtree classify as `context_drift` or `quote_drift`.
Cryptographic hashing (`citena.hash`) and `citena.drift/classification-table` remain strictly outside the parser seam.

## Authoring frontend ingestion seam

`citena.frontend/Frontend` defines a pure, side-effect-free ingestion protocol lowering in-memory project file maps `{relative-path utf8-string-or-bytes}` into canonical `citena` inputs `{:works :sources :witnesses :citations :ir :ledgers :watch}` (all keys optional):

- `(frontend-id frontend)` returns the canonical keyword identifier (built-in `:yaml-tree` for Hybrid B `document.yaml` plus manifests, and `:manifests` for standalone `sources.yaml` + `citations.yaml`).
- `(lower-project frontend raw-files opts)` lowers authoring trees in memory and returns structured `citena.result` errors with source file paths on malformed inputs.
- `citena.api/load-project` accepts `:raw-files`, `:frontend`, and `:frontends` (and CLI exposes AOT-safe `--frontend <id>`), keeping `:defaults` outside `Frontend/lower-project` and enforcing `citena.schema`, `citena.graph`, `citena.drift`, and `citena.privacy` unconditionally on all lowered outputs.
- Any two frontends lowering to identical canonical IR and citations produce byte-identical drift reports, provenance YAML, and composed outputs.

## Canonical source providers and execution attestation

`:citena/Witness` defines closed domain-shaped witness schemas (`vcs_file`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, and open `external` with `{provider, id, fields, locators}`), alongside `citena.schema/build-witness-schemas` for strict programmatic extension, with `witness_id` optional on `SourceEntry.witness` (defaulting to `source_id`).
`:citena/VcsRev` accepts any non-empty printable revision token without whitespace or control characters so Git SHAs, Jujutsu `k-z` change IDs, Mercurial hashes, Pijul base32 states, and SVN revision numbers validate natively while capture adapters enforce VCS-specific rules.
`VcsFileWitness` requires only `(rev, path)` (optional `vcs`, `repo`, `remotes`, `blob_sha`, `track_ref`, `locators`, `accessed_at`), `DiscussionWitness` requires at least one of `message_id`, `thread_uri`, or `(repo, number)`, and `ChangeRequestWitness` requires at least one of `change_id`, `thread_uri`, or `(repo, number)`.
`VcsFileWitness.track_ref` is strictly an optional impure refresh cursor (for example `refs/heads/main`, `refs/tags/v*`, or a Jujutsu/Mercurial bookmark) while `(rev, path)` remains the immutable global citation identity and local checkout, mirror, or ephemeral rewrite fields (`ancestry_status`, `previous_rev`, `observed_rev`) are forbidden on committed witnesses.
Every witness accepts optional `provider` and `presentation_url` metadata; `presentation_url` is strictly for display and provenance links and is never fetched or scraped when canonical bytes exist.

- **Declarative provider descriptors (`resources/citena/providers.yaml`):** Map provider IDs (including shipped presets `vcs_file`, `git_file`, `discussion`, `github_issue`, `github_issue_comment`, `change_request`, `github_pr`, `github_pr_comment`, `ci_run`, `github_actions`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, and `external`) to canonical `witness_kind`, `format`, `projection` (`raw`, `json_pointer`, `html_element`, `heading_section`, `output_scope`, or `thread_snapshot`), capability traits (`snapshot_backed`, `code_ref_target`, `conditional_http`), optional `presentation_url_template`, optional `fetch_url_template`, and `attestation_fields`.
  Sparse user and project overrides merge recursively by provider ID via `citena.defaults` and drive `citena.drift`, `citena.privacy`, `citena.graph`, and `citena.shell.capture-cmd` with zero Clojure edits.
- **Canonical structured thread snapshots (`:citena/ThreadSnapshot`, `:citena/ThreadComment`):** `discussion`, `github_issue`, `change_request`, and `github_pr` use `projection.kind: thread_snapshot` to normalize raw forge thread JSON into a closed forge-neutral envelope `{state, state_reason?, labels?, draft?, merged_at?, body, comments[]}` (each comment `{id, author, created_at, body}`) serialized via RFC 8785 JCS while stripping volatile `reactions`, `updated_at`, and viewer-specific fields.
  JSON Pointer citations (`/body`, `/comments/<n>/body`, or `""`) and zero-citation `check-snapshot` runs evaluate against the normalized thread snapshot so state transitions, merges, label/draft updates, body edits, and appended/edited comments trigger `kernel_changed`, whereas reactions and `updated_at` bumps classify as `outer_churn_only`; Markdown container anchors continue to project `/body` cleanly, and `github_issue_comment` / `github_pr_comment` project `/body` via `json_pointer`.
- **In-process `:source-providers` seam:** `citena.api` accepts `:source-providers` callbacks `(fn [source-entry raw-bytes opts] -> citena.result {:format :bytes :container ...})` that project vendored canonical bytes offline through `citena.parser` while preserving `citena.privacy` redaction and immutable `citena.hash` digests.
- **Orthogonal execution attestation (`:citena/Attestation`):** Execution-backed witnesses (`ci_run`, `experiment`, `local_cli`) accept a closed `attestation` map dispatched on `:tier` with four strictly ordered trust tiers from lowest to highest: `local_claimed` (`0`) < `local_reproducible` (`1`) < `ci_logged` (`2`) < `ci_signed` (`3`).
  `ci_signed` requires at least one of `oidc_issuer` or `slsa_provenance_sha256`.
- **`code_ref` integrity and staleness:** Execution-backed witnesses may declare `code_ref` (`source_id`, optional `rev`, `path`, `hashes`).
  `citena.graph` rejects dangling `code_ref.source_id` references and targets whose resolved provider descriptor does not declare `code_ref_target: true` (defaulting to `vcs_file`).
  `citena.drift` evaluates `code_ref` staleness orthogonally (attaching `:code_ref_status` on `:citena/DriftItem` and setting `:failed true` on `:stale` or `:missing` without mutating `citena.drift/classification-table`).

## Layered URL-pattern routing configuration

`citena.routes` implements a pure, regex-free RFC 6570-style URL-pattern compiler and matcher over `java.net.URI` merged across three ordered `citena.defaults` layers:

1. **Shipped defaults (`resources/citena/routes.yaml`):** `github-blob`, `github-raw`, `github-issue`, `github-issue-comment` (`#issuecomment-{comment_id}`), `github-pr`, `github-pr-comment` (`#issuecomment-{comment_id}`), `github-ci-run`, and lowest-precedence catch-all `web-doc-fallback` (`schemes: [https, http]`, `host: "*"`, `path: "/{*rest}"`).
2. **User / organization config (`$XDG_CONFIG_HOME/citena/config.yaml`):** Self-hosted forges (`*.ghe.example.com`, GitLab `#note_{comment_id}`, Forgejo) and internal trackers.
3. **Project config (`citena.yaml`):** Repository-specific projections such as mapping rendered documentation sites (`docs.vendor.com/{*slug}`) to canonical Git Markdown repositories (`content/{slug}.md`) while preserving the original URL as `presentation_url`.

Routes are keyed by `route_id`, tagged with their origin `:layer` (`project`, `user`, `shipped`) prior to merging, accept optional `fragment` templates over `URI/.getRawFragment()`, and are resolved deterministically by the specificity tuple `(layer_rank: project > user > shipped, host_rank: exact > suffix_wildcard > *, longer_suffix, longer_literal_path_prefix, fewer_wildcard_segments, single_segment_over_multi_wildcard, fragment_present, longer_fragment_literals, fewer_fragment_captures, ascending route_id)`.
`URI/.getRawPath()` is split on `/` before strict UTF-8 percent-decoding of each segment, and `URI/.getRawFragment()` is strictly UTF-8 percent-decoded, so `%2F` and `%5C` cannot smuggle separators and `%2E%2E`, `..`, `.`, control bytes, and `%00` are rejected fail-closed (`:routes/path-traversal`, `:routes/invalid-percent-encoding`, or `:routes/invalid-url`).
`citena.api/route-url` and offline `citena route <url> [--format human|json|yaml] [--show-private]` expose deterministic route resolution with private-route redaction enabled by default.

## Verification Policy Checks and Audit Gates

`citena.policy/evaluate-policies` runs strictly as a read-only post-verification stage inside `citena.api/verify` after closed schema validation, graph cycle checks, 4-state + `:unanchored` drift evaluation, and observation ledger evaluation.
Declarative `policy:` configuration in `resources/citena/defaults.yaml` and project `citena.yaml` compiles into three built-in checks executed alongside caller-supplied `:policy-checks` functions `(fn [graph drift-report ledger-report opts] -> [{:code :severity :message :path}])`:

- `require_public` (unified with CLI `--public-only`): emits `:policy/non-public-witness` (`:error`) for `local_file`, `private: true`, `copyrighted: true`, or non-`public` `:visibility` witnesses.
- `min_attestation`: enforces an ordered attestation floor (`local_claimed < local_reproducible < ci_logged < ci_signed`) on execution-backed witnesses (`ci_run`, `experiment`, `local_cli`), emitting `:policy/attestation-below-minimum` (`:error`).
- `forbid_unused_witnesses`: emits `:policy/unused-witness` as `:warning` by default (escalated under `--strict`) or `:error` when `forbid_unused_witnesses: true`.

Every emitted finding is validated against closed `:citena/PolicyFinding` (failing closed with `:policy/invalid-finding` on malformed shapes), scrubbed unconditionally through `citena.privacy` unless `:show-private true`, sorted deterministically by `[:severity :code :path :message]`, and returned under `:policy_findings` with uniform exit codes (`:error` → exit `1`, `:warning` → exit `0` default or exit `1` under `--strict`, `:info` → exit `0`).
Policy checks receive immutable verification outputs and cannot alter `citena.hash` digests, `citena.drift/classification-table` statuses, `citena.privacy` redaction, or `citena.graph` cycle and schema checks.

## Out-of-Band Capture and Fetch Plugin Protocol

Offline verification commands (`verify`, `drift`, `recover`, `compose`, `build`, `pairs`, `provenance`, and `pin` without `--url`) never invoke capture plugins or perform network I/O.
Explicit out-of-band capture is exposed strictly via `citena snapshot capture <url> --out <dir> [--source-id <id>] [--format yaml|json|human]` and `citena pin --url <url> --out <dir> [...]`.

- **Trust boundary:** capture plugin `argv` vectors are resolved strictly from Nix wrappers, CLI `--capture-cmd <provider>=<argv>`, or user-owned `$XDG_CONFIG_HOME/citena/config.yaml`; any project manifest (`citena.yaml`) attempting to declare capture commands fails closed with `:capture/untrusted-command` (CLI exit `2`).
- **Process isolation:** `citena.shell.capture-cmd` launches executables strictly via `ProcessBuilder` `argv` vectors (never `sh -c`), scrubs the environment to `default-env-allowlist` plus explicitly user-configured SecretSpec/auth env var names, enforces `capture.timeout_seconds` and `capture.max_stdout_bytes` from `resources/citena/defaults.yaml`, and tears down the full process tree on timeout or overflow.
- **Wire contract:** stdin receives canonical JSON `{protocol_version, provider, route_id, url, presentation_url, params, target, stores?, etag?, last_modified?, previous_rev?}` (merging open layered `stores:` precedence `CLI --store/--git-store > $XDG_CONFIG_HOME/citena/config.yaml > citena.yaml > witness hints`, forwarding cached `etag` / `last_modified` from `$XDG_CACHE_HOME/citena/fetch-cache.yaml` for `conditional_http` providers, and forwarding `previous_rev` from the witness); stdout must return a closed JSON object either indicating `{not_modified: true, etag?, last_modified?}` (`304 Not Modified`, handled cleanly as a no-op without slicing, hashing, or writing snapshots) or `{payload_utf8 | payload_base64, format, suggested_rel_path, witness, attestation?, presentation_url?, etag?, last_modified?, ancestry_status?, previous_rev?, observed_rev?}` (recording `etag` and `last_modified` strictly in `$XDG_CACHE_HOME/citena/fetch-cache.yaml` and surfacing `ancestry_status`, `previous_rev`, and `observed_rev` strictly on refresh/check reports rather than on committed witnesses).
- **Bare-archive directory stores (`stores.<vcs>`):** `stores.<vcs>` accepts string locators (URLs, paths, mirrors, Software Heritage SWHIDs), closed structured store entries (`:citena/StructuredStoreEntry`), and read-only bare-archive directory roots (`{kind: bare_archive_dir, path: <dir>, read_only?: true, layout?: <pattern>, notes?: <str>}` conforming to `:citena/BareArchiveDirStore`, matching `git-worktree-manager`'s bare-archive backup layout).
- **Atomic containment:** `citena` validates the wire response, computes exact `snapshot_sha256`, validates `:citena/SourceEntry` against `citena.schema`, and rejects `..` path escapes or oversized payloads before atomically writing the vendored snapshot strictly inside `--out` with zero partial files on error.

### First-party Git and GitHub capture adapters (`citena-capture-adapters`)

`citena` ships opt-in, standalone Babashka reference capture adapters under `tools/capture/` packaged in Nix as `packages.<system>.citena-capture-adapters` (wrapping pinned `babashka`, `git`, and `gh` in their `PATH` while keeping `packages.<system>.citena-graal` completely isolated from `citena-capture-adapters`, `babashka`, `git`, and `gh`):

- **`citena-capture-git`:** handles `git_file` / `vcs_file` (with `vcs: git` or default) and `vcs_refs`.
  It resolves `<rev>` or `track_ref` across the precedence-ordered `stores.git` search path (local mirrors, local checkouts, read-only `bare_archive_dir` roots matching `<owner>/<repo>.git`, forks, witness `repo`/`remotes` hints, and remote fallbacks) via `git cat-file -e <rev>^{commit}` and `git cat-file blob <rev>:<path>`.
  When `previous_rev` is present on refresh, it computes `ancestry_status` (`fast_forward`, `non_fast_forward`, `unrelated`, or `unknown`) via `git merge-base --is-ancestor` and privately preserves overwritten commits under `refs/archive/<source>/<timestamp>` inside any configured writable mirror store (`{kind: mirror, path: <dir>, writable: true}`) without leaking local store paths into committed witnesses.
  For `vcs_refs`, it enumerates refs (excluding `refs/archive/*`) and emits canonical JSON `{refs, ancestry}` compatible with `citena.watch`.
- **`citena-capture-github`:** handles `github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment`, `github_actions`, and `github_releases` via native `gh api --include`.
  It forwards cached `etag` (`If-None-Match`) and `last_modified` (`If-Modified-Since`) validators and returns `{not_modified: true, etag?, last_modified?}` cleanly on HTTP `304 Not Modified`.
  For `github_issue` and `github_pr`, it fetches paginated comments and normalizes the thread into the canonical closed `:citena/ThreadSnapshot` JSON envelope (stripping volatile `reactions`, `updated_at`, and viewer-specific fields).

Allowlist the adapters and provision `stores.*` via user-owned `$XDG_CONFIG_HOME/citena/config.yaml` (never in project `citena.yaml`):

```yaml
capture:
  commands:
    git_file: [citena-capture-git]
    vcs_file: [citena-capture-git]
    vcs_refs: [citena-capture-git]
    github_issue: [citena-capture-github]
    github_issue_comment: [citena-capture-github]
    github_pr: [citena-capture-github]
    github_pr_comment: [citena-capture-github]
    github_actions: [citena-capture-github]
    github_releases: [citena-capture-github]
  env_allowlist:
    - GH_TOKEN
stores:
  git:
    - kind: mirror
      path: /var/mirrors/git/org-repo.git
      writable: true
    - kind: bare_archive_dir
      path: /var/backups/bare-archives
      read_only: true
```

Callers can also override adapters and stores per invocation on the CLI using `--capture-cmd <provider>=<argv>`, `--git-store <spec>`, and `--store <ns>=<spec>`:

```sh
citena snapshot refresh \
  --capture-cmd git_file=citena-capture-git \
  --capture-cmd github_issue=citena-capture-github \
  --git-store /var/mirrors/git/org-repo.git \
  --store web=https://web.archive.org/web
```

### Adding a new forge or VCS without editing `citena`

Downstream repositories can integrate a new forge (such as GitLab) and a new VCS (such as Jujutsu) purely through declarative YAML configuration plus out-of-band capture adapters without modifying `citena`'s Clojure source or schemas:

1. **Declare providers and routes in `citena/citena.yaml` (project layer) or `$XDG_CONFIG_HOME/citena/config.yaml` (user layer):**

```yaml
providers:
  gitlab_mr:
    witness_kind: change_request
    format: json
    projection:
      kind: thread_snapshot
      pointer: /body
      inner_format: markdown
    presentation_url_template: "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
    fetch_url_template: "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
    snapshot_backed: true
    code_ref_target: false
    conditional_http: true
  gitlab_mr_note:
    witness_kind: change_request
    format: json
    projection:
      kind: json_pointer
      pointer: /body
      inner_format: markdown
    presentation_url_template: "https://gitlab.example.org/{repo}/-/merge_requests/{number}#note_{comment_id}"
    fetch_url_template: "https://gitlab.example.org/{repo}/-/merge_requests/{number}#note_{comment_id}"
    snapshot_backed: true
    code_ref_target: false
    conditional_http: true
  jj_file:
    witness_kind: vcs_file
    format: markdown
    projection:
      kind: raw
    snapshot_backed: true
    code_ref_target: true
    conditional_http: false

routes:
  gitlab-mr:
    schemes: [https]
    host: gitlab.example.org
    path: /{group}/{proj}/-/merge_requests/{number}
    provider: gitlab_mr
    witness_kind: change_request
    target:
      repo: "{group}/{proj}"
      number: "{number}"
  gitlab-mr-note:
    schemes: [https]
    host: gitlab.example.org
    path: /{group}/{proj}/-/merge_requests/{number}
    fragment: "note_{comment_id}"
    provider: gitlab_mr_note
    witness_kind: change_request
    target:
      repo: "{group}/{proj}"
      number: "{number}"
      comment_id: "{comment_id}"
  jj-blob:
    schemes: [https]
    host: code.example.org
    path: /{owner}/{repo}/jj/{rev}/{*path}
    provider: jj_file
    witness_kind: vcs_file
    target:
      vcs: jj
      repo: "https://code.example.org/{owner}/{repo}.git"
      rev: "{rev}"
      path: "{path}"
```

2. **Provision stores and allowlist the external capture plugins in `$XDG_CONFIG_HOME/citena/config.yaml` (or via `--store` and `--capture-cmd`):**

```yaml
capture:
  commands:
    gitlab_mr: [citena-capture-gitlab]
    gitlab_mr_note: [citena-capture-gitlab]
    jj_file: [citena-capture-jj]
  env_allowlist:
    - GITLAB_TOKEN
stores:
  jj:
    - kind: local_checkout
      path: /var/checkouts/jj/example-repo
  gitlab:
    - https://gitlab.example.org
```

3. **Capture, pin, and verify offline with zero core changes:** `citena route`, `citena snapshot capture`, `citena snapshot refresh`, `citena pin`, `citena drift`, and `citena verify` automatically route GitLab `#note_<id>` fragments, normalize GitLab MR threads via `:citena/ThreadSnapshot`, validate Jujutsu `k-z` change IDs via `:citena/VcsRev`, and cache GitLab `ETag` headers in `$XDG_CACHE_HOME/citena/fetch-cache.yaml`.

## Standard `citena/` project directory convention

Repositories store human-authored Citena manifests and vendored offline snapshots under a visible `citena/` directory at the repository root (configured by `project.default_dir: citena` and `project.snapshots_dir: snapshots` in `resources/citena/defaults.yaml`):

- `citena/citena.yaml`: sparse project configuration overrides.
- `citena/sources.yaml`: source catalog and witness provenance.
- `citena/citations.yaml`: optional standalone citation manifest.
- `citena/document.yaml` (or `citena/ir.yaml`): Hybrid B document tree or canonical IR.
- `citena/watch.yaml`: optional offline watch rules dispatching on `kind` (`file_glob` default, `vcs_refs`, `thread`, `json_collection`, or caller-registered `:watch-evaluators`).
- `citena/watch.lock.yaml`: optional committed watch lockfile (`watch-lock.schema.json`) separating machine-updated cursors, ref maps, hashes, and thread watermarks from authored `watch.yaml` rules.
- `citena/ledger.yaml` and `citena/ledgers/*.yaml`: optional observation ledgers.
- `citena/snapshots/`: local vendored snapshot store (`citena/snapshots/<source_id>/<rel_path>`).

When `--project` is omitted on CLI commands, `citena` discovers `./citena/` automatically whenever that directory contains `.yaml` manifests, falls back to `.` only when `.yaml` manifests exist directly in the current working directory, and fails closed with `:fs/project-not-found` (CLI exit `2`) when neither contains manifests.
Explicit `--project DIR` always overrides auto-discovery.
Clojure callers keep `citena.api/load-project` strictly pure in-memory and use `citena.shell.fs/load-project-dir` to discover and load a `citena/` directory plus its composed 1-arg `:source-store` in a single call.

### Snapshot store (`SourceEntry.snapshot`), bounded excerpts, and refresh lifecycle

Each `SourceEntry` in `sources.yaml` may declare a closed `snapshot` descriptor (replacing legacy per-witness `snapshot_sha256` fields):

- `path`: optional safe relative path inside `citena/snapshots/` (defaulting to `<source_id>/<rel_path>` when omitted); `..` traversal, absolute paths, drive prefixes, and escaping symlinks are rejected fail-closed.
- `sha256`: expected `sha256:<64 hex>` digest of the stored snapshot file bytes.
- `mode`: `verbatim` (default) or `excerpt`.
- `excerpt`: required when `mode: excerpt`, specifying either `lines: [start, end]` (inclusive 1-based line range with CRLF/CR normalized to LF) or a structural `container` selector delegated through `citena.parser/extract-container`.
- `upstream_sha256`: optional full upstream document digest recorded at fetch time for `mode: excerpt` snapshots.

During offline `verify`, `drift`, and `build`, `citena.shell.sources/open-snapshot-store` auto-mounts `citena/snapshots/` as a read-only 1-arg `:source-store` composed via `some-fn` behind any explicit `--source ID=PATH` mounts (explicit mounts take precedence).
Impure acquisition lives strictly under `citena snapshot fetch` and `citena snapshot refresh` alongside `citena snapshot capture` and offline `citena snapshot check`, executing exclusively through allowlisted `citena.shell.capture-cmd` plugins, slicing excerpts via `citena.snapshot/extract-excerpt`, gating refreshes through `citena.snapshot/check-snapshot` (skipping writes on `identical` or `outer_churn_only` unless `--force`), and writing atomically into `citena/snapshots/` without mutating manifests silently.
