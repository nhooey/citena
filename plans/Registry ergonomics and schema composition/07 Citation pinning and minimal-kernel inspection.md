---
state: implemented
needs:
  - offline-snapshot-sources-for-web-and-cli-witnesses
  - local-cli-output-scoping-selectors
  - negative-evidence-citation-semantics
  - html-dom-subset-container-anchoring
touches:
  - src/citena/yaml.clj
  - src/citena/anchor.clj
  - src/citena/html.clj
  - src/citena/pin.clj
  - src/citena/api.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/yaml_test.clj
  - test/citena/pin_test.clj
  - test/citena/cli_test.clj
observed-commit: 19123af
---

# Citation pinning and minimal-kernel inspection

## Observed state

`src/citena/cli.clj` and `src/citena/api.clj` verify, compose, and propose fuzzy recovery for saved citations, but provide no offline authoring command to list addressable containers, preview extracted minimal kernels, or emit verified YAML 1.2 citation snippets with computed digests.
`src/citena/yaml.clj` uses `org.snakeyaml/snakeyaml-engine` strictly for `Load` parsing (`parse-string`) with no YAML 1.2 emitter (`Dump`), and `src/citena/anchor.clj` (`resolve-span`) discards candidate match offsets and surrounding border contexts when failing on `:anchor/ambiguous-span`.

## Desired state

- `src/citena/yaml.clj` provides a pure deterministic YAML 1.2 Core Schema serializer (`emit-string`) backed by `org.snakeyaml.engine.v2.api.Dump` and `DumpSettings` (canonical block style, deterministic key ordering, keyword-to-string conversion, zero added dependencies) whose output round-trips cleanly through `citena.yaml/parse-string` without anchors, aliases, or merge keys.
- Pure core namespace `src/citena/pin.clj` (exposed via `citena.api/inspect-source` and `citena.api/pin`) supports the complete agent citation-authoring loop strictly offline and with zero filesystem mutation across Markdown AST containers, raw HTML `html_element` + `exclude` containers, `local_cli` `output_scope` projections, and whole-file anchors:
  - **Container discovery and minimal-kernel preview (`inspect-source`):** lists addressable Markdown AST containers (`address`, byte offsets, `text` and `rendered_text` previews), matched `html_element` occurrences with per-selector `exclude` match counts and stripped `rendered_text` kernel, or projected `local_cli` `output_scope` slices alongside computed `file_sha256`, optional `container_exact_sha256` and `container_norm_sha256`, and `snapshot_sha256` metadata.
  - **Deterministic citation pinning (`pin`):** accepts source bytes, optional `source_id` and `path`, optional container / `html_element` + `exclude` / `output_scope`, border span (`exact` or `start`/`end`, optional `prefix`, `suffix`, `occurrence`, `match_mode`), and `mode` (`cite | transclude | diverge | absence`), verifies unambiguous single resolution, computes exact deterministic `hashes` (`file_sha256`, optional `container_exact_sha256` and `container_norm_sha256`, `quote_sha256`) plus `snapshot_sha256` metadata, validates the emitted citation map against `:citena/Citation`, and round-trip verifies `:fresh` (`:unchanged`) against the same source bytes before returning `{:ok true}`.
  - **Ambiguity diagnostics and opt-in deterministic auto-borders:** ambiguous span matches without `occurrence` fail closed with structured candidate diagnostics listing every match's 1-based `occurrence`, offsets, and surrounding `prefix`/`suffix` context (sharing span-matching logic in `src/citena/anchor.clj`); specifying `occurrence` alongside `:auto-borders true` deterministically expands minimal surrogate-safe `prefix`/`suffix` borders uniquely identifying that occurrence without fuzzy heuristics.
