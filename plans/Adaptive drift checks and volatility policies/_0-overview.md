---
state: proposed
needs:
  - Registry ergonomics and schema composition/goal
  - parse-once-source-cache-and-layered-short-circuit-evaluation
  - per-source-check-policies-and-reusable-volatility-profiles
  - bounded-inline-volatility-normalization-for-un-selectable-text
  - quiet-outer-churn-reporting-and-audit-observability
  - offline-snapshot-refresh-gating-via-kernel-digest-comparison
---

# Adaptive drift checks and volatility policies

Make `citena`'s offline drift evaluation scale cleanly and stay quiet on dynamic upstream sources by caching parsed documents once per run, cascading outer-to-inner hash short-circuits (`file` → `container` → `span`), and adapting per-source check procedures through declarative volatility profiles and offline kernel-digest refresh gates.
Every optimization and suppression rule remains strictly offline, deterministic, fail-closed, auditable in structured JSON, and byte-for-byte portable across JVM Clojure and the planned native Rust port under `citena`'s pre-1.0 (`0.x`) evolution posture.

| Before | After |
| --- | --- |
| `citena.drift` reads, hashes, and re-parses the same mounted file once per citation, and eagerly resolves Level 2 containers and Level 3 spans even when Level 1 `file_sha256` matches | A pure per-run source cache reads and parses each `(source_id, path)` and Level 2 container at most once, short-circuiting Level 1 → `:fresh` with zero AST/DOM parsing and Level 2 → Level 3 when `container_exact_sha256` matches (with `--full-audit` forcing exhaustive verification) |
| Static Git repositories and volatile dynamic webpages (daily date banners, rotating CSRF nonces, bundle hashes, live counters) share one fixed check procedure and repeat site-wide DOM `exclude` lists on every citation | Named reusable `profiles` (`static-file`, `volatile-web`, `volatile-cli`, plus catalog-local `sources.yaml` profiles) and `check_policy` compose inherited site-wide `html_exclude` with additive citation-level exclusions and separate static `outer_churn: report` from dynamic `outer_churn: suppress` |
| Bare inline dynamic fragments inside an otherwise relevant block (such as `"(rendered 2026-12-20 UTC)"` with no CSS wrapper tag) force false `context-drift` or unsafe whole-paragraph suppression | Structural DOM `exclude` and CLI `output_scope` remain primary, backed by optional, strictly regex-free bounded literal `ignore_spans` (`start`, `end`, `max_chars`) audited in `citena pin --preview` |
| Dynamic webpage snapshots with expected outer chrome churn spam `ambient-update` rows in human CLI output and break projects enabling `drift.fail_on: [quote-drift, ambient-update]` for static files | Expected outer churn on container-scoped volatile sources classifies cleanly with quiet human summaries, explicit `suppressed_outer_churn` counters, deterministic `DriftStats`, and `--show-suppressed` / `--no-suppress` audit flags |
| External snapshot fetchers overwrite vendored HTML or CLI snapshots on every daily date or nonce rotation, producing meaningless Git diffs and invalidating Level 1 fast-path verification | Offline read-only `citena snapshot check` and `citena.api/check-snapshot` gate candidate files against effective source kernels (`:identical` \| `:outer-churn-only` \| `:kernel-changed`) before committing snapshot updates |

**Scope:** Perf, reliability, and schema change · Targets `citena` drift/cache/policy/snapshot/pin/recovery engine, closed Malli schemas (`packages.<system>.schemas`), `resources/citena/defaults.yaml`, CLI, and `spec/SPEC.md` conformance fixtures · Hard constraints: builds directly on [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md), stays 100% offline and deterministic with zero wall-clock telemetry, preserves unweakened 4-state anchored invariants and regex-free Clojure/Rust parity, and follows pre-1.0 (`0.x`) schema iteration without legacy shims.

## Decisions needed

