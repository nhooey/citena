# Decisions — Registry ergonomics and schema composition

This document records the settled posture and open cross-repository design trade-offs between `citena`, `agent-harness-specs`, and `agent-skills-citena` for [Registry ergonomics and schema composition](_0-overview.md).
Each open decision states a reversible recommended default and the serious alternatives considered so reviewers can approve or redirect before implementation lands.

## Pre-1.0 unstable-API evolution posture

- **Status:** Settled.
- **Decision:** Keep `citena` intentionally in a pre-1.0 (`0.x`) unstable API era where breaking improvements to schema fields, container selectors (`html_element`, `exclude`), CLI `output_scope` primitives, minimal-kernel plain-text walkers, and `citena pin` flags land directly without backwards-compatibility shims, dual-key aliases, multi-version migration layers, or legacy hash fallbacks.
  Keep downstream consumers (`agent-harness-specs`, `agent-skills-citena`) lock-stepped through `src/citena/schema.clj` as the sole schema source of truth, Nix-generated `packages.<system>.schemas`, `citena schema bundle --check` in downstream `nix flake check`, and deterministic re-pinning via `citena pin` until real-world drift feedback stabilizes and v1 freezes.
- **Drivers:** Downstream agents authoring and verifying citations against live web documentation and CLI tools will uncover noisy or irrelevant drift bugs that are cleanest to eliminate at the extraction and schema layer before v1 freezes.
  Carrying legacy compatibility shims during `0.x` would bloat both Clojure and the planned Rust port with dead decoder branches and redundant conformance fixtures before real-world workflows converge.

### Alternatives Considered

- **Carry dual-key aliases and legacy hash fallbacks across `0.x` iterations:** Preserves unedited downstream manifests across minor tweaks, but multiplies conformance matrices across Clojure and Rust and preserves noisy legacy hashing modes indefinitely.
- **Freeze v1 schema immediately before downstream field trials:** Gives early stability, but locks in false-drift bugs discovered by downstream agents and pushes brittle workarounds into every consuming repository.

## Unanchored witness classification

- **Status:** Open (blocks `unanchored-witness-drift-classification`).
- **Recommended default:** Add `:unanchored` as a fifth value on `:citena/DriftStatus` alongside `:no-local-snapshot` and `:unanchored-witness` on `:citena/DriftReason`, add an `:unanchored` counter to `:citena/DriftSummary`, keep `:unanchored` non-failing (`failed: false`, exit `0`) by default even under `--strict`, and let strict consumers opt into failing via `drift.fail_on: [quote-drift, unanchored]`.
- **Drivers:** Specification registries like `agent-harness-specs` routinely mix anchored `git_span` / `local_file` citations with non-local `web_doc`, `local_cli`, `experiment`, and `bibliographic` witnesses in the same project and run `citena verify --strict` in CI.
  Classifying unanchored non-local witnesses as `quote-drift` / `missing-file` produces false verification failures and forces mixed downstream registries to suppress drift globally via `--no-drift` / `--graph-only`, hiding genuine anchored drift.
- **Anchored invariant:** Any witness of kind `git_span` or `local_file`, or any citation declaring local anchor `span` + `hashes` with a mounted `--source` root, still resolves strictly through the 4-state hash truth table and fails with `quote-drift` / `missing-file` when its source file is absent.

### Alternatives Considered

- **Separate top-level `unanchored` array on `DriftReport` (keep `DriftStatus` strictly 4-valued):** Keeps `:citena/DriftStatus` untouched, but splits citation evaluation results across two arrays, complicating per-citation joining in `pairs`, JSON reports, and downstream dashboards while still changing `DriftReport` and `DriftSummary`.
- **Emit `status: fresh` with an `unanchored: true` boolean flag:** Avoids widening `:citena/DriftStatus`, but violates fail-closed auditability because any tool filtering on `status == "fresh"` treats unverified remote citations as hash-verified.
- **Escalate `:unanchored` to exit code `1` under `--strict`:** Forces downstream registries that run `--strict` for `context-drift` and `:watch` gaps to weaken `--strict` globally whenever a single `bibliographic` or `experiment` witness lacks a local file; making failure opt-in via `drift.fail_on` gives exact policy control.

## Offline vendored-snapshot layout and `snapshot_sha256` semantics

