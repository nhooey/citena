---
state: proposed
needs:
  - Clojure core engine/goal
  - unanchored-witness-drift-classification
  - offline-snapshot-sources-for-web-and-cli-witnesses
  - local-cli-output-scoping-selectors
  - negative-evidence-citation-semantics
  - offline-json-schema-composition-and-bundling
  - html-dom-subset-container-anchoring
  - citation-pinning-and-minimal-kernel-inspection
---

# Registry ergonomics and schema composition

Extend `citena`'s canonical schemas, offline drift engine, authoring CLI, and schema exporter to support real-world specification registries that combine anchored repository excerpts with non-local web or CLI witnesses, minimal-kernel DOM/CLI scoping, negative-evidence claims, deterministic citation pinning, and downstream composite JSON Schemas.
Every extension preserves strict 4-state drift invariants for anchored citations, offline determinism with zero network I/O, and language-agnostic conformance parity across JVM Clojure and the planned native Rust port while embracing breaking pre-1.0 (`0.x`) improvements without legacy shims.

| Before | After |
| --- | --- |
| Non-local witnesses (`web_doc`, `local_cli`, `experiment`, `bibliographic`) without a local `--source` checkout fail as `quote-drift` / `missing-file` whenever drift checks run (forcing mixed registries to skip drift globally with `--no-drift` / `--graph-only`) | Unanchored non-local witnesses classify distinctly alongside drift-checked anchored citations without suppressing drift via `--no-drift` |
| Mutable upstream web pages and CLI outputs cannot participate in offline drift checks without failing on whole-page churn | Vendored offline snapshots bind through `--source` and preserve 4-state `ambient-update` (exit `0`) for anchored citations while reserving `:snapshot-mismatch` strictly for unanchored snapshot-only witnesses |
| Raw HTML webpage snapshots lack structural DOM scoping, forcing whole-file spans that break on nav chrome, CSS class hashes, wrapper `<div>`/`<span>` refactors, nonces, or footer widgets | Tier 1 prefers clean Markdown snapshots with Markdown AST containers (zero added deps), and optional Tier 2 `html_element` CSS-selector containers with optional `exclude` selectors hash only the stripped `rendered_text` kernel so outer chrome, class rotation, wrapper refactors, and excluded widgets classify as `ambient-update` (exit `0` even under `--strict`) |
| Multi-column CLI output mixes stable tool capabilities with host-local configuration state | Deterministic, regex-free output-scoping selectors isolate stable columns, JSON pointers, or sections before hashing |
| `unsupported` claims overload positive `mode: cite` with free-text `notes` when proving absence from an upstream catalog | Explicit negative-evidence citation semantics distinguish absence-from-enumeration proofs from positive citations |
| Downstream Nix repos cannot `$ref` `citena`'s `$defs` in pass-1 domain schemas without hardcoding `/nix/store` paths or copying schemas by hand | Offline schema bundling resolves canonical `citena` `$defs` into self-contained Draft 2020-12 consumer schemas validated by `check-jsonschema` |
| Agents authoring citations must manually guess container addresses, stripped `rendered_text` or `output_scope` projections, and four SHA-256 digests without kernel preview | Offline `citena pin` and `citena.api/pin` discover containers, preview stripped minimal kernels and `exclude` match counts, diagnose ambiguous spans, and emit round-trip-verified YAML 1.2 or JSON citation snippets with zero file mutation |

**Scope:** API / schema change · Targets `citena` canonical schemas, drift/graph/anchor/recovery/pin engine, CLI, and `spec/SPEC.md` conformance suite for downstream consumers (`agent-harness-specs`, `agent-skills-citena`) · Hard constraints: strictly offline verification and pinning, unweakened 4-state anchored drift invariants, zero remote JSON Schema `$id` URLs, and an intentional pre-1.0 (`0.x`) unstable API era embracing clean breaking schema and minimal-kernel improvements with zero backwards-compatibility shims until v1 freezes.

## Decisions needed

