---
state: implemented
needs:
  - Clojure core engine/goal
touches:
  - src/citena/schema.clj
  - src/citena/api.clj
  - src/citena/cli.clj
  - resources/citena/defaults.yaml
  - flake.nix
  - tools/check-schemas
  - tools/validate-schemas
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/schema_test.clj
  - test/citena/cli_test.clj
  - test/fixtures/schemas/
observed-commit: 19123af
---

# Offline JSON Schema composition and bundling

## Observed state

`packages.<system>.schemas` is built purely in Nix via `${citena-jvm}/bin/citena schema export --out "$out"` with `src/citena/schema.clj` as the sole checked-in schema source of truth, emitting 8 standalone Draft 2020-12 manifest schemas (`citations`, `drift-report`, `ir`, `ledger`, `provenance`, `sources`, `synth-lock`, `watch`) validated under `checks.<system>.schemas` against `test/fixtures/schemas/*.yaml`.
`src/citena/schema.clj` and `src/citena/cli.clj` offer no offline schema bundler or shared `defs.schema.json` catalog, so downstream Nix repositories (`agent-harness-specs`, `agent-skills-citena`) validating composite domain YAML files with `check-jsonschema` cannot reference `citena.Citation`, `citena.Reasons`, `citena.ReleaseRange`, or `citena.ObservationEntry` in pass-1 schemas without hardcoding impure `/nix/store` paths or copying schema fragments by hand.

## Desired state

- `packages.<system>.schemas` and `citena schema export` publish a deterministic `defs.schema.json` file containing every reusable `citena.*` `$defs` entry as the 9th Nix-generated schema alongside the 8 standalone manifest schemas (`citations`, `drift-report`, `ir`, `ledger`, `provenance`, `sources`, `synth-lock`, `watch`), all strictly Draft 2020-12 with zero remote `$id` URLs.
- `citena schema bundle --input <consumer-schema.json> [--out <bundled.json>] [--check]` (backed by pure `citena.schema/bundle-schema` and `citena.api/bundle-schema`) resolves canonical offline `urn:citena:schema:<name>#/$defs/<Def>` references (and transitive `citena.*` `$defs` dependencies) against `citena`'s authoritative registry into a single self-contained Draft 2020-12 JSON Schema with sorted keys and local `#/$defs/citena.*` pointers.
- Bundled output contains zero `/nix/store` paths, zero host filesystem paths, and zero remote HTTP/HTTPS `$id` or `$ref` URIs, and validates unmodified under both `check-jsonschema` and `com.networknt/json-schema-validator`.
- `--check` mode compares the deterministic bundled JSON against the target file on disk without writing and exits `1` on drift so downstream Nix flakes enforce bundled-schema freshness in `nix flake check`.
- `spec/SPEC.md` documents the canonical `urn:citena:schema:` reference syntax, closed property-level `$ref` composition, and the settled `allOf` + `unevaluatedProperties: false` compatibility option for consumers extending `citena` object shapes.

### Check

- Unit and CLI tests in `test/citena/schema_test.clj` and `test/citena/cli_test.clj` bundle a downstream composite schema referencing `citena.Citation`, `citena.Reasons`, `citena.ReleaseRange`, and `citena.ObservationEntry`, assert zero `/nix/store` or `http(s)://` strings in the output, verify idempotent byte-for-byte determinism, and test `--check` exit `0` vs `1` plus exit `2` on unresolved `urn:citena:schema:` references.
- Offline validation tests run both `check-jsonschema` and `com.networknt/json-schema-validator` against bundled consumer schemas with valid and invalid domain YAML 1.2 fixtures, including both property-level `$ref` embedding and `allOf` + `unevaluatedProperties: false` extension fixtures.
- `checks.<system>.schemas` (`tools/check-schemas` and `tools/validate-schemas`) verifies `defs.schema.json` metaschema validity and export parity in `packages.<system>.schemas` alongside the 8 manifest schemas and `test/fixtures/schemas/*.yaml`.
- `nix flake check` passes offline on supported systems with zero network access.

## Transition

1. Settle the canonical URN syntax, `defs.schema.json` export, and `allOf` / `unevaluatedProperties: false` option in [`_1-decisions.md`](_1-decisions.md#cross-bundle-offline-json-schema-composition).
2. Add pure transitive `$ref` resolution and deterministic bundling (`bundle-schema`) plus `defs.schema.json` export in `src/citena/schema.clj`, rejecting unknown URNs, remote HTTP/HTTPS `$id`/`$ref`, and name collisions in consumer `$defs` with structured `:schema/` errors.
3. Wire `citena.api/bundle-schema` and the AOT-safe `citena schema bundle` subcommand (with `--input`, `--out`, `--check`, settled closure-mode flag, and `babashka.cli/format-opts` help metadata) in `src/citena/cli.clj`.
4. Extend `tools/check-schemas`, `tools/validate-schemas`, `test/fixtures/schemas/`, `resources/citena/defaults.yaml`, `spec/SPEC.md`, and `spec/fixtures/` (`case.yaml` manifests) with downstream composite schema bundling fixtures validated offline by `check-jsonschema`.
