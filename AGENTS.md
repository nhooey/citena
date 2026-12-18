# citena

Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.
Phase 1 ships in Clojure (JVM) behind language-agnostic YAML 1.2 manifests, offline Draft 2020-12 JSON Schemas, and conformance fixtures.
Plans live in `plans/`.

## Build and test

- `nix develop`: enters the Clojure development shell (`pinnedJdk` JDK 25, `clojure`, `babashka`, `clj-kondo`, `cljfmt`, `check-jsonschema`, `jq`, `git`, `deps-lock`) and updates the gitignored `nix-jdk` symlink; project skills live in `.agents/skills.yaml`.
- `nix fmt`: formats Nix, Clojure, YAML, and Markdown files via `treefmt` (`nixfmt`, `cljfmt`, `yamlfmt`, `rumdl-check`, `markdown-sentence-per-line`).
- `nix flake check`: runs formatting, `clj-kondo`, offline Kaocha tests, offline Draft 2020-12 JSON Schema validation, and `packages.<system>.schemas` parity; stage new files first so Nix evaluates tracked paths.
- `menu`: lists categorized dev shell commands (`lint`, `tests`, `tests-junit`, `update-deps`, `update-flake`, `repl`, `repl-nrepl`).

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev` and publishing `packages.<system>.schemas`.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`) and contributor module (`dev/flake-module.nix`) holding `devShells`, `treefmt`, and `checks`.
- `deps.edn` and `deps-lock.json`: Clojure dependencies and `clj-nix` Maven lockfile (documents `:git/url` + `:git/sha` and `:local/root` downstream consumption).
- `resources/citena/defaults.yaml`: complete shipped defaults loaded via `citena.yaml` and merged recursively (maps merge, vectors replace whole).
- `src/citena/`: core pure Clojure namespaces (`result`, `yaml`, `defaults`, `privacy`, `schema`).
- `schemas/`: authoritative checked-in offline Draft 2020-12 JSON Schemas exported from `citena.schema`.
- `test/`: Kaocha unit and `test.check` property tests plus standalone schema validation fixtures under `test/fixtures/schemas/`.
- `tools/`: standalone contributor and check scripts invoked by `devshells.default` and `checks.*`.
- `plans/`: declarative implementation plans.
