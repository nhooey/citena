---
state: implemented
needs:
  - clojure-and-nix-bootstrap
touches:
  - flake.nix
  - src/citena/yaml.clj
  - src/citena/result.clj
  - src/citena/defaults.clj
  - src/citena/privacy.clj
  - src/citena/schema.clj
  - schemas/
  - test/citena/yaml_test.clj
  - test/citena/privacy_test.clj
  - test/citena/schema_test.clj
---

# Core schemas and JSON Schema export

## Observed state

No Clojure source namespaces, YAML 1.2 loader, errors-as-values contract, defaults loader, unified Malli domain schemas, or offline Draft 2020-12 JSON Schema files exist in the repository.

## Desired state

- `src/citena/yaml.clj` wraps `org.snakeyaml/snakeyaml-engine` strictly in YAML 1.2 Core Schema mode:
  - Preserves unquoted ISO-8601 dates and timestamps as strings rather than `java.util.Date`, and keeps `on`/`off`/`yes`/`no` as strings.
  - Decodes YAML sequences to Clojure vectors (`vec`) and mappings to keyword/string-normalized plain Clojure maps.
  - Disables YAML anchors, aliases, and merge keys by default (`setMaxAliasesForCollections(0)` and anchor rejection) and rejects duplicate mapping keys (`setAllowDuplicateKeys(false)`).
- `src/citena/result.clj` defines the uniform pure errors-as-values envelope (`{:ok true :value v}` and `{:ok false :errors [{:code kw :message str :path vec :span map?}]}`) used across every core module.
- `src/citena/defaults.clj` loads `resources/citena/defaults.yaml` through `citena.yaml` and merges sparse caller/project overrides recursively for maps while replacing vectors whole, with zero defaults hardcoded in Clojure code.
- `src/citena/privacy.clj` defines one universal witness-redaction policy (`redact-witness`, `redact-diff`, `redact-provenance`) applied across `PROVENANCE.json`, `RATIONALE.md`, `pairs`, `drift` diffs, `verify` JSON, and `synth.lock.json` so private `local_file` filesystem paths and verbatim copyrighted excerpts never leak unless an explicit local-only `--show-private` flag is set.
- `src/citena/schema.clj` is the single authoritative definition of strict, closed Malli schemas (`:map {:closed true}` and explicit `{:kind :...}` tagged unions) for citations, witnesses, source catalogs, and observation ledgers across `citena`, `agent-skills-citena`, and data-only consumers such as `agent-harness-specs`, with an extensible registry seam so Domains `02`–`04` and downstream clients register their own schemas cleanly:
  - **Works, witnesses, and source catalogs:** optional `work_id` on `Witness` (canonical `Work` when grouping FRBR witnesses; standalone witness otherwise), shared `sources.yaml` catalog entries referenced by `source_id` with claim-level `path`/`container`/`span`/`hashes` overlays, and six `Witness` variants (`git_span`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`).
  - **Nested-envelope anchors and canonical hashes:** `source_id`, `path`, optional `container` (Phase 1 logical Markdown AST addresses `heading_section | paragraph | list_item | blockquote | fenced_code | table`, or Phase 2 `tree-sitter` `code_form`; omitted for Phase 1 whole-file anchoring via `file_sha256` and border `span`), `span` (`prefix`, `exact` or `start`/`end`, `suffix`, `occurrence`, `match_mode` in `raw_markdown | rendered_text`), and `hashes` (`file_sha256`, optional `container_exact_sha256` and `container_norm_sha256` when `container` is present, `quote_sha256`, all `sha256:<hex>`).
  - **Citation semantics, rationale, and verification status:** `mode` (`transclude | cite | diverge`), `disposition` (`included | omitted | rejected | superseded`), `verification_status` (`verified | partial | unverified | unsupported`), `reasons` (vector of `{:audience :maintainer|:agent :text str}`), `citations` (canonical field name across all nodes), `traces_to`, `origin` (`original | derived | untraced`), optional `rejected_alternatives`, and unified `release_range` (`since`, `changed_in`, `differs_in`, `fails_in`).
  - **Unified base observation ledger:** `observed_at` (ISO-8601 string), `outcome` (`confirmed | changed | inconclusive`), `artifact_hashes`, optional `max_age_days`, optional `release_range`, and caller-typed `:details` extension map (accommodating both `agent-harness-specs` experiment rows and `agent-skills-citena` ablation rows).
- `citena.schema/export-json-schemas` configures `malli.json-schema/transform` with `{:malli.json-schema/definitions-path "#/$defs/"}`, normalizes top-level `:$defs`, injects `"$schema": "https://json-schema.org/draft/2020-12/schema"` with zero remote HTTP/HTTPS `$id` fields, and writes canonical offline JSON Schemas under `schemas/` (`schemas/citations.schema.json`, `schemas/sources.schema.json`, `schemas/ledger.schema.json`, plus incremental IR, drift-report, `synth.lock.json`, and `PROVENANCE.json` schemas as Domains `02`–`04` register them).
- `flake.nix` publishes the validated offline Draft 2020-12 schema bundle as a first-class Nix flake artifact (`packages.<system>.schemas`) so downstream clients—including data-only repositories like `agent-harness-specs` and Clojure clients like `agent-skills-citena`—consume `citena`'s canonical schemas directly rather than maintaining parallel hand-written copies.
- `test/citena/yaml_test.clj` and `test/citena/schema_test.clj` enforce YAML 1.2 Core Schema edge cases (`2026-04-01`, `on`/`no`, duplicate keys, alias rejection, vector decoding), Malli-to-JSON-Schema snapshot parity, and real Draft 2020-12 validation via `com.networknt/json-schema-validator` plus `check-jsonschema` in `nix flake check`.

## Transition

- Implement `src/citena/yaml.clj`, `src/citena/result.clj`, `src/citena/defaults.clj`, and `src/citena/privacy.clj` with unit tests in `test/citena/yaml_test.clj` and `test/citena/privacy_test.clj`.
- Author `src/citena/schema.clj` with closed tagged Malli schemas, extensible schema registry hooks, and Draft 2020-12 JSON Schema export (`#/$defs/` and `$schema`, zero remote `$id`).
- Export checked-in offline schemas under `schemas/`, expose `packages.<system>.schemas` in `flake.nix`, and validate offline Draft 2020-12 compliance and export parity with `com.networknt/json-schema-validator` and `check-jsonschema` in `test/citena/schema_test.clj` and `nix flake check`.