- **Status:** Open (blocks `offline-snapshot-sources-for-web-and-cli-witnesses`).
- **Recommended default:** Reuse `citena`'s read-only `--source <id>=<dir>` mount plus optional relative `path` on `SourceEntry` (or `Citation`), extend `:citena/WebDocWitness` with optional `etag` and `last_modified` metadata, extend `:citena/LocalCliWitness` with optional `snapshot_sha256` (and optional `stderr_sha256`), and treat `snapshot_sha256` as the Level 1 whole-snapshot provenance baseline rather than a pre-anchor failure gate:
  - **Anchored snapshot citations** (mounted `web_doc` or `local_cli` snapshots declaring `span` + `hashes` and optional `container` or `output_scope`) evaluate through the standard 4-state nested-envelope hash truth table so whole-file or `snapshot_sha256` divergence with unchanged container and quote hashes classifies as `ambient-update` (exit `0`).
  - **Unanchored snapshot-only witnesses** (mounted snapshots with `snapshot_sha256` and no `container`/`span` + `hashes` anchor) verify raw mounted bytes directly against `snapshot_sha256`, returning `fresh` on match and `quote-drift` with reason `:snapshot-mismatch` (exit `1`) on divergence.
- **Drivers:** Reusing `--source <id>=<dir>` preserves `Path.toRealPath()` containment, `/nix/store` allowlisting, `limits.max_file_bytes`, and `:watch` glob inventory checks with zero extra CLI flags and zero network I/O.
  Webpages routinely mutate non-cited bytes on every refresh (CSRF nonces, analytics hashes, `"Updated 2m ago"` banners, nav chrome, cookie notices); failing anchored citations on raw `snapshot_sha256` mismatch breaks `citena`'s 4-state `ambient-update` contract, whereas workflows requiring strict whole-snapshot integrity can either use snapshot-only witnesses or opt into `drift.fail_on: [quote-drift, ambient-update]`.

### Alternatives Considered

- **Enforce `snapshot_sha256` as a strict pre-anchor integrity gate (`quote-drift` / `:snapshot-mismatch` on every byte change):** Guarantees immediate failure whenever vendored snapshot bytes differ from the witness digest, but causes false `quote-drift` on every routine webpage refresh whose cited container and quote are intact, defeating `citena`'s nested-envelope `ambient-update` model.
- **Content-addressed blob store (`--snapshot-store <dir>` keyed solely by `snapshot_sha256`):** Eliminates relative `path` on `SourceEntry`, but loses human-readable filenames in downstream Git diffs, prevents `:watch` glob tracking over vendored docs directories, and turns every upstream doc refresh into delete-plus-add blob churn rather than a readable diff.
- **Embed captured HTML/Markdown or CLI stdout inline in `sources.yaml`:** Keeps metadata and payload in one YAML file, but bloats `sources.yaml` past `limits.max_yaml_code_points`, breaks diff legibility, and mixes immutable provenance records with multi-kilobyte upstream captures.
- **Fetch `web_doc` URLs on demand behind an `--online` flag:** Violates `citena`'s strictly offline verification guarantee and breaks reproducible `nix flake check` sandbox builds.

## Webpage DOM-subset scoping