- `src/citena/cli.clj` exposes an AOT-safe `citena pin` subcommand (with `babashka.cli/format-opts` help metadata and zero `requiring-resolve`) supporting:
  - Read-only offline source resolution via `--source ID=DIR` + `--source-id` + `--path` (enforcing `citena.shell.sources` containment and `--allow-store-root`) or direct `--file PATH` (enforcing `limits.max_file_bytes` and strict UTF-8).
  - Container and scope selectors across Markdown AST (`--container-kind`, repeatable `--heading-path`, `--index`, `--lang`, `--container-occurrence`), raw HTML (`--html-selector`, repeatable `--exclude`, `--container-occurrence`), and `local_cli` `output_scope` (`--scope-pointer`, `--scope-columns` + delimiter/header/row-key flags, `--scope-start`/`--scope-end`, or `--output-scope-file`).
  - Span and mode flags (`--exact` or `--start`/`--end`, `--prefix`, `--suffix`, `--occurrence`, `--match-mode`, `--mode`, `--auto-borders`), inspection switches (`--list-containers`, `--preview`), and `--format yaml|json|human` (default `yaml` emitting a ready-to-save YAML 1.2 citation snippet to stdout, `json` emitting RFC 8785 JCS canonical JSON `{citation, resolved, inspect, snapshot_sha256}`, and `human` rendering a readable kernel preview alongside the YAML snippet).
  - Zero on-disk file mutations, exit code `0` on unambiguous pin or inspection, exit code `1` on actionable match failures (`:anchor/missing-container`, `:anchor/ambiguous-container`, `:anchor/missing-span`, `:anchor/ambiguous-span`, `:anchor/border-mismatch`) with candidate diagnostics, and exit code `2` on CLI usage, invalid selector/mode, schema, I/O, or containment errors.
- `spec/SPEC.md` and `spec/fixtures/` specify `citena pin`, kernel inspection output shapes, ambiguity diagnostics, deterministic auto-border derivation, YAML 1.2 emission rules, and cross-language conformance fixtures (`case.yaml`).

### Check

- Unit and `test.check` property tests in `test/citena/yaml_test.clj` confirm `yaml/emit-string` round-trips citation and manifest maps through `yaml/parse-string`, `schema/decode`, and `schema/validate` while preserving YAML 1.2 Core Schema scalar types (`"on"`, `"yes"`, and ISO-8601 timestamps remain strings).
- Unit and `test.check` property tests in `test/citena/pin_test.clj` verify every citation pinned across Markdown AST containers, raw HTML `html_element` + `exclude` multi-`<p>` quotes, `local_cli` `output_scope` projections, whole-file anchors, and `mode: absence` validates against `:citena/Citation` and immediately evaluates as `:fresh` in `citena.drift/evaluate-citation`.
- Ambiguity and auto-border tests confirm repeated spans without `--occurrence` fail closed with exact candidate occurrences, offsets, and surrounding context, and `--occurrence N --auto-borders` derives minimal surrogate-safe deterministic borders that resolve unambiguously.
- CLI tests in `test/citena/cli_test.clj` verify `citena pin` across `--list-containers`, `--preview`, `--format yaml|json|human`, `--source ID=DIR` path/symlink containment (exit `2` on traversal or escape), zero filesystem mutations, exit `1` on missing/ambiguous containers or spans with diagnostic output, and exit `2` on invalid selectors or `match_mode: raw_markdown` with `--html-selector`.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli` with `pin` conformance fixtures (`case.yaml`) under `spec/fixtures/`.

## Transition

1. Settle the `citena pin` CLI surface, output formats, and read-only stdout-only boundary in [`_1-decisions.md`](_1-decisions.md#agent-citation-pinning-and-kernel-inspection).
2. Add pure `emit-string` (`org.snakeyaml.engine.v2.api.Dump`) to `src/citena/yaml.clj`, extract a shared `find-span-matches` helper in `src/citena/anchor.clj`, and expose element-match listing plus per-selector `exclude` match counts in `src/citena/html.clj` so `pin` shares exact verification semantics with zero duplicated logic.
3. Implement `src/citena/pin.clj` (`inspect-source`, `pin`, ambiguity diagnostics, surrogate-safe deterministic auto-borders, `:citena/Citation` validation, and `:fresh` self-check) and expose `citena.api/inspect-source` and `citena.api/pin` in `src/citena/api.clj`.
4. Add the AOT-safe `citena pin` subcommand in `src/citena/cli.clj` reusing `citena.shell.sources` containment and `citena.shell.fs/read-utf8-file`, keeping exit-code contracts unchanged on sibling subcommands.
5. Add unit, property, and CLI tests (`test/citena/yaml_test.clj`, `test/citena/pin_test.clj`, `test/citena/cli_test.clj`), cross-language `pin` conformance fixtures (`case.yaml`) under `spec/fixtures/`, and CLI/algorithm documentation in `spec/SPEC.md`.
