---
state: implemented
needs:
  - content-parser-protocol-and-built-in-backends
touches:
  - src/citena/frontend.clj
  - src/citena/frontends/yaml_tree.clj
  - src/citena/frontends/manifests.clj
  - src/citena/api.clj
  - src/citena/shell/fs.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/frontend_test.clj
  - test/citena/api_test.clj
observed-commit: 0c1ffc2
---

# Authoring frontend ingestion seam

## Observed state

`src/citena/api.clj` (`load-project`) hardcodes ingestion of flat `sources.yaml` + `citations.yaml` manifests and Hybrid B `document.yaml` via `src/citena/frontends/yaml_tree.clj`.
Downstream specification registries with domain-shaped authoring trees (such as `agent-harness-specs`'s `harnesses/<h>/<domain>.yaml`) and future Hybrid A (`*.src.md`) formats therefore require out-of-band `jq` or Babashka bridge scripts to materialize intermediate `citena` manifest files on disk before calling `citena`.

## Desired state

- `src/citena/frontend.clj` defines one pure, side-effect-free `Frontend` protocol lowering in-memory project file maps into canonical `citena` project inputs:
  - `(frontend-id frontend)` returns a canonical keyword identifier (for example, `:yaml-tree`, `:manifests`, `:hybrid-a`, or a downstream domain frontend keyword).
  - `(lower-project frontend raw-files opts)` takes an immutable map `{relative-path utf8-string-or-bytes}` plus options (`:parsers`, `:config`, `:leaf-handlers`, `:extension-keys`, `:known-refs`, `:registry`) and returns a `citena.result` holding `{:works :sources :witnesses :citations :ir :ledgers :watch}` (all keys optional), carrying structured source-path error locations on malformed inputs.
- Built-in frontends implement `Frontend` cleanly with zero behavioral regressions:
  - `:yaml-tree` (`src/citena/frontends/yaml_tree.clj`) implements `Frontend` for Hybrid B `document.yaml` plus optional `sources.yaml` / `citations.yaml` / `ledgers` / `watch` authoring files (while machine-generated `synth.lock.json` and `:defaults` config overrides remain loaded outside `Frontend/lower-project` by `citena.api/load-project`).
  - `:manifests` (`src/citena/frontends/manifests.clj`) implements `Frontend` for standalone `sources.yaml` + `citations.yaml` + optional `ledgers` / `watch` registries without a Hybrid B document.
- `citena.api/load-project` accepts `:raw-files` alongside `:frontend` (an explicit `Frontend` instance or registered keyword) and `:frontends` (a caller-supplied map `{keyword Frontend}`), lowering domain authoring trees directly in memory before running `citena.schema/validate`, `citena.graph/validate-graph`, `citena.drift`, `citena.compose`, `citena.emit`, and `citena.privacy` unconditionally.
- Downstream Clojure libraries and Nix-assembled domain CLIs (such as `agent-harness-specs` or future Hybrid A `*.src.md` packages) plug custom pure `Frontend` adapters directly into `citena.api` without shell, `jq`, or Babashka bridge scripts and without writing temporary manifest files to disk.
- `spec/SPEC.md` and `spec/fixtures/` specify the canonical lowered project shape (`{works, sources, witnesses, citations, ir, ledgers, watch}`) and cross-frontend equivalence invariants so any frontend lowering to identical IR and citations yields byte-identical drift reports, provenance, and composed outputs.

### Check

- Unit and integration tests in `test/citena/frontend_test.clj` and `test/citena/api_test.clj` confirm:
  - Built-in `:yaml-tree` and `:manifests` frontends preserve baseline `load-project`, `verify`, `drift`, `compose`, `build`, and `provenance` behavior.
  - A representative custom domain `Frontend` (lowering multi-file `harnesses/<h>/<domain>.yaml` in-memory fixtures into canonical `sources`, `citations`, and `ir` nodes) runs end-to-end through `citena.api/verify`, `citena.api/drift`, and `citena.api/provenance` with zero filesystem I/O and full `citena.schema`, `citena.graph`, and `citena.privacy` enforcement.
  - Lowering errors propagate structured `:code` and source `:path` diagnostics cleanly without throwing raw exceptions, and custom frontends cannot bypass schema validation or graph cycle checks.
- `nix flake check` passes offline with zero regressions across `checks.<system>.tests` and `checks.<system>.conformance-cli`.

## Transition

1. Settle the `Frontend` protocol input/output map contract in [`_1-decisions.md`](_1-decisions.md#authoring-frontend-ingestion-protocol).
2. Define `Frontend` and built-in frontend registry dispatch in `src/citena/frontend.clj`, refactor `src/citena/frontends/yaml_tree.clj` to implement `Frontend`, and extract standalone manifest lowering into `src/citena/frontends/manifests.clj`.
3. Update `src/citena/api.clj` (`load-project` and `ensure-loaded`) to accept `:raw-files`, `:frontend`, and `:frontends` alongside direct in-memory `:sources`/`:citations`/`:ir` map inputs.
4. Expose an optional `--frontend <id>` flag on `src/citena/cli.clj` for built-in and statically registered wrapper frontends (AOT-safe, zero `requiring-resolve`).
5. Add unit and custom-domain integration tests (`test/citena/frontend_test.clj`) and document the frontend contract in `spec/SPEC.md`.