- **Status:** Open (blocks `html-dom-subset-container-anchoring`).
- **Recommended default:** Support a two-tier webpage snapshot model centered on minimal-kernel content hashing:
  - **Tier 1 (zero added dependencies, default preference):** Capture clean Markdown snapshots (upstream `.md` / `llms.txt` endpoints or external capture-time article extraction) and anchor them via Markdown AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`) plus border `span` selectors.
  - **Tier 2 (optional raw HTML minimal-kernel container):** Add a closed `:citena/HtmlElementContainer` variant (`{:kind :html_element :selector "<css-selector>" :exclude [...] :occurrence pos-int?}`) to `:citena/Container` backed by `org.jsoup/jsoup` (`1.24.1`, MIT license, zero mandatory runtime transitive dependencies; compile-time `org.jspecify/jspecify` `provided` only) on JVM and paired with Rust `scraper` (`0.29.0`, ISC license, built on Servo `html5ever` and `selectors`) in [Native Rust port](../Native%20Rust%20port/_0-overview.md).
    Restrict both `selector` and optional `exclude` to the deterministic standard CSS selector subset common to `org.jsoup/jsoup` and Rust `scraper`, strip `<script>`, `<style>`, `<noscript>`, `<template>`, HTML comments, and `exclude`-matched descendants (for example, `[".copy-button", "nav.toc", ".last-updated", "time"]`) on a cloned subtree, and walk the pruned subtree with a normative HTML plain-text walker that separates block boundaries cleanly and flattens transparent wrappers and inline tags seamlessly.
    Define `container_exact_sha256` over the UTF-8 bytes of that unnormalized stripped `rendered_text` kernel (before prose whitespace folding) and `container_norm_sha256` over `citena.hash/normalize-whitespace` applied to that same stripped kernel, with Level 3 spans matching in `match_mode: rendered_text`.
- **Drivers:** Many upstream documentation sites publish clean `.md` or `llms.txt` sources where Tier 1 needs zero extra parser machinery, while HTML-only sites vendor raw upstream HTML cleanly only when `citena` strips irrelevant DOM hierarchy, CSS class hashes (`class="css-a1b2c3"`), `data-*` attributes, wrapper `<div>`/`<span>` refactors, and noisy child widgets deterministically.
  Hashing the unnormalized stripped `rendered_text` kernel for `container_exact_sha256` ensures harmless markup churn inside `selector` produces zero drift even under `--strict` while eliminating the need to specify or maintain a cross-language canonical HTML markup serializer.
  Native JDK ships no HTML5/CSS-selector parser (`javax.swing.text.html` is HTML 3.2 only), so `org.jsoup/jsoup` on JVM paired with `scraper` on Rust is the minimal, well-maintained cross-language parser pair on the reuse ladder.

### Alternatives Considered

- **Hash canonical HTML markup serialization for `container_exact_sha256`:** Preserves a markup-level digest inside `selector`, but breaks on CSS-in-JS class hash rotation (`class="css-a1b2c3"`), `data-*` attributes, and wrapper `<div>`/`<span>` refactors—causing false `context-drift` (`:rewrap-only`) failures under `--strict`—while forcing both Clojure and Rust to maintain byte-identical canonical HTML serializers.
- **Tier 1 only (capture-time Markdown extraction with zero HTML parser in `citena`):** Keeps `deps.edn`, `deps-lock.json`, and Phase 2 Rust crates free of HTML parsing and CSS selector conformance surfaces; rejected as sole option because HTML-only sites force every consumer to maintain external HTML-to-Markdown extractors whose output drifts across converter upgrades, and raw HTML snapshots fall back to whole-file spans that lose Level 2 `context-drift` isolation.
- **Regex or ad-hoc tag stripping over raw HTML snapshots:** Avoids external parser dependencies, but fails on nested tags, malformed HTML5, character entities, and inline `<script>` / comment edge cases while introducing backtracking and JVM-versus-Rust dialect divergence.
- **Permit full `jsoup`-specific selector extensions (`:contains()`, `:matches()`, `:matchesOwn()`, `:has()`):** More expressive on JVM, but breaks byte-for-byte parity with Rust `scraper` (which follows W3C CSS selectors without `jsoup` regex or text pseudo-selectors) and re-introduces regex backtracking hazards.
- **Convert HTML to Markdown inside `citena` at verify time:** Reuses Markdown AST containers transparently, but couples hash stability to third-party HTML-to-Markdown conversion heuristics rather than deterministic DOM selection.

## Local CLI output scoping

- **Status:** Open (blocks `local-cli-output-scoping-selectors`).
- **Recommended default:** Add an optional closed discriminated union `output_scope` on `:citena/LocalCliWitness` (overridable on `SourceEntry` / `Citation` when multiple claims inspect different slices of one captured stdout) supporting three deterministic, regex-free projection modes:
  - `columns`: tabular projection selecting 1-based column indices or named header columns with explicit delimiter mode (`whitespace` or literal single-character `delimiter`), optional `header_row`, and optional literal row-key match (`row_key` / `key_column`) so commands like `codex features list` project `[feature, stage]` while dropping host-local `enabled` state.
  - `json_pointer`: RFC 6901 JSON Pointer (`pointer`) over UTF-8 JSON stdout serialized via RFC 8785 JCS before hashing so unrelated JSON keys or key ordering never cause false drift.
  - `border_section`: literal `start` / `end` line markers (matching `BorderSpan`'s regex-free semantics) for structured `--help` or plain-text CLI output.
- **Drivers:** Multi-column CLI tools mix stable capability metadata with machine-local configuration state on the same line, making whole-file hashing of captured stdout too noisy for CI drift checks.
  Restricting projections to regex-free deterministic primitives ensures byte-for-byte parity between JVM Clojure and the planned Rust port without regex engine divergence or ReDoS exposure.

### Alternatives Considered

- **Regex capture groups (`pattern` + `group`):** Concise for arbitrary CLI output, but introduces catastrophic backtracking hazards on untrusted snapshots and subtle flavor differences between `java.util.regex` and Rust `regex`.
- **Full JSONPath / jq expression language:** Expressive for complex JSON outputs, but drags a heavy query grammar and runtime into both Clojure and Rust conformance suites when RFC 6901 JSON Pointer plus RFC 8785 JCS covers deterministic field projection cleanly.
- **Witness-only `output_scope` (forbidding per-citation overrides):** Simpler schema surface, but forces downstream registries like `agent-harness-specs` to duplicate the same `LocalCliWitness` entry once per claimed feature row or help section.
- **Model CLI scoping exclusively as a `Container` variant (`:cli_output`):** Aligns with document containers, but forces non-document CLI projection fields into `citations.schema.json`'s Markdown container union even when a `LocalCliWitness` declares one canonical stdout projection for the whole source entry.

## Negative-evidence citation semantics

- **Status:** Open (blocks `negative-evidence-citation-semantics`).
- **Recommended default:** Extend `:citena/Mode` from `transclude | cite | diverge` to `transclude | cite | diverge | absence`, enforce in `citena.graph` that `mode: absence` is permitted on `verification_status: unsupported` (and `partial` when documenting an unsupported sub-capability), rejected on `verified` and `unverified`, and never transcluded in `citena.compose`, while still drift-checking the cited exhaustive catalog so maintainers re-verify whenever upstream adds rows or sections.
- **Drivers:** In `agent-harness-specs`, proving a harness lacks a hook, flag, or feature often relies on citing an exhaustive upstream table, enum doc, or `local_cli` listing that omits the capability.
  Distinguishing `mode: absence` mechanically prevents audit reports, `pairs`, and provenance graphs from misrepresenting an absence-from-enumeration citation as positive upstream documentation of non-support.

### Alternatives Considered

- **Keep `:citena/Mode` 3-valued and add an orthogonal `polarity: positive | negative` (or `evidence_kind: explicit | absence`) field on `:citena/Citation`:** Preserves exhaustive 3-way switches on `mode` in downstream callers, but allows invalid pairs such as `mode: transclude` with `polarity: negative` unless cross-field JSON Schema `if` / `then` constraints mirror Malli validation.
- **Encode negative evidence only in free-text `notes` or `reasons`:** Avoids schema changes, but leaves `citena.graph`, `pairs`, and downstream `agent-harness-specs` linters unable to verify whether an `unsupported` claim cites an explicit non-support statement or an exhaustive catalog.
- **Require `span` to be omitted for `mode: absence`:** Too rigid, because an exhaustive capability list is frequently a single `heading_section` or `table` container (or a `border_section` of `--help`) inside a much larger document where anchoring the specific catalog container isolates ambient edits elsewhere in the file.

## Cross-bundle offline JSON Schema composition

- **Status:** Open (blocks `offline-json-schema-composition-and-bundling`).
- **Recommended default:** Provide a deterministic offline `citena schema bundle` CLI subcommand (and `citena.schema/bundle-schema` library function) plus a canonical `defs.schema.json` artifact in `packages.<system>.schemas` that resolves `urn:citena:schema:<name>#/$defs/<Def>` references inside a consumer's Draft 2020-12 schema template and emits a single self-contained Draft 2020-12 JSON Schema with sorted keys, inlined `#/$defs/citena.*`, and zero `/nix/store` paths or remote `$id` URLs.
  For object extension, recommend property-level `$ref` composition as the primary closed-schema pattern and provide an opt-in `--open-allof` / `:closure-mode :unevaluated-properties` option emitting Draft 2020-12 `unevaluatedProperties: false` only for bundled extension targets while keeping standalone `citena` schemas strictly `additionalProperties: false`.
