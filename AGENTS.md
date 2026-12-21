# citena

Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.
Phase 1 ships in Clojure (JVM) behind language-agnostic YAML 1.2 manifests, offline Draft 2020-12 JSON Schemas, and conformance fixtures.
Plans live in `plans/`.

## Build and test

- `nix develop`: enters the Clojure development shell (`pinnedJdk` JDK 25, `clojure`, `babashka`, `clj-skill`, `clojure-lsp`, `clj-kondo`, `cljfmt`, `ripgrep`, `check-jsonschema`, `jq`, `git`, `deps-lock`) and updates the gitignored `nix-jdk` symlink; project skills live in `.agents/skills.yaml`.
- `nix fmt`: formats Nix, Clojure, YAML, and Markdown files via `treefmt` (`nixfmt`, `cljfmt`, `yamlfmt`, `rumdl-check`, `markdown-sentence-per-line`).
- `nix flake check`: runs formatting, `clj-kondo`, `clj-skill` smoke tests, offline Kaocha tests, CLI conformance, Markdown parity, and offline Draft 2020-12 JSON Schema validation of Nix-generated `packages.<system>.schemas`; stage new files first so Nix evaluates tracked paths.
- `menu`: lists categorized dev shell commands (`bench-*`, `build-*`, `lint`, `perf-*`, `tests`, `tests-junit`, `update-deps`, `update-flake`, `clj-skill`, `repl`, `repl-eval`, `repl-nrepl`, `repl-test`), with `bench-*`/`perf-*` provided by `nix-perf` and `repl-*`/`tests-junit` provided by `clojure-repl-nix`.
- `repl-nrepl`: starts the `:test:dev` headless `cider-nrepl` server on `127.0.0.1` port `0` (`.nrepl-port`), with `repl-eval` and `repl-test` wrapping `clj-skill` (provided by `clojure-repl-nix`).

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev`, building `packages.<system>.citena` and generating `packages.<system>.schemas` purely in Nix.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`) and contributor module (`dev/flake-module.nix`) holding `devShells`, `treefmt`, and `checks`.
- `deps.edn` and `deps-lock.json`: Clojure dependencies and `clj-nix` Maven lockfile (documents `:git/url` + `:git/sha` and `:local/root` downstream consumption).
- `resources/citena/defaults.yaml`: complete shipped defaults loaded via `citena.yaml` and merged recursively (maps merge, vectors replace whole).
- `src/citena/`: core pure Clojure namespaces (`result`, `yaml`, `defaults`, `privacy`, `schema`), with `src/citena/schema.clj` as the sole checked-in schema source of truth.
- `test/`: Kaocha unit and `test.check` property tests plus standalone YAML 1.2 schema validation fixtures under `test/fixtures/schemas/`.
- `tools/`: standalone contributor, on-demand schema export (`tools/export-schemas`), and check scripts invoked by `devshells.default` and `checks.*`.
- `plans/`: declarative implementation plans.
