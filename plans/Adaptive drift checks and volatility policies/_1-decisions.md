# Decisions — Adaptive drift checks and volatility policies

This document records the architectural soundness invariants, settled posture, and open design trade-offs for [Adaptive drift checks and volatility policies](_0-overview.md), building directly on [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md).
Each open decision states a reversible recommended default alongside the serious engineering alternatives evaluated and the concrete constraints rejecting each alternative.

## Pure per-run caching and pre-1.0 parity posture

- **Status:** Settled.
- **Decision:** Keep all source-byte, AST/DOM parse, and Level 2 container/scope caching strictly pure and scoped to a single evaluation run (an immutable cache map threaded through `citena.drift/evaluate-drift` and `citena.snapshot/check-snapshot`), emit only deterministic structural counters in `DriftStats` with zero wall-clock timings, keep every schema addition closed (`{:closed true}`) in `src/citena/schema.clj` exported purely via Nix `packages.<system>.schemas`, and keep all rules regex-free for byte-for-byte parity with [Native Rust port](../Native%20Rust%20port/_0-overview.md) under `citena`'s pre-1.0 (`0.x`) evolution posture.
- **Drivers:** Immutable per-run caching eliminates global mutable state, thread-safety hazards, and cache-invalidation bugs while collapsing repeated reads and parses from `O(citations)` to `O(unique changed files + unique changed containers)`.
  Omitting wall-clock timings preserves deterministic RFC 8785 JCS JSON reports and reproducible `nix flake check` runs across machines.

### Alternatives Considered

- **Persistent cross-run disk cache (`.citena-cache/`):** Avoids re-hashing unchanged files across CLI invocations, but introduces mtime/inode invalidation hazards, Nix read-only sandbox write failures, and stateful filesystem side effects that violate `citena`'s pure-core design.
- **Process-global memoization atom inside `citena.anchor`:** Simpler to retrofit on single-citation calls, but creates unbounded heap retention across long-lived library or REPL sessions and leaks state across tests with distinct parser adapters.

## Layered short-circuiting and audit boundary

