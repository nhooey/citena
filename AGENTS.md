# citena

Skill-agnostic Rust library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.
Plans live in `plans/`.

## Build and test

- `nix develop`: enters the Rust development shell (`cargo`, `rustc`, `clippy`, `rustfmt`, `rust-analyzer`, `pkg-config`); project skills are declared in `.agents/skills.yaml` and reconciled into `.agents/skills/` via `direnv`.
- `nix fmt`: formats Nix, Rust, and YAML files with `treefmt` (`nixfmt`, `rustfmt`, `yamlfmt`).
- `nix flake check`: verifies formatting and development-partition checks; stage new files before running it so Nix evaluates tracked paths.

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev`.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`) and contributor module (`dev/flake-module.nix`) holding `devShells` and `treefmt`.
- `plans/`: declarative implementation plans.
