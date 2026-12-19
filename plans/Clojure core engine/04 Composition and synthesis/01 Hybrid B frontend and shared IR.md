---
state: implemented
needs:
  - core-schemas-and-json-schema-export
  - markdown-ast-and-utf-8-offset-adapter
touches:
  - src/citena/ir.clj
  - src/citena/frontends/yaml_tree.clj
  - src/citena/schema.clj
  - schemas/
  - test/citena/ir_test.clj
---

# Hybrid B frontend and shared IR

## Observed state

No canonical composition IR or Hybrid B YAML-tree authoring frontend exists in `src/citena/`.

## Desired state

- `src/citena/ir.clj` defines and registers the canonical internal representation schema in `citena.schema` (**Tree of Sections -> Discrete Rules/Blocks -> Markdown Prose with Inline Quote Slots**), supporting:
  - Deterministic leaf nodes (`excerpt`, `prose`, `observation`, `bibliographic`, plus caller-registered extension leaf kinds validated through `:leaf-handlers` `:schema` entries).
  - Deterministic mechanical `combine` nodes and locked `synthesize` combine nodes.
  - Optional metadata (`disposition`, `reasons`, `citations`, `traces_to`, `origin`, `verification_status`, `rejected_alternatives`, `tags`, and declared client extension keys) with minimal required fields.
- `src/citena/frontends/yaml_tree.clj` implements **Hybrid B (YAML rule tree + Markdown micro-template bodies)** parsed strictly via `citena.yaml` (YAML 1.2 Core Schema):
  - YAML owns hierarchy, ordering, inheritance, and discrete rule/block boundaries, while each block's `body` is a short Markdown micro-template scanned AST-safely (skipping fenced code blocks and inline code spans) for `{{ref:id}}` quote slots.
  - Rejects dangling `{{ref:id}}` slots, duplicate node IDs, and inline hash/reason leakage.
  - Keeps `citena.ir` frontend-agnostic so a future Hybrid A prose-first frontend can lower into the exact same IR without downstream changes.
- `test/citena/ir_test.clj` validates standalone tracked fixture files covering minimal-metadata rules, extension leaf validation, dangling slots, duplicate IDs, and code-span `{{ref:...}}` preservation.

## Transition

- Implement `src/citena/ir.clj` with `:leaf-handlers` schema registration and export updated IR JSON Schemas under `schemas/`.
- Implement `src/citena/frontends/yaml_tree.clj` using `citena.yaml` and `citena.markdown`.
- Add standalone tracked fixture inputs and unit tests in `test/citena/ir_test.clj`.