- **Status:** Open (blocks `parse-once-source-cache-and-layered-short-circuit-evaluation`).
- **Recommended default:** Execute `:layered` outer-to-inner short-circuiting by default (`drift.check_mode: layered` in `resources/citena/defaults.yaml`), paired with an explicit `--full-audit` flag (`drift.check_mode: full`, always forced inside `citena pin`'s round-trip verification) that disables short-circuits while preserving parse-once caching:
  - **Pre-short-circuit guards:** Evaluate `:unanchored` witnesses, snapshot-only witnesses, missing source files, invalid UTF-8, missing or malformed `:span`/`:match_mode` (including `html_element` with `raw_markdown`), missing `:hashes`, and incomplete container-hash pairs before attempting any short-circuit so malformed anchors still fail deterministically as `quote-drift` / `:invalid-anchor` even on direct `citena.drift` calls.
  - **Level 1 → Level 2 short-circuit:** Keep `hashes.file_sha256` on every anchored citation as an `O(bytes)` pre-filter (even for volatile-outer sources, because unchanged vendored snapshots on disk skip DOM/AST parsing completely in steady-state CI).
    When observed `file_sha256` equals `hashes.file_sha256` and also equals `witness.snapshot_sha256` whenever `snapshot_sha256` is declared, short-circuit immediately to `:fresh` (`:reason :unchanged`, `:evaluated_to :file`, `:short_circuited true`) with zero AST/DOM parsing.
  - **Level 2 → Level 3 short-circuit:** When Level 1 differs and the citation defines a Level 2 boundary (`container` or `output_scope`), parse the file once (cached) and compute the Level 2 container/scope digest once (cached).
    Short-circuit before Level 3 span extraction (`:evaluated_to :container`, `:short_circuited true`) if and only if `container_exact_sha256` matches pinned `container_exact_sha256` AND the container is mathematically closed under Level 2 exact hashing (`raw_markdown` Markdown containers, `html_element` containers whose `container_exact_sha256` hashes the stripped `rendered_text` kernel directly, or `local_cli` `output_scope` projections).
    Never short-circuit Level 2 → Level 3 when `container_exact_sha256` mismatches (even if `container_norm_sha256` matches, because prose rewrapping can break `raw_markdown` exact spans or mutate `start`/`end` quote hashes) and never short-circuit Markdown `match_mode: rendered_text` (because an outer Markdown link-reference definition `[foo]: https://example.com` can alter `:rendered-text` inside a paragraph without modifying raw container bytes).
  - **Truthful partial `observed_hashes`:** Report only digests actually computed (`{:file_sha256 ...}` when short-circuited at `:file`, `{:file_sha256 ... :container_exact_sha256 ...}` when short-circuited at `:container`, and all applicable digests when evaluated to `:span` or under `--full-audit`).
- **Drivers:** Computing SHA-256 over raw file bytes is roughly 50–150x faster than parsing HTML5 DOM trees or CommonMark ASTs, so treating Level 1 as a universal `O(bytes)` short-circuit delivers near-zero parse work on unchanged snapshots while keeping `--full-audit` available whenever manifests are hand-edited or `citena` upgrades its extraction algorithm.
  Enforcing the exact Markdown `rendered_text` and `container_exact_sha256` soundness guards guarantees `:layered` never misclassifies a real upstream edit relative to `:full`.

### Alternatives Considered

- **Keep eager full evaluation as default and make layered short-circuiting opt-in (`--fast`):** Catches hand-edited manifest hash corruption on every default run, but penalizes every steady-state CI run with unnecessary AST/DOM parsing across unchanged files; `--full-audit` in CI on manifest-modifying PRs (and mandatory `:full` inside `citena pin`) provides integrity checking without taxing every run.
- **Omit `file_sha256` on volatile-outer sources and always parse from Level 2:** Eliminates one SHA-256 hash when a fresh webpage is fetched, but forces expensive HTML5 DOM parsing on every local and PR CI run where the vendored snapshot file has not changed since pinning.
- **Copy `pinned_hashes` into `observed_hashes` when short-circuiting:** Preserves all four keys on `DriftItem.observed_hashes` for legacy callers, but fabricates uncomputed digests and violates fail-closed auditability; every field in `:citena/ObservedHashes` is already optional in `src/citena/schema.clj`.
- **Short-circuit Level 2 → Level 3 on `container_norm_sha256` match alone:** Skips Level 3 on prose rewraps, but is unsound because rewrapping across a pinned `raw_markdown` quote causes `:missing-span` or `quote_sha256` mismatch (`quote-drift`), which would be misclassified as `context-drift`.

## Per-source volatility profiles and additive exclusion

- **Status:** Open (blocks `per-source-check-policies-and-reusable-volatility-profiles`).
- **Recommended default:** Model per-source check behavior using `design-hygiene`'s definitions-and-uses pattern rather than ad-hoc per-source booleans:
  - Ship baseline reusable profiles in `resources/citena/defaults.yaml` under `drift.profiles` (`static-file` with `outer_churn: report`, `volatile-web` with `outer_churn: suppress`, `volatile-cli` with `outer_churn: suppress`) with zero defaults hardcoded in Clojure.
  - Allow optional catalog-local `profiles:` in `sources.yaml` (closed `:citena/SourceProfile` maps supporting optional single-parent acyclic `extends` referencing shipped or catalog-local profiles) so a project citing 20 pages from one documentation host declares that site's shared `outer_churn` and `html_exclude` list once.
  - Attach optional `profile` and sparse `check_policy` (`outer_churn: report | suppress`, `html_exclude`, `html_exclude_extra`) on `:citena/SourceEntry` and optional sparse `check_policy` on `:citena/Citation`, resolving in strict precedence order (`static-file` default → profile chain → `SourceEntry.check_policy` → `Citation.check_policy`).
  - Compose DOM exclusions cleanly: `html_exclude` replaces inherited `html_exclude` (preserving standard config list-replace semantics so a layer can clear defaults), `html_exclude_extra` appends extra exclusions, and a citation's `html_element.exclude` unions additively with the effective source `check_policy` exclusions (deduplicated in deterministic order) unless the container sets `inherit_exclude: false`.
  - Enforce fail-closed boundary validation in `citena.graph` (delegating to `citena.policy`): any resolved anchored citation (declaring `span` or `hashes`) with effective `outer_churn: suppress` MUST declare a Level 2 boundary (`container` or `output_scope`); activating `outer_churn: suppress` on a whole-file anchor fails graph validation with a structured `:graph/` error while unanchored and snapshot-only witnesses referencing a `volatile-web` or `volatile-cli` source remain valid.
  - Thread the identical effective policy resolver (`src/citena/policy.clj`) through `citena.drift`, `citena.pin`, `citena.recovery`, and `citena.snapshot` so pinned digests always match verification digests.
- **Drivers:** Websites with rotating chrome typically host dozens of cited pages sharing one DOM layout (`nav.toc`, `.copy-button`, `.last-updated`, `time`), while individual pages or sections occasionally add one extra dynamic widget (`.pricing-currency-toggle`).
  Separating reusable site profiles from additive citation exclusions avoids copy-paste drift across `sources.yaml` and `citations.yaml` while preventing whole-file anchors from silently losing context protection.

### Alternatives Considered

- **Flat boolean flags directly on `SourceEntry` (`volatile_outer: true`, `suppress_ambient: true`) without reusable profiles:** Slightly smaller initial schema, but creates flag soup and forces every `SourceEntry` on the same website to duplicate identical `exclude` arrays and check settings.
- **Infer `outer_churn: suppress` automatically from `witness.kind: web_doc`:** Requires zero configuration on dynamic webpages, but silently suppresses genuine whole-page edits on immutable versioned web documentation, RFC archives, and static release notes.
- **Degrade `outer_churn: suppress` silently to `outer_churn: report` on whole-file anchors instead of failing in `citena.graph`:** Avoids graph errors on mixed whole-file-plus-container sources, but silently ignores an author's explicit policy; requiring whole-file citations on a volatile source to override `check_policy: {outer_churn: report}` explicitly keeps policy intent unmistakable and fail-closed.
- **Replace `html_element.exclude` wholesale whenever a citation specifies a custom `container`:** Matches naive map replacement, but breaks inheritance the moment a citation narrows `selector` from `"main"` to `"#limits"` or adds one local widget selector.

## Volatile inline text inside relevant containers

- **Status:** Open (blocks `bounded-inline-volatility-normalization-for-un-selectable-text`).
- **Recommended default:** Treat structural DOM `html_element` + `exclude` and `local_cli` `output_scope` as the primary mechanism for removing dynamic noise (handling the vast majority of dynamic widgets cleanly at the structural layer), and provide an explicit, opt-in, strictly regex-free `ignore_spans` list (`[{:start non-empty-string :end non-empty-string :max_chars pos-int?}]`) on `:citena/CheckPolicy` isolated in its own independently droppable leaf:
  - Runs deterministically in linear time over the extracted Level 2 text kernel prior to computing `container_exact_sha256`, `container_norm_sha256`, and Level 3 spans, matching literal `start` and `end` delimiters strictly within a single paragraph (never crossing `\n\n`) and strictly within `max_chars` (defaulting to and capped by `limits.max_ignore_span_chars` in `resources/citena/defaults.yaml`).
  - Replaces each matched volatile fragment with the fixed canonical visible sentinel `"[citena:volatile]"` (never `""`, preventing accidental word concatenation) so both `citena pin --preview` and `citena drift` diffs display scrubbed regions transparently alongside per-rule match counts.
  - Leaves an unclosed `start` (or match exceeding `max_chars` or crossing `\n\n`) untouched so upstream format shifts surface cleanly as `context-drift`, and fails closed with `:anchor/invalid-container` if scrubbing yields an empty/whitespace-only kernel.
- **Drivers:** Most dynamic web fragments carry a wrapping DOM element (`<time>`, `.last-updated`, `.badge`), but a persistent minority of documentation pages and plain-text CLI/Markdown sources emit bare inline timestamps or build numbers inside a relevant `<p>` (for example, `"Context limit is 200k tokens (page rendered 2026-12-20 15:04 UTC)."`).
  A bounded single-paragraph literal delimiter scrub uses the exact same regex-free matching primitive as `BorderSpan` and `border_section`, takes linear time with zero ReDoS exposure, guarantees byte-for-byte Clojure/Rust parity, and stays cleanly isolated in Leaf `03` so reviewers preferring a strictly structural engine can drop Leaf `03` with zero impact on Leaves `01`, `02`, `04`, and `05`.

### Alternatives Considered

- **Pure structural only (defer all inline text scrubbing — selectable by dropping Leaf `03`):** Eliminates text-rewriting rules from `spec/SPEC.md` and the Rust port completely, but leaves bare un-selectable timestamps inside relevant paragraphs with no safe mitigation other than tolerating recurring `context-drift` failures.
- **User-supplied regular expressions (`strip_regex: [...]`):** Expressive for arbitrary inline patterns, but re-introduces catastrophic backtracking (ReDoS), JVM `java.util.regex` versus Rust `regex` dialect drift, and brittle patterns that silently mask real prose changes.
- **Built-in English date/timestamp NLP scrubbers (`strip_iso_dates`, `strip_relative_times`):** Avoids user-authored delimiters, but silently destroys legitimate semantic dates in release tables and deprecation notices and creates an unbounded locale-dependent maintenance surface.
- **Suppress `context-drift` across the whole container (`container_churn: suppress`):** Silences bare timestamps with zero text scrubbing, but blinds drift detection to genuine semantic edits (such as inserting `"not"` beside a cited quote) anywhere inside that container.

## Suppressed outer-churn status and quiet reporting

- **Status:** Open (blocks `quiet-outer-churn-reporting-and-audit-observability`).
- **Recommended default:** When a citation has effective `outer_churn: suppress`, Level 1 bytes differ, and Level 2 `container_exact_sha256` matches, classify the item as `:status :fresh` with `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, and `:failed false`, and record a dedicated `summary.suppressed_outer_churn` count on `:citena/DriftSummary`:
  - **Human CLI output (`citena verify`, `citena drift`):** Append `(suppressed-outer=N)` to the summary line only when `N > 0` and omit suppressed-outer citation lines from default per-item listings so logs highlight only actionable drift (`quote-drift`, `context-drift`, unexpected `ambient-update`).
  - **Audit escape hatches:** Pass `--show-suppressed` (or configure `drift.show_suppressed: true` in `defaults.yaml`) to display suppressed-outer items in human output, and pass `--no-suppress` to disable `outer_churn: suppress` globally for a full raw-ambient audit run.
  - **Machine JSON output (`--format json`):** Always emit `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, `:evaluated_to`, `:short_circuited`, `:observed_hashes`, `summary.suppressed_outer_churn`, and `:stats` regardless of human verbosity flags.
  - **`drift.fail_on` interaction:** Mixed projects can configure `drift.fail_on: [quote-drift, ambient-update]` to fail strictly on unexpected outer edits in static repo files without false failures on container-verified volatile webpages.
- **Drivers:** Unlike `:unanchored` witnesses (which are never hash-verified), a suppressed-outer citation has its declared Level 2 content kernel cryptographically verified unchanged.
  Preserving `:status :fresh` alongside an explicit `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, and `summary.suppressed_outer_churn` keeps human logs scannable and `drift.fail_on` ergonomic while preserving complete cryptographic transparency for auditors.

### Alternatives Considered

- **Keep `:status :ambient-update` with `:suppressed true` and hide suppressed items only in human CLI formatting:** Reserves `:status :fresh` strictly for Level 1 byte-identical files, but keeps `summary.ambient-update` non-zero on every volatile webpage and forces downstream dashboards and `drift.fail_on: [quote-drift, ambient-update]` configurations to add suppression exceptions.
- **Introduce a sixth `:citena/DriftStatus` enum value (`:suppressed-ambient` or `:kernel-fresh`):** Separates Level 1 fresh from Level 2 fresh at the top-level status enum, but widens every exhaustive status switch across Clojure, Rust, and downstream consumers for a distinction already captured cleanly by `:reason :outer-churn-suppressed` and `:evaluated_to :container`.

## Offline snapshot refresh gating

- **Status:** Open (blocks `offline-snapshot-refresh-gating-via-kernel-digest-comparison`).
- **Recommended default:** Add a dedicated offline read-only `citena snapshot check` subcommand (backed by pure `citena.snapshot/check-snapshot` and `citena.api/check-snapshot`, with closed `:citena/SnapshotCheckReport` exported as `snapshot-check.schema.json` in `packages.<system>.schemas`) that evaluates a local `--candidate <file>` against all citations referencing `(source_id, path)` (or the source's default `container`/`output_scope` when zero citations yet reference that file) under the source's effective volatility policy:
  - Emit a deterministic three-way `:verdict` (`:identical`, `:outer-churn-only`, `:kernel-changed`), explicit booleans (`:raw_changed`, `:kernel_changed`, `:should_update`), per-citation drift results with `citena.privacy`-redacted diffs, and deterministic `DriftStats`.
  - Use `citena`'s standard `--check` exit-code contract: exit `0` when `:should_update` is `false` (`:identical`, or `:outer-churn-only` under `outer_churn: suppress` or `--kernel-only`), exit `1` when `:should_update` is `true` (`:kernel-changed`, `:outer-churn-only` under `outer_churn: report` without `--kernel-only`, or raw byte change on an unanchored snapshot-only witness), and exit `2` on CLI usage, schema, missing file, `max_file_bytes`, or path containment errors.
- **Drivers:** Stopping meaningless daily Git diffs on date-stamped or nonce-rotated webpages solves the upstream half of volatility noise: external fetchers discard outer-churn-only downloads automatically, keeping vendored snapshots byte-stable in Git so day-to-day `citena verify` stays on the zero-parse Level 1 fast path.
  Giving refresh gating its own subcommand avoids colliding with `citena drift`'s exit-code contract (where `ambient-update` exits `0`) and cleanly handles multi-citation source-wide aggregation rather than single-citation `citena pin` authoring.

### Alternatives Considered

- **Add a `--candidate` flag to `citena drift`:** Avoids adding a subcommand, but mixes project-wide drift verification with single-file refresh gating and creates conflicting exit-code semantics for `:outer-churn-only` on static sources.
- **Fold candidate comparison into `citena pin`:** Overloads a single-citation authoring tool with multi-citation source-wide refresh gating and forces fetchers to invoke pinning commands without span arguments.
- **Add network fetching or in-place snapshot overwriting (`citena snapshot refresh --write`):** Automates the fetcher step inside `citena`, but violates `citena`'s strictly offline, zero-network, read-only verification boundary and drags HTTP client auth, TLS, proxy, and retry complexity into the core engine.
