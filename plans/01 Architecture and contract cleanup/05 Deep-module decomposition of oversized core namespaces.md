---
state: implemented
needs:
  - schema-and-domain-model-unification
  - single-pipeline-project-loading-and-source-store
touches:
  - src/citena/schema.clj
  - src/citena/schema/json_schema.clj
  - src/citena/schema/bundle.clj
  - src/citena/graph.clj
  - src/citena/graph/query.clj
  - src/citena/drift.clj
  - src/citena/watch.clj
  - test/
observed-commit: 313106b
---

# Deep-module decomposition of oversized core namespaces

## Observed state

Three core namespaces have grown past `1,000` LOC by combining distinct responsibilities in a single file: `src/citena/schema.clj` (`1,919` LOC: Malli registry + Draft 2020-12 export + `$ref` bundler), `src/citena/graph.clj` (`1,116` LOC: overlay/validation + provenance queries), and `src/citena/drift.clj` (`1,049` LOC: 4-state citation drift + `:watch` glob inventory checking).

## Desired state

- `citena.schema` remains the single deep public facade (`base-registry`, `extend-registry`, `decode`, `validate`, `export-all`, `bundle`) while delegating Draft 2020-12 JSON Schema generation to `src/citena/schema/json_schema.clj` and offline `urn:citena:schema:` bundling to `src/citena/schema/bundle.clj`.
- `citena.graph` owns overlay resolution and graph validation while delegating provenance reporting (`provenance-report`, `author-clusters`, `first-party-frontier`, `blast-radius`) to `src/citena/graph/query.clj`.
- `citena.watch` owns `:watch` glob compilation, pattern validation, and source-inventory gap evaluation (`validate-glob-pattern`, `evaluate-watch-gaps`), leaving `citena.drift` focused strictly on 4-state citation drift evaluation.

### Check

- Every existing public entry point on `citena.schema`, `citena.graph`, `citena.drift`, and `citena.api` passes all Kaocha unit, property, schema, and conformance tests with zero behavioral regressions.
- `clj-kondo` reports zero warnings or circular namespace dependencies, and each extracted module stays focused under ~650 LOC.

## Transition

1. Extract `src/citena/schema/json_schema.clj` and `src/citena/schema/bundle.clj` behind `citena.schema` and verify byte-identical `packages.<system>.schemas` output.
2. Extract `src/citena/graph/query.clj` behind `citena.graph` and update `citena.api` / `citena.emit.provenance` references if needed.
3. Extract `src/citena/watch.clj` from `src/citena/drift.clj`, updating `citena.frontends.manifests` and `citena.drift` to call `citena.watch`.
4. Run `clj-kondo`, Kaocha tests, and `nix flake check` to verify clean module seams.