- **Drivers:** Downstream Nix flakes (`agent-harness-specs`, `agent-skills-citena`) validate domain YAML files offline with `check-jsonschema` and want to embed `citena.Citation`, `citena.Reasons`, `citena.ReleaseRange`, and `citena.ObservationEntry` without copying schema fragments by hand or embedding impure `/nix/store/<hash>` file URIs in tracked Git files.
  Emitting a bundled self-contained Draft 2020-12 file (verified by `--check` in downstream `nix flake check`) works directly with stock `check-jsonschema`, `com.networknt/json-schema-validator`, and YAML editors with zero custom URI resolver plugins.

### Alternatives Considered

- **Relative file `$ref` against symlinked `packages.<system>.schemas` or vendored schema copies:** Avoids adding a `bundle` command, but either re-introduces hand-vendored schema copies in Git or breaks relative resolution across Nix sandboxes and editor schema associations when symlinks traverse `/nix/store`.
- **Runtime URN catalog resolution (passing a `--catalog` or custom Python `referencing` registry to `check-jsonschema`):** Keeps consumer schemas unbundled, but stock `check-jsonschema` lacks built-in offline URN directory catalogs, forcing every downstream repo to maintain bespoke Python validator wrappers instead of calling `check-jsonschema --schemafile ...`.
- **Replace `additionalProperties: false` with `unevaluatedProperties: false` globally across all standalone `citena` schemas:** Simplifies `allOf` inheritance in consumers, but weakens compatibility with Draft-07-leaning editor validators and changes every standalone `packages.<system>.schemas` output even for consumers that only embed `$defs` as object properties.

