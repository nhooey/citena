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

| Container kind | Addressing fields | Notes |
| --- | --- | --- |
| `heading_section` | `heading_path`, optional `occurrence` | Top-level heading through immediately before the next top-level heading of equal or lesser level, or EOF |
| `paragraph` | Optional `heading_path`, `index`, optional `occurrence` | Includes logical paragraphs inside tight and loose list items |
| `list_item` | Optional `heading_path`, `index`, optional `occurrence` | Bullet or ordered list item |
| `blockquote` | Optional `heading_path`, `index`, optional `occurrence` | Single or nested blockquote |
| `fenced_code` | Optional `heading_path`, optional `lang`, `index`, optional `occurrence` | Language is the first whitespace-separated token of the info string |
| `table` | Optional `heading_path`, `index`, optional `occurrence` | GFM table block |
| `code_form` | `language`, `node_type`, `symbol_path`, optional `occurrence` | Reserved for Phase 2 `tree-sitter` anchoring |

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
Parsers that omit `Paragraph` events inside tight `ListItem` blocks (such as Rust `pulldown-cmark`) must synthesize an implicit `paragraph` container for each contiguous inline run directly inside a `list_item` (delimited by block children or the end of the item) and wrap those inline nodes as a paragraph during plain-text rendering.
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

| Node kind | Output rule |
| --- | --- |
| `Text`, `Code` | Literal node text |
| `SoftLineBreak` | Single ASCII space `" "` |
| `HardLineBreak` | Single LF `"\n"` |
| `Emphasis`, `StrongEmphasis`, `Strikethrough`, `Link`, `Image`, `Heading`, `Paragraph`, `TableCell` | Direct concatenation of children |
| `FencedCodeBlock`, `IndentedCodeBlock` | Literal body with one trailing `\r\n`, `\n`, or `\r` stripped |
| `TableRow` (and `pulldown-cmark` `TableHead`) | Cell outputs joined with `" \| "` |
| `TableHead` (when wrapping `TableRow`), `TableBody`, `TableBlock`, `BulletList`, `OrderedList` | Non-blank child outputs joined with `"\n"` |
| `Document`, `BlockQuote`, `ListItem` | Non-empty child outputs joined with `"\n\n"` |
| `HtmlInline`, `HtmlBlock`, `ThematicBreak` | Empty string `""` |

## Normalization and canonical JSON

### Container-kind-aware whitespace normalization

`container_norm_sha256` hashes the UTF-8 bytes of the normalized container text:

- **Prose (`heading_section`, `paragraph`, `list_item`, `blockquote`):** convert CRLF and CR to LF, strip trailing spaces and tabs on each line, collapse runs of two or more newlines to paragraph breaks `\n\n`, fold single newlines to a single space, collapse horizontal whitespace runs to a single space, trim each paragraph, drop empty paragraphs, and join with `\n\n`.
- **Line-sensitive (`fenced_code`, `table`):** convert CRLF and CR to LF and strip trailing spaces and tabs on each line while preserving all newlines and indentation.

### RFC 8785 JCS canonical JSON

`synth.lock.json`, `provenance.json`, and synthesis digest inputs (`input_hash`, `prompt_hash`, `config_hash`) are serialized per RFC 8785 (JSON Canonicalization Scheme) using UTF-8 bytes with a trailing `\n` on emitted files.

## Border selectors and whole-file anchoring

Anchors validate three concentric envelopes:

1. `file_sha256`: SHA-256 of the complete raw source file bytes.
2. Optional structural `container`: when present, both `container_exact_sha256` and `container_norm_sha256` must be present; for whole-file anchors (`container` omitted), both container hashes must be omitted.
3. `span`: either `{exact, match_mode}` or `{start, end, match_mode}`, with optional `prefix`, `suffix`, and 1-based `occurrence`.

`match_mode` is mandatory and explicit:

- `raw_markdown`: searches raw container Markdown bytes (or full decoded UTF-8 file text for whole-file anchors).
- `rendered_text`: searches the normative AST plain-text walker output.

