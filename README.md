# citena

Skill-agnostic Rust library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.

`citena` blends `cite` and `catena` (Latin for chain).
It provides the core domain-agnostic engine that feeds downstream tools such as `agent-skills-citena`:

- **Nested-envelope anchoring:** pin external excerpts with file hash, logical AST container anchor (`pulldown-cmark` / `tree-sitter`), and border-based span selectors rather than brittle line numbers.
- **4-state drift detection:** distinguish fresh references, ambient upstream updates, context drift, and quote drift or removal.
- **Ancestry and rationale graphs:** separate canonical works from witnesses, preserve dispositions (`included`, `omitted`, `rejected`, `superseded`), and split maintainer rationale from emitted output.
- **Hybrid-determinism composition:** combine deterministic leaf and assembly nodes with lock-verified synthesis nodes so builds and checks remain reproducible and offline.

## Development

```bash
nix develop
nix fmt
nix flake check
```
