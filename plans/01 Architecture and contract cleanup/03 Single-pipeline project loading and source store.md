---
state: implemented
needs:
  - schema-and-domain-model-unification
  - unified-parser-seam-and-utf-8-utilities
touches:
  - src/citena/api.clj
  - src/citena/frontend.clj
  - src/citena/frontends/manifests.clj
  - src/citena/frontends/yaml_tree.clj
  - src/citena/shell/fs.clj
  - src/citena/shell/sources.clj
  - test/
observed-commit: 313106b
---

# Single-pipeline project loading and source store

## Observed state

`src/citena/shell/fs.clj` and `src/citena/frontends/manifests.clj` duplicate `.yaml`/`.yml`/`.json` filename fallback tables, `citena.api/load-project` accepts 3–4 redundant keys per artifact (`:sources`/`:sources-yaml`, `:synth-lock`/`:synth-lock-json`/`:synth_lock`, `:ledger`/`:ledgers`/`:ledgers-yaml`), and `citena.api/adapt-source-store` uses `java.lang.reflect.Method` (`fn-accepts-3-args?`) to bridge five incompatible `:source-store` shapes.

## Desired state

- Human-authored manifests use strictly `.yaml` filenames (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`, `watch.yaml`, `ledger.yaml`, `ledgers/*.yaml`), while machine-generated artifacts keep `.json` (`synth.lock.json`, `provenance.json`, `drift-report.json`).
- `citena.shell.fs/read-project-dir` reads project files into a `{rel-path utf8-string}` map (respecting explicit path overrides) and feeds one pure `citena.frontend` + `citena.api/load-project` pipeline, removing duplicated manifest-probing tables and dual `:*-yaml`/`:*-json`/`:synth_lock`/`:ledger` keys on `raw-project`.
- `citena.api/load-project` accepts either `:raw-files` (lowered via `citena.frontend`) or already-parsed canonical Clojure maps (`:defaults`, `:sources`, `:citations`, `:document`, `:ir`, `:ledgers`, `:synth-lock`, `:watch`) with zero string-parsing aliases.
- `:source-store` uses one reflection-free contract across `citena.api`, `citena.drift`, `citena.snapshot`, `citena.source-cache`, and `citena.shell.sources`: either a nested map `{source-id {rel-path bytes-or-str}}` or a 1-arg function `(fn [{:keys [source-id path overlay]}] bytes-or-nil)`.

### Check

- `rg` finds zero occurrences of `fn-accepts-3-args?`, `java.lang.reflect.Method`, `:sources-yaml`, `:citations-yaml`, `:document-yaml`, `:ledgers-yaml`, `:synth-lock-json`, or `:synth_lock` in `src/`.
- All unit, frontend, CLI, and `conformance-graal` tests pass with zero GraalVM reflection entries needed for `:source-store`.

## Transition

1. Collapse `:source-store` across `citena.shell.sources`, `citena.source-cache`, `citena.drift`, `citena.snapshot`, and `citena.api` onto the 1-arg request-map contract and delete `fn-accepts-3-args?`.
2. Restrict `citena.frontends.manifests` and `citena.frontends.yaml-tree` to `.yaml` human manifests plus `synth.lock.json` and remove dual `:*-yaml`/`:*-json` keys from `citena.api/load-project`.
3. Simplify `citena.shell.fs/read-project-dir` to read project files into `:raw-files` (plus parsed `citena.yaml` defaults) and route through the single frontend pipeline.
4. Update `test/` callers to pass either `:raw-files` or canonical parsed maps and the 1-arg `:source-store` contract.