Unbordered or ambiguous multiple matches fail with `ambiguous-span` unless `occurrence` or tighter `prefix`/`suffix` borders disambiguate a single match.

## Drift classification and watch gaps

Every structural anchor resolves into the 4-state truth table below:

| `file` match | `container_exact` match | `container_norm` match | `quote` match | Status | Reason | `rewrap_only` |
| --- | --- | --- | --- | --- | --- | --- |
| `true` | `true` | `true` | `true` | `fresh` | `unchanged` | `false` |
| `false` | `true` | `true` | `true` | `ambient-update` | `ambient-edit` | `false` |
| any | `false` | `true` | `true` | `context-drift` | `rewrap-only` | `true` |
| any | any | `false` | `true` | `context-drift` | `semantic-edit` | `false` |
| any | any | any | `false` | `quote-drift` | `quote-changed` | `false` |

Missing files, missing/ambiguous containers, missing/ambiguous spans, border mismatches, missing sources, and invalid anchors classify as `quote-drift` with their specific `reason`.
Whole-file anchors evaluate `container_exact` and `container_norm` as `true`.
When a citation carries `disposition: rejected` and drifts to `context-drift` or `quote-drift`, `rejected_alert` is set to `true`.
Watch rules report unpinned (`added`) or hash-changed (`modified`) files matching declared glob patterns against the source inventory.

### Anchored vs. unanchored witness classification

Anchored citations (`git_span`, `local_file`, witnessless structural citations, or any citation declaring local `span` + `hashes`) always evaluate strictly through the 4-state hash truth table and fail as `quote-drift` with reason `missing-file` when their source document is absent.
Unanchored non-local witnesses (`web_doc`, `local_cli`, `experiment`, `bibliographic` declaring none of `container`, `span`, or `hashes`) partition before the missing-file fallback:

| Witness kind | Mounted local file | `snapshot_sha256` | Status | Reason | Default `failed` |
| --- | --- | --- | --- | --- | --- |
| `web_doc`, `local_cli` (or any non-local witness declaring `path` or `snapshot_sha256`) | Absent | Any | `unanchored` | `no-local-snapshot` | `false` |
| `experiment`, `bibliographic` (no `path`) | Absent | Absent | `unanchored` | `unanchored-witness` | `false` |
| `web_doc`, `local_cli` | Present | Present (matches raw bytes) | `fresh` | `unchanged` | `false` |
| `web_doc`, `local_cli` | Present | Present (diverges from raw bytes) | `quote-drift` | `snapshot-mismatch` | `true` |
| Non-local witness | Present | Absent | `unanchored` | `unanchored-witness` | `false` |

Malformed partial anchors on non-local witnesses (declaring `container` or `span` without required `span` + `hashes`) fail deterministically as `quote-drift` with reason `invalid-anchor`.
`unanchored` items report `failed: false` by default (including under `--strict`) and escalate to failure only when `unanchored` is explicitly listed in `drift.fail_on`.
`DriftSummary` always reports the `unanchored` counter alongside `fresh`, `ambient-update`, `context-drift`, and `quote-drift`.

### Offline vendored snapshots for `web_doc` and `local_cli`

- `WebDocWitness` accepts optional `etag` and `last_modified` HTTP freshness metadata alongside `url`, `snapshot_sha256`, `retrieved_at`, and `archive_url`.
- `LocalCliWitness` accepts optional `snapshot_sha256` (captured stdout digest) and `stderr_sha256` digests.
- Vendored snapshots bind strictly through read-only `--source <id>=<dir>` mounts and relative `path` containment (rejecting `..` traversal, escaping symlinks, and files exceeding `limits.max_file_bytes` with exit code `2`) with zero network I/O and zero subprocess execution.
- Tier 1 webpage snapshots stored as clean Markdown anchor directly with standard Markdown AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) and border `span` selectors.
- For anchored mounted snapshots (`span` + `hashes`, with optional `container`), Level 1 `file_match` requires raw snapshot bytes to match both `hashes.file_sha256` and (when declared) `witness.snapshot_sha256`; whole-snapshot churn outside an unchanged container and quote classifies as `ambient-update` (`ambient-edit`, exit `0`) unless callers opt into `drift.fail_on: [quote-drift, ambient-update]`.
- `quote-drift` with reason `snapshot-mismatch` (exit `1`) is reserved strictly for unanchored snapshot-only witnesses (mounted `web_doc` or `local_cli` carrying `snapshot_sha256` with `container`, `span`, and `hashes` all omitted) whose raw mounted bytes diverge from `snapshot_sha256`.

