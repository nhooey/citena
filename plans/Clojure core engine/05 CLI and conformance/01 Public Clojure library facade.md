---
state: implemented
needs:
  - multi-output-emitters-and-projection-seam
  - four-state-drift-and-heuristic-recovery
touches:
  - src/citena/api.clj
  - test/citena/api_test.clj
---

# Public Clojure library facade

## Observed state

No unified public library facade exists for downstream Clojure clients such as `agent-skills-citena` to consume `citena` via `deps.edn`.

## Desired state

- `src/citena/api.clj` exposes a small, deep interface hiding internal module wiring while preserving full purity and dependency injection:
  - **Operations:** `load-project`, `verify`, `drift`, `recover`, `compose`, `build`, `synth-plan`, `synth-lock`, `provenance`, `pairs`, and `export-schemas`.
  - **Injected seams (opts map):**
    - `:defaults`: sparse overrides merged over `resources/citena/defaults.yaml`.
    - `:source-store`: `(fn [source-id rel-path] bytes-or-nil)` (plus optional file-inventory function for `:watch`) or an in-memory map for zero-disk tests.
    - `:markdown-adapter`: defaults to `citena.markdown.commonmark`.
    - `:leaf-handlers`: map of `leaf-kind -> {:schema MalliSchema :render-markdown (fn [node ctx] string-or-nil)}` so client leaves (such as `linter_rule`) validate, render into primary Markdown, and participate in empty-heading collapse.
    - `:node-classifier`: `(fn [node ctx] {:disposition :included|:omitted :reason {:audience :maintainer :text str}})` (or `nil` to retain existing disposition) supporting model-tier profile pruning with structured omission rationale.
    - `:primary-output`: `{:path "SKILL.md" :transform (fn [md resolved-ctx] md)}` (or `:emit-primary? false` with `citena.emit.markdown/render` exposed for multi-profile layouts).
    - `:projectors`: additional pure output emitters `(fn [resolved-ctx] {relative-path utf8-content})`.
    - `:ledger-detail-schemas`: optional Malli schemas for caller-typed observation ledger `:details` payloads.
    - `:as-of`: optional ISO-8601 instant (default `nil`) for deterministic ledger age checks.
    - `:show-private`: boolean (default `false`) controlling `citena.privacy` redaction for interactive local inspection.
    - `:synthesizer`: out-of-band runner adapter `(fn [{:keys [node-id inputs prompt model params]}] ...)`.
  - **Uniform contract:** every function validates inputs against `citena.schema`, performs zero implicit filesystem, clock, or network I/O, and returns a `citena.result` envelope (`{:ok true :value ...}` or `{:ok false :errors [...]}`).
- `test/citena/api_test.clj` exercises the complete lifecycle end-to-end in memory, including a mock `agent-skills-citena` client registering `:leaf-handlers` (`linter_rule` with `omit`/`rule_name`/`agent_reason`), `:node-classifier`, `:primary-output` frontmatter wrapping, multi-profile `:emit-primary? false`, `:ledger-detail-schemas`, and `:as-of`.

## Transition

- Implement `src/citena/api.clj` composing the pure modules from Domains `01` through `04` behind the documented opts and result contract.
- Add end-to-end in-memory integration and mock-client extension tests in `test/citena/api_test.clj`.