## Agent citation pinning and kernel inspection

- **Status:** Open (blocks `citation-pinning-and-minimal-kernel-inspection`).
- **Recommended default:** Add one offline, read-only `citena pin` CLI subcommand (backed by pure `citena.pin`, `citena.api/inspect-source`, `citena.api/pin`, and a deterministic `citena.yaml/emit-string` serializer over `org.snakeyaml/snakeyaml-engine`'s `Dump` with zero added dependencies) supporting `--list-containers`, `--preview`, optional deterministic `--auto-borders` (only when paired with explicit `--occurrence N`), structured ambiguity diagnostics, and `--format yaml|json|human` (defaulting to `yaml` snippet emission on stdout), with schema validation and round-trip `:fresh` verification before returning exit `0`.
- **Drivers:** Agents saving citations exercise judgment over which structural container, `html_element` + `exclude` subset, or `local_cli` `output_scope` backs a claim, but cannot reliably compute `citena`'s four SHA-256 digests, heading slugs, or stripped `rendered_text` kernels by hand.
  Exposing container discovery, kernel preview (including per-selector `exclude` match counts), ambiguity diagnostics, and verified YAML 1.2 snippet emission behind one read-only subcommand closes the save → verify → feedback loop cleanly while keeping the pure-core / thin-shell boundary intact.

### Alternatives Considered

- **In-place manifest editing (`citena pin --write citations.yaml`):** Saves a copy-paste step for simple flat manifests, but rewrites user-authored YAML comments, key order, and multi-file IR layouts while coupling pinning to filesystem mutation; emitting clean YAML 1.2 or JSON to stdout keeps `citena pin` pure, composable, and safe across `citations.yaml`, `sources.yaml`, and `document.yaml`.
- **Split into separate `citena inspect` and `citena pin` top-level subcommands:** Separates discovery from snippet emission, but duplicates identical source-mounting, container, `exclude`, and `output_scope` CLI flags and widens top-level subcommand surface unnecessarily when `--list-containers` and `--preview` cover discovery directly on `citena pin`.
- **Auto-select the first occurrence on ambiguous spans:** Reduces retries on repeated phrases, but silently risks pinning the wrong passage; failing closed with candidate offsets and surrounding border context keeps saving strictly inference-guided and explicit.
- **Hand-format YAML snippets via string templates:** Avoids adding `Dump` to `src/citena/yaml.clj`, but introduces quoting bugs around multiline blocks, colons, and YAML 1.1 scalars (`yes`, `on`) when `org.snakeyaml/snakeyaml-engine` `Dump` is already pinned in `deps.edn`.