### Local CLI output scoping selectors (`output_scope`)

`LocalCliWitness`, `SourceEntry`, `Citation`, `IrCitation`, and `Anchor` accept an optional closed discriminated union `output_scope` (overlaid with precedence `citation` > `source_entry` > `witness`) that deterministically projects raw UTF-8 `local_cli` stdout before hashing and span resolution.
Overriding `output_scope` on a citation invalidates inherited `container_exact_sha256`, `container_norm_sha256`, and `quote_sha256` while preserving `file_sha256`.
When `output_scope` is present, `file_sha256` hashes raw stdout bytes, and `quote_sha256` hashes either the matched `span` inside the projected text or the entire projected string when `span` is omitted.
Changes outside the declared `output_scope` classify as `ambient-update` (`ambient-edit`, exit `0`), whereas changes inside the projected slice classify as `quote-drift` (exit `1`) with unified diffs computed over the scoped projection and redacted per `citena.privacy`.

Three regex-free projection modes are supported:

- **`columns`:** normalize `\r\n` and `\r` to `\n`, split into lines, and skip blank lines (empty or ASCII space/tab only when `delimiter: whitespace`; empty lines `""` when `delimiter` is a literal single character).
  Split each row either on maximal runs of ASCII space (`0x20`) and horizontal tab (`0x09`) with leading/trailing horizontal whitespace trimmed (`delimiter: whitespace`), or strictly on the literal single-character `delimiter` preserving empty cells.
  When `header_row` is `true` (row `1`) or a 1-based positive integer `N`, read row `N` as header names and treat subsequent rows as data rows; named string columns in `columns` or `key_column` require `header_row` and fail closed on missing or duplicate header names.
  Optional `key_column` and `row_key` (required together) filter data rows to exact literal matches in `key_column` and fail closed on zero matches or out-of-range indices.
  Select requested 1-based indices or header names in declared order, join columns per row with `" "` (`join: space`, default) or `"\t"` (`join: tab`), and join rows with `"\n"` (no trailing newline).
- **`json_pointer`:** decode UTF-8 JSON stdout preserving exact string object keys, parse `pointer` per RFC 6901 (`""` for root or `/` followed by tokens unescaped strictly as `~1` → `/` then `~0` → `~`, rejecting invalid `~` escapes), resolve object keys (checking key existence so JSON `null` is preserved) and strict non-leading-zero array indices (`0` or `[1-9][0-9]*`), and serialize the selected value via RFC 8785 JCS (`citena.hash/canonical-json`).
- **`border_section`:** normalize `\r\n` and `\r` to `\n` and extract the literal substring bounded by `start` and `end` (with optional `prefix`, `suffix`, and 1-based `occurrence`) using the same deterministic, regex-free disambiguation rules as `BorderSpan`.

Invalid JSON, invalid or missing JSON Pointer paths, out-of-range column indices, missing or duplicate header names, unmatched `row_key` filters, empty projections, and missing or ambiguous `border_section` markers fail closed with structured `:scope/*` errors (`quote-drift` in drift evaluation) without fuzzy heuristics.

## Offline JSON Schema composition and bundling

`citena schema export` (published purely in Nix as `packages.<system>.schemas`) emits 9 offline Draft 2020-12 JSON Schemas with sorted keys, `#/$defs/` local pointers, and zero remote HTTP/HTTPS `$id` or `$ref` URIs: the 8 standalone manifest schemas (`citations`, `drift-report`, `ir`, `ledger`, `provenance`, `sources`, `synth-lock`, `watch`) plus `defs.schema.json` (`$id: urn:citena:schema:defs`), which catalogs every reusable `citena.*` definition.