| Decision | Recommended default | Blocks | Details in `_1-decisions.md` |
| --- | --- | --- | --- |
| Unanchored witness status modeling and `--strict` exit behavior | Add `:unanchored` to `:citena/DriftStatus` (`failed: false` by default, including under `--strict`, opt-in via `drift.fail_on`) | `unanchored-witness-drift-classification` | [Unanchored witness classification](_1-decisions.md#unanchored-witness-classification) |
| Offline vendored-snapshot binding and `snapshot_sha256` churn semantics | Reuse `--source ID=DIR` + relative `path` with optional `etag` / `last_modified` metadata; treat `snapshot_sha256` as the Level 1 whole-snapshot baseline for anchored citations (`ambient-update`, exit `0`) and reserve `:snapshot-mismatch` (`quote-drift`) strictly for unanchored snapshot-only witnesses | `offline-snapshot-sources-for-web-and-cli-witnesses` | [Offline vendored-snapshot layout and `snapshot_sha256` semantics](_1-decisions.md#offline-vendored-snapshot-layout-and-snapshot_sha256-semantics) |
| Webpage DOM-subset scoping: capture-time Markdown extraction only vs. minimal-kernel `html_element` containers | Two-tier model: prefer Tier 1 clean Markdown snapshots (zero added deps), and add optional Tier 2 closed `html_element` container (`selector`, optional `exclude`, optional `occurrence`, `org.jsoup/jsoup` `1.24.1` MIT on JVM, Rust `scraper` `0.29.0` ISC in Phase 2) hashing only the stripped `rendered_text` kernel with zero canonical HTML markup serializer | `html-dom-subset-container-anchoring` | [Webpage DOM-subset scoping](_1-decisions.md#webpage-dom-subset-scoping) |
| Output-scoping selector primitives and schema placement | Optional regex-free `output_scope` (`columns`, `json_pointer`, `border_section`) on `LocalCliWitness` with optional citation-level override | `local-cli-output-scoping-selectors` | [Local CLI output scoping](_1-decisions.md#local-cli-output-scoping) |
| Negative-evidence encoding on citations | Add `:absence` to `:citena/Mode` (`transclude \| cite \| diverge \| absence`) with `verification_status` graph invariants | `negative-evidence-citation-semantics` | [Negative-evidence citation semantics](_1-decisions.md#negative-evidence-citation-semantics) |
| Offline consumer schema composition and `allOf` closure | `citena schema bundle` resolving `urn:citena:schema:` refs into self-contained `#/$defs/` plus optional `defs.schema.json` and property-level `$ref` guidance | `offline-json-schema-composition-and-bundling` | [Cross-bundle offline JSON Schema composition](_1-decisions.md#cross-bundle-offline-json-schema-composition) |
| Agent citation-pinning CLI surface and read-only boundary | Single offline, zero-mutation `citena pin` subcommand (`--list-containers`, `--preview`, `--auto-borders`, `--format yaml \| json \| human` defaulting to `yaml` via `snakeyaml-engine` `Dump`) with ambiguity diagnostics and round-trip `:fresh` verification | `citation-pinning-and-minimal-kernel-inspection` | [Agent citation pinning and kernel inspection](_1-decisions.md#agent-citation-pinning-and-kernel-inspection) |

## Desired state

- `citena.drift` and Nix-generated `drift-report.schema.json` (`src/citena/schema.clj`, `packages.<system>.schemas`) classify anchored citations strictly via the 4-state hash truth table while classifying unanchored non-local witnesses distinctly without false `quote-drift` / `missing-file` failures.
- Vendored `web_doc` and `local_cli` snapshots resolve through read-only `--source` containment, carry optional HTTP/CLI freshness metadata (`etag`, `last_modified`, `snapshot_sha256`, `stderr_sha256`), evaluate anchored citations through the standard 4-state nested-envelope hash truth table (`ambient-update` / exit `0` when non-cited snapshot bytes churn), and reserve `quote-drift` / `:snapshot-mismatch` strictly for unanchored snapshot-only witnesses whose raw bytes diverge from `snapshot_sha256`.
- Webpage snapshots support two complementary scoping tiers: clean Markdown / capture-time extracted snapshots anchor via Markdown AST containers with zero added dependencies, while an optional closed `html_element` container variant (`{:kind :html_element :selector "<css-selector>" :exclude [...] :occurrence pos-int?}`) backed by `org.jsoup/jsoup` (paired with Rust `scraper` in Phase 2) prunes non-content nodes (`<script>`, `<style>`, `<noscript>`, `<template>`, HTML comments) and `exclude`-matched widgets on a cloned subtree and hashes purely the stripped `rendered_text` kernel (`container_exact_sha256` before prose whitespace folding, `container_norm_sha256` after) so outer chrome, CSS class rotation, wrapper `<div>`/`<span>` refactors, and excluded widgets classify as `ambient-update` (exit `0` even under `--strict`) across `citena.anchor`, `citena.drift`, and `citena.recovery`.
- `LocalCliWitness` supports an optional deterministic, regex-free output-scoping selector that projects stable columns, RFC 6901 JSON Pointers, or literal border sections from captured CLI stdout before hashing so host-local state never triggers false drift.
- `:citena/Mode` and `citena.graph` represent negative-evidence citations explicitly for `verification_status: unsupported` claims, rejecting contradictory mode/status pairings and triggering drift review when an exhaustive upstream catalog changes.
- `citena` publishes deterministic offline schema composition tooling (`citena schema bundle` and shared `defs.schema.json` in `packages.<system>.schemas`) so downstream Nix flakes validate composite Draft 2020-12 domain schemas with `check-jsonschema` and `com.networknt/json-schema-validator` using zero `/nix/store` paths and zero hand-copied `$defs`.
- `citena pin` and `citena.api/pin` (plus `citena.api/inspect-source` and `citena.yaml/emit-string`) close the agent authoring loop strictly offline with zero filesystem mutation: discovering addressable containers, previewing extracted minimal kernels and `exclude` match counts, diagnosing ambiguous spans, deriving optional deterministic borders, computing exact digests, and emitting schema-validated, `:fresh`-verified YAML 1.2 or JSON citation snippets across Markdown AST, raw HTML `html_element` + `exclude`, `local_cli` `output_scope`, whole-file, and `mode: absence` citations.
- `spec/SPEC.md` and `spec/fixtures/` (`case.yaml` conformance manifests) specify every schema addition, classification rule, minimal-kernel HTML plain-text walker, CLI output-scoping transform, negative-evidence invariant, citation-pinning contract, and bundled schema parity fixture in language-agnostic form.

### Check

- `nix flake check` passes offline with `treefmt`, `clj-kondo`, Kaocha unit and `test.check` property tests, `checks.<system>.schemas` (`packages.<system>.schemas` export parity plus Draft 2020-12 validation against `test/fixtures/schemas/*.yaml`), and the full `spec/fixtures/` conformance suite.
- Anchored drift conformance fixtures produce identical 4-state classifications, exit codes, and digests alongside unanchored non-local witness fixtures that exit `0` by default and fail only when opted into `drift.fail_on`.
- Vendored `web_doc` and `local_cli` snapshot fixtures classify anchored snapshot citations as `ambient-update` (exit `0` even under `--strict`) when outer webpage chrome, CSS class hashes, wrapper `<div>`/`<span>` tags, `exclude`-matched widgets, or unselected CLI columns change while minimal-kernel container and quote digests hold, fail unanchored snapshot-only witnesses as `quote-drift` / `:snapshot-mismatch` on raw byte tampering, and flag visible prose edits inside a scoped `html_element` subtree or `output_scope` projection as `context-drift` or `quote-drift`.
- Negative-evidence fixtures validate `mode: absence` on `unsupported` claims, reject `mode: absence` on `verified` or `unverified` claims, and confirm `citena.compose` never transcludes absence citations.
- Consumer bundle fixtures compose `citena.Citation`, `citena.Reasons`, `citena.ReleaseRange`, and `citena.ObservationEntry` inside a closed downstream Draft 2020-12 schema with zero `/nix/store` strings or remote `$id` URLs and pass `check-jsonschema` offline.
- Pinning and inspection fixtures verify `citena pin` emits YAML 1.2 and canonical JSON snippets across Markdown AST, `html_element` + `exclude` multi-`<p>` quotes, `local_cli` `output_scope`, whole-file, and `mode: absence` inputs that validate against `:citena/Citation` and evaluate immediately as `:fresh` with zero on-disk file mutations.

## Scope boundaries

### Non-Goals

- **Backwards-compatibility shims during pre-1.0 (`0.x`) iteration:** `citena` is intentionally in a pre-1.0 unstable API era where real-world downstream drift feedback drives clean breaking improvements to schema fields, container selectors, and minimal-kernel normalization with zero dual-key aliases or legacy hash fallbacks; `src/citena/schema.clj`, Nix-generated `packages.<system>.schemas`, `citena schema bundle --check`, and `citena pin` keep consumers lock-stepped until v1 freezes (see [Pre-1.0 unstable-API evolution posture](_1-decisions.md#pre-10-unstable-api-evolution-posture)).
- **Baseline CLI and config ergonomics:** `watch.schema.json`, fail-closed `watch.yaml` validation, `--config` / `citena.yaml`, `--no-drift` / `--graph-only`, `--public-only`, unused-witness detection, qualified CLI error keywords, `babashka.cli/format-opts` help rendering, `malli.transform` normalizer consolidation, and JDK `PathMatcher` glob precompilation belong to the baseline core engine rather than this schema-evolution plan.
- **Live network crawling, live command execution, or in-place manifest rewriting:** `verify`, `drift`, and `pin` stay strictly offline and read-only, never fetching `web_doc` URLs, never invoking `local_cli` commands, and never mutating project manifests directly on disk; snapshot capture and manifest editing stay outside `citena`'s core loop.
- **Regex-based HTML or CLI output scraping:** arbitrary regular expressions introduce backtracking hazards and cross-engine dialect drift between JVM `java.util.regex` and Rust `regex`; both `html_element` DOM selection (restricted to the deterministic standard CSS subset shared by `org.jsoup/jsoup` and Rust `scraper`) and CLI output scoping stay strictly structural and regex-free.
- **Domain taxonomies and downstream manifests:** harness capability taxonomies and `tmux` probe runners belong to `agent-harness-specs`; skill frontmatter, model-tier profiles, and linter-fragment compilation belong to `agent-skills-citena`.
- **Native Rust reimplementation and `tree-sitter` code-form anchoring:** owned by [Native Rust port](../Native%20Rust%20port/_0-overview.md), which consumes the language-agnostic `spec/SPEC.md` and `spec/fixtures/` defined here once pre-1.0 schema iteration converges.

### Rabbit Holes

> [!WARNING]
> Do not weaken anchored 4-state drift semantics (`fresh`, `ambient-update`, `context-drift`, `quote-drift`) to accommodate unanchored witnesses; a missing `--source` checkout on a `git_span` or `local_file` anchor must still fail deterministically as `quote-drift` / `missing-file`.
> Do not emit `/nix/store` paths, absolute host paths, or remote HTTP/HTTPS `$id` URIs into bundled Draft 2020-12 consumer schemas, or downstream Nix builds and offline validators will break across machines and flake bumps.
> Do not allow `allOf` + `additionalProperties: false` silently to reject valid downstream extension keys; document and test the exact Draft 2020-12 composition patterns (`$ref` on properties vs. `unevaluatedProperties: false`) under both `check-jsonschema` and `com.networknt/json-schema-validator`.
> Do not short-circuit anchored snapshot citations as `quote-drift` on raw `snapshot_sha256` mismatch, or routine webpage refreshes (CSRF nonces, analytics hashes, nav chrome, `"Updated 2m ago"` banners) will break `citena`'s 4-state `ambient-update` contract.
> Do not hash raw or canonical HTML markup tags and attributes for `container_exact_sha256` on `html_element`, or routine CSS-in-JS class hash rotation (`class="css-a1b2c3"`) and wrapper `<div>`/`<span>` refactors will trigger false `context-drift` failures under `--strict`.
> Do not allow `jsoup`-proprietary or regex CSS pseudo-selectors (`:contains`, `:matches`, `:matchesOwn`, `:has`) in `html_element.selector` or `html_element.exclude`, or JVM Clojure and Phase 2 Rust `scraper` will diverge on conformance fixtures.
> Do not let `citena pin` guess occurrence `1` on ambiguous spans or rewrite project YAML files in place; keep pinning fail-closed, deterministic, and stdout-only.

## Architecture and domains

The plan splits into orthogonal deliverables covering drift classification, offline snapshots, minimal-kernel HTML/CLI scoping, negative evidence, schema bundling, and offline agent citation pinning:

```mermaid
flowchart LR
  core["Clojure core engine (goal)"]
  w01["01 Unanchored witness drift classification"]
  w02["02 Offline snapshot sources for web and CLI witnesses"]
  w03["03 Local CLI output scoping selectors"]
  w06["06 HTML DOM-subset container anchoring"]
  w04["04 Negative-evidence citation semantics"]
  w05["05 Offline JSON Schema composition and bundling"]
  w07["07 Citation pinning and minimal-kernel inspection"]

  core --> w01 --> w02
  w02 --> w03 --> w07
  w02 --> w06 --> w07
  w02 --> w07
  core --> w04 --> w07
  core --> w05
```

| Workstream | Owns | Leaf |
| --- | --- | --- |
| Unanchored drift | Distinct classification of non-local witnesses without local checkouts in `citena.drift`, `drift-report.schema.json`, and CLI | [01 Unanchored witness drift classification](01%20Unanchored%20witness%20drift%20classification.md) |
| Offline snapshots | Vendored `--source` snapshot resolution, Level 1 `snapshot_sha256` baseline (`ambient-update` for anchored snapshots vs. `:snapshot-mismatch` for unanchored snapshot-only witnesses), Tier 1 Markdown snapshot guidance, and `etag` / `last_modified` metadata for `web_doc` and `local_cli` | [02 Offline snapshot sources for web and CLI witnesses](02%20Offline%20snapshot%20sources%20for%20web%20and%20CLI%20witnesses.md) |
| CLI output scoping | Deterministic, regex-free projection (`columns`, `json_pointer`, `border_section`) over captured `local_cli` stdout | [03 Local CLI output scoping selectors](03%20Local%20CLI%20output%20scoping%20selectors.md) |
| Negative evidence | Explicit absence-from-enumeration citation mode (`mode: absence`), `verification_status` invariants, and drift triggers | [04 Negative-evidence citation semantics](04%20Negative-evidence%20citation%20semantics.md) |
| Schema bundling | Offline Draft 2020-12 `$ref` bundling (`citena schema bundle`), shared `$defs` export, and `allOf` / `unevaluatedProperties` compatibility | [05 Offline JSON Schema composition and bundling](05%20Offline%20JSON%20Schema%20composition%20and%20bundling.md) |
| HTML DOM scoping | Optional Tier 2 `html_element` CSS-selector container with `exclude` widget stripping and pure minimal-kernel `rendered_text` hashing (`org.jsoup/jsoup` on JVM, Rust `scraper` parity in Phase 2) across `anchor`, `drift`, and `recovery` | [06 HTML DOM-subset container anchoring](06%20HTML%20DOM-subset%20container%20anchoring.md) |
| Citation pinning | Offline read-only `citena pin` CLI, `citena.api/pin` and `citena.api/inspect-source`, `citena.yaml/emit-string`, minimal-kernel preview, ambiguity diagnostics, deterministic auto-borders, and round-trip `:fresh` YAML 1.2 snippet emission | [07 Citation pinning and minimal-kernel inspection](07%20Citation%20pinning%20and%20minimal-kernel%20inspection.md) |

- **Design rationale, pre-1.0 posture, and open trade-offs:** [`_1-decisions.md`](_1-decisions.md)