| Decision | Recommended default | Blocks | Details in `_1-decisions.md` |
| --- | --- | --- | --- |
| Default layered short-circuiting, Level 2 soundness guards, and `--full-audit` boundary | Run `:layered` outer-to-inner short-circuiting by default with truthful partial `observed_hashes`, skip Level 2 short-circuit on Markdown `rendered_text` and on `container_exact_sha256` mismatch, expose deterministic `DriftStats`, and provide `--full-audit` (`drift.check_mode: full`) for exhaustive audits | `parse-once-source-cache-and-layered-short-circuit-evaluation` | [Layered short-circuiting and audit boundary](_1-decisions.md#layered-short-circuiting-and-audit-boundary) |
| Reusable volatility profiles, `check_policy` placement, and additive `html_exclude` composition | Ship built-in profiles in `resources/citena/defaults.yaml`, allow catalog-local `profiles:` in `sources.yaml` (acyclic `extends`), attach `profile` + `check_policy` to `SourceEntry` (and sparse `check_policy` to `Citation`), union inherited `html_exclude` with citation `html_element.exclude` unless `inherit_exclude: false`, and require a Level 2 boundary in `citena.graph` when `outer_churn: suppress` is active | `per-source-check-policies-and-reusable-volatility-profiles` | [Per-source volatility profiles and additive exclusion](_1-decisions.md#per-source-volatility-profiles-and-additive-exclusion) |
| Handling bare volatile inline text without a clean DOM selector | Keep structural `exclude` and `output_scope` primary and add opt-in, strictly regex-free bounded literal `ignore_spans` (`start`, `end`, `max_chars`, single-paragraph, canonical `"[citena:volatile]"` sentinel, previewed in `citena pin`) as an orthogonal droppable leaf | `bounded-inline-volatility-normalization-for-un-selectable-text` | [Volatile inline text inside relevant containers](_1-decisions.md#volatile-inline-text-inside-relevant-containers) |
| Classification status and CLI quietness for suppressed outer churn | Classify container-verified suppressed outer churn as `:status :fresh` with `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, and `summary.suppressed_outer_churn`, keeping human output quiet by default while exposing `--show-suppressed`, `--no-suppress`, and full JSON audit fields | `quiet-outer-churn-reporting-and-audit-observability` | [Suppressed outer-churn status and quiet reporting](_1-decisions.md#suppressed-outer-churn-status-and-quiet-reporting) |
| Offline snapshot refresh gating CLI surface and exit-code contract | Add read-only `citena snapshot check` (backed by `citena.snapshot/check-snapshot` and `citena.api/check-snapshot` with closed `:citena/SnapshotCheckReport` exported as `snapshot-check.schema.json`), emitting `:identical \| :outer-churn-only \| :kernel-changed` with exit `0` when no update is warranted, `1` when update is warranted, and `2` on usage/schema/I/O/containment error | `offline-snapshot-refresh-gating-via-kernel-digest-comparison` | [Offline snapshot refresh gating](_1-decisions.md#offline-snapshot-refresh-gating) |

## Desired state

- `citena.drift` threads a pure per-run source evaluation cache (`src/citena/source_cache.clj`) that reads and hashes each `(source_id, path)` at most once, lazily parses each Markdown AST or HTML5 `jsoup` DOM at most once, and caches resolved Level 2 containers (`heading_section`, `paragraph`, `html_element` + `exclude`, `local_cli` `output_scope`) once per distinct `(source_id, path, canonical-container, canonical-scope, effective-policy)` tuple.
- Default `:layered` evaluation cascades strictly outer-to-inner: matching Level 1 `file_sha256` (including declared `witness.snapshot_sha256`) short-circuits immediately to `:fresh` with zero AST/DOM parsing; when Level 1 differs, matching Level 2 `container_exact_sha256` short-circuits Level 3 span extraction whenever the container is sound for Level 2 closure (`raw_markdown`, `html_element`, or `local_cli` `output_scope`, never Markdown `rendered_text` and never when `container_exact_sha256` mismatches); `--full-audit` (`drift.check_mode: full`) disables short-circuits while retaining parse-once caching, and single-citation `evaluate-citation` preserves `:full` unless opting into `:layered`.
- `DriftReport` includes truthful partial `:observed_hashes`, per-item `:evaluated_to` (`:file | :container | :span | :none`) and `:short_circuited`, and deterministic wall-clock-free `:stats` (`sources_loaded`, `files_parsed`, `containers_evaluated`, `short_circuited_file`, `short_circuited_container`, `full_span_evaluations`).
- `resources/citena/defaults.yaml` ships baseline `drift.profiles` (`static-file`, `volatile-web`, `volatile-cli`), `sources.yaml` supports optional catalog-local `profiles:` with acyclic `extends`, `SourceEntry` and `Citation` support closed `:citena/CheckPolicy` overrides (`outer_churn`, `html_exclude`, `html_exclude_extra`), `html_element.exclude` composes additively over inherited site-wide exclusions (with `inherit_exclude: false` opt-out), `citena.graph` rejects `outer_churn: suppress` on anchored whole-file citations lacking a Level 2 boundary (while permitting unanchored and snapshot-only witnesses), and `citena pin` (forcing `:check-mode :full`) and `citena.recovery` resolve the identical effective policy.
- Optional regex-free bounded literal `ignore_spans` (`start`, `end`, `max_chars` capped by `limits.max_ignore_span_chars`) scrub single-paragraph volatile inline text to `"[citena:volatile]"` strictly inside the extracted Level 2 text kernel when explicitly opted in, audited via `citena pin --preview` without ever crossing paragraph breaks or weakening `context-drift` on surrounding prose.
- Container-verified outer churn on `outer_churn: suppress` sources classifies quietly (`:status :fresh`, `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`, `summary.suppressed_outer_churn`), omits noise from default human CLI output, leaves `drift.fail_on: [quote-drift, ambient-update]` clean for static sources alongside volatile web sources, and stays fully auditable via JSON, `--show-suppressed`, and `--no-suppress`.
- Offline read-only `citena snapshot check` (`citena.snapshot/check-snapshot`, `citena.api/check-snapshot`, Nix-generated `snapshot-check.schema.json` in `packages.<system>.schemas`) evaluates a candidate file against every citation or source-level kernel for `(source_id, path)` using the effective volatility policy, returning deterministic `:identical`, `:outer-churn-only`, or `:kernel-changed` verdicts with redacted diffs so external fetchers skip meaningless daily Git snapshot diffs.
- `spec/SPEC.md` and `spec/fixtures/` (`case.yaml` conformance manifests) specify every short-circuit rule, profile merge order, `ignore_spans` bound, quiet suppression counter, deterministic `DriftStats` counter, and `snapshot check` verdict in language-agnostic form for Phase 2 Rust parity.

### Check

- `nix flake check` passes offline with `treefmt`, `clj-kondo`, Kaocha unit and `test.check` property tests, `checks.<system>.schemas` (Draft 2020-12 validation of `packages.<system>.schemas` against `test/fixtures/schemas/*.yaml` including `sources`, `citations`, `drift-report`, `defs`, and `snapshot-check`), and `checks.<system>.conformance-cli` covering all `spec/fixtures/` cases.
- Counting-spy unit and property tests verify a single source file with 50 citations triggers `1` file read, `0` AST/DOM parses when Level 1 `file_sha256` matches, `1` AST/DOM parse and `1` container extraction when Level 1 differs and all 50 citations share one container (`0` Level 3 span searches on matching `container_exact_sha256`), and full Level 1–3 verification catching hand-corrupted manifest hashes under `--full-audit`.
- Soundness regression tests verify Level 2 never short-circuits when `container_exact_sha256` mismatches (even if `container_norm_sha256` matches), never short-circuits on Markdown `rendered_text` when an outer link-reference definition changes rendered text, and never short-circuits when `witness.snapshot_sha256` disagrees with `observed_file_sha`.
- Policy and observability tests verify inherited plus additive `html_exclude` composition, `citena.graph` rejection of `outer_churn: suppress` on whole-file anchors without Level 2 boundaries, quiet human CLI summaries versus `--show-suppressed` / `--no-suppress` / JSON output, and identical kernel digests between `citena pin` and `citena verify`.
- Snapshot refresh gate tests verify `citena snapshot check` exits `0` (`:identical` or `:outer-churn-only` on volatile-outer sources) when only date banners, CSRF tokens, or excluded widgets change, exits `1` (`:kernel-changed`) with redacted diffs when visible container prose changes, and exits `2` on containment or `max_file_bytes` violations.

## Scope boundaries

### Non-Goals

- **Base snapshot mounting, `html_element` + `exclude` parsing, CLI `output_scope`, and `citena pin`:** owned by [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md), which lands prior to this plan.
- **Live HTTP fetching, cron scheduling, or in-place snapshot/manifest rewriting:** `verify`, `drift`, `pin`, and `snapshot check` stay strictly offline and read-only; fetching candidate pages and committing refreshed snapshots belong to external fetcher scripts outside `citena`.
- **Regex-based inline text scrubbing or natural-language date/time heuristics:** arbitrary regular expressions and English-specific date/relative-time parsers introduce ReDoS hazards, JVM-versus-Rust dialect divergence, and accidental erasure of semantic dates in changelogs and release tables.
- **Persistent cross-process disk caches or wall-clock timing metrics:** caching is strictly pure and scoped to a single evaluation run, and telemetry records strictly deterministic structural counts so reports remain byte-for-byte reproducible across runs and Nix sandboxes.
- **Multi-runtime JVM/Leyden/GraalVM packaging and `hyperfine` startup benchmarks:** owned by [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md).
- **Native Rust reimplementation and `tree-sitter` code-form anchoring:** owned by [Native Rust port](../Native%20Rust%20port/_0-overview.md), which consumes the normative `spec/SPEC.md` and `spec/fixtures/` defined here.

### Rabbit Holes

> [!WARNING]
> Do not short-circuit Level 2 → Level 3 on `container_norm_sha256` match when `container_exact_sha256` differs, because prose line-rewrapping can break `raw_markdown` exact spans or mutate `start`/`end` quote hashes and turn genuine `quote-drift` into false `context-drift`.
> Do not short-circuit Level 2 → Level 3 on Markdown `match_mode: rendered_text` after Level 1 changes, because adding or editing a Markdown link-reference definition `[foo]: https://example.com` outside a container changes `:rendered-text` inside the container without changing `container_exact_sha256`.
> Do not allow `outer_churn: suppress` on a whole-file anchor lacking a Level 2 `container` or `output_scope`, or edits adjacent to a bare quote (such as inserting `"not"` before a cited phrase) can disappear silently without a container-level context check.
> Do not emit wall-clock durations or timestamps inside `DriftReport` `:stats`, or canonical JSON outputs and Nix sandbox conformance checks will lose determinism.
> Do not allow `ignore_spans` to use regular expressions, span across `\n\n` paragraph breaks, run unbounded without `max_chars`, or replace matches with an empty string `""` (which concatenates adjacent words silently).
> Do not bypass `citena.shell.sources` containment or `limits.max_file_bytes` when loading `--candidate` in `citena snapshot check`, or untrusted fetched HTML can exhaust memory or leak host paths.

## Architecture and domains

The plan builds directly on [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md) and separates per-run caching and short-circuit mechanics, declarative volatility policy resolution, optional inline volatile-span normalization, quiet reporting and audit observability, and offline snapshot refresh gating into five orthogonal leaves:

```mermaid
flowchart LR
  reg02["Registry ergonomics / 02 Offline snapshots"]
  reg03["Registry ergonomics / 03 CLI output scoping"]
  reg06["Registry ergonomics / 06 HTML DOM anchoring"]
  reg07["Registry ergonomics / 07 Citation pinning"]
  a01["01 Parse-once cache & layered short-circuit"]
  a02["02 Check policies & volatility profiles"]
  a03["03 Bounded inline volatility normalization"]
  a04["04 Quiet reporting & audit observability"]
  a05["05 Offline snapshot refresh gating"]

  reg02 --> a01
  reg03 --> a01
  reg06 --> a01
  a01 --> a02
  reg07 --> a02
  a02 --> a03
  a02 --> a04
  a02 --> a05
  a04 --> a05
  reg07 --> a05
```

| Workstream | Owns | Leaf |
| --- | --- | --- |
| Cache & short-circuit | Pure per-run read/parse/container cache (`src/citena/source_cache.clj`), Level 1 → 2 → 3 outer-to-inner short-circuit cascade with soundness guards, `--full-audit` mode, and deterministic `DriftStats` telemetry | [01 Parse-once source cache and layered short-circuit evaluation](01%20Parse-once%20source%20cache%20and%20layered%20short-circuit%20evaluation.md) |
| Profiles & policies | Closed `:citena/CheckPolicy` and `:citena/SourceProfile` schemas, shipped `defaults.yaml` and `sources.yaml` `profiles:` with acyclic `extends`, additive `html_element.exclude` composition, `citena.graph` Level 2 boundary guard, and `citena pin` / `citena.recovery` parity | [02 Per-source check policies and reusable volatility profiles](02%20Per-source%20check%20policies%20and%20reusable%20volatility%20profiles.md) |
| Inline normalization | Optional, strictly regex-free bounded literal `ignore_spans` (`start`, `end`, `max_chars`, single-paragraph, canonical `"[citena:volatile]"` sentinel) inside extracted Level 2 kernels with `citena pin --preview` auditing (independently droppable leaf) | [03 Bounded inline volatility normalization for un-selectable text](03%20Bounded%20inline%20volatility%20normalization%20for%20un-selectable%20text.md) |
| Quiet observability | Suppressed outer-churn classification (`:status :fresh`, `:reason :outer-churn-suppressed`, `:outer_churn_suppressed true`), `summary.suppressed_outer_churn`, quiet human CLI summaries, `--show-suppressed`, `--no-suppress`, and full JSON audit trails | [04 Quiet outer-churn reporting and audit observability](04%20Quiet%20outer-churn%20reporting%20and%20audit%20observability.md) |
| Snapshot gating | Offline read-only `citena snapshot check`, `citena.snapshot/check-snapshot`, `citena.api/check-snapshot`, and `snapshot-check.schema.json` comparing candidate files against effective source kernels before overwriting vendored snapshots | [05 Offline snapshot refresh gating via kernel-digest comparison](05%20Offline%20snapshot%20refresh%20gating%20via%20kernel-digest%20comparison.md) |

- **Design rationale, soundness proofs, and open trade-offs:** [`_1-decisions.md`](_1-decisions.md)