Downstream consumer Draft 2020-12 schemas reference reusable definitions via canonical offline URNs:

- `urn:citena:schema:<name>#/$defs/<Def>` where `<name>` is `defs` or one of the 8 manifest schema names and `<Def>` is defined in that schema (for example, `urn:citena:schema:defs#/$defs/citena.Citation`, `urn:citena:schema:defs#/$defs/citena.Reasons`, `urn:citena:schema:defs#/$defs/citena.ReleaseRange`, or `urn:citena:schema:ledger#/$defs/citena.ObservationEntry`).
- `urn:citena:schema:<name>` (for the 8 manifest schemas) referring to that manifest's root type.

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
- Citation `mode` supports `transclude`, `cite`, `diverge`, and negative-evidence `absence`: `mode: absence` is valid on `unsupported` and `partial` claims (or omitted status), rejected with `graph/invalid-absence-mode` on `verified` and `unverified` nodes or citations, never transcluded by `citena.compose` (`{{ref:id}}` markers strip cleanly), preserved in `provenance.json` and `pairs`, and drift-checked normally against anchored exhaustive upstream catalogs.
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

Witnesses of kind `local_file`, or marked `private: true`, `copyrighted: true`, or `visibility: private|copyrighted`, are redacted across `provenance.json`, `rationale.md`, `pairs`, `drift` diffs, `verify` JSON, `recover` proposals, `blast-radius`, and `synth.lock.json` unless `--show-private` / `:show-private true` is explicitly passed.
Structured path fields are replaced with `[redacted-local-file]` on `local_file` witnesses and on private/copyrighted `web_doc` and `local_cli` snapshot entries (including unanchored and `snapshot-mismatch` drift items), excerpt fields are replaced with `[redacted-excerpt]` (both configurable via `resources/citena/defaults.yaml`), and free-text fields (`notes`, `text`, `option`, `title`, `description`, `message`, `claim`) are scrubbed of collected private paths.

## CLI subcommands and exit-code contract

Supported subcommands:

- `citena verify [--source ID=PATH]... [--as-of ISO] [--target-release VER] [--strict] [--show-private] [--format human|json]`
- `citena build [--out DIR] [--source ID=PATH]... [--as-of ISO] [--target-release VER] [--show-private] [--format human|json] [--check]`
- `citena drift [--source ID=PATH]... [--strict] [--show-private] [--format human|json]`
- `citena recover [--source ID=PATH]... [--show-private] [--format human|json]`
- `citena synth [--check | --write] [--node ID]... [--cmd ARGV...]`
- `citena pairs [--source ID=PATH]... [--show-private] [--format human|json]`
- `citena provenance [--query report|clusters|frontier|blast-radius] [--target ID] [--show-private] [--format human|json]`
- `citena schema export [--out DIR]`
- `citena schema bundle --input FILE [--out FILE] [--check] [--open-allof] [--format human|json]`

| Exit code | Meaning |
| --- | --- |
| `0` | Fresh, `ambient-update`, `unanchored` (by default, even under `--strict`), `schema bundle --check` match, or non-strict `context-drift`, `:watch` gap, or `inconclusive` ledger row |
| `1` | `quote-drift` (including `snapshot-mismatch`), opted-in `drift.fail_on` status (such as `unanchored` or `ambient-update`), stale/missing/corrupt `synth.lock.json`, broken graph or cycle, `changed` or expired ledger entry, `build --check` or `schema bundle --check` mismatch, or `--strict`-escalated `context-drift`, `:watch` gap, or `inconclusive` ledger row |
| `2` | CLI usage error, YAML/JSON schema validation failure, unresolved schema bundle URN or `$defs` collision, I/O error, path/symlink containment violation, or external synthesizer execution failure |

External synthesis executes strictly via `ProcessBuilder` argv vectors sourced from CLI `--cmd` or user-level config (never from untrusted project manifests), scrubs the environment to an explicit allowlist, and enforces `synthesis.timeout_seconds` and `synthesis.max_stdout_bytes` from `resources/citena/defaults.yaml`.
