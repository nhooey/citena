# citena

Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.
Ships as a native GraalVM CLI (`packages.<system>.default` → `citena-graal` with `citena-leyden` fallback) behind language-agnostic YAML 1.2 manifests, offline Draft 2020-12 JSON Schemas, `clj-kondo.exports`, and live conformance fixtures (`spec/fixtures/`).
Plans live in `plans/`.

## Build and test

- `nix develop`: enters the Clojure development shell (`pinnedJdk` JDK 25, `clojure`, `babashka`, `clj-skill`, `clojure-lsp`, `clj-kondo`, `cljfmt`, `ripgrep`, `check-jsonschema`, `jq`, `git`, `deps-lock`, `plans`) and updates the gitignored `nix-jdk` symlink; project skills live in `.agents/skills.yaml`.
- `nix develop .#analysis`: enters the opt-in structural analysis shell provided by `nix-dev-modules`.
- `nix fmt`: formats Nix, Clojure, Rust, YAML, and Markdown files via `treefmt` (`nixfmt`, `cljfmt`, `rustfmt`, `yamlfmt`, `rumdl-check`, `markdown-sentence-per-line`).
- `nix flake check`: runs formatting, `clj-kondo`, `clj-skill` smoke tests, offline Kaocha tests, CLI conformance across `jvm`/`leyden`/`graal`/`custom-jdk`/`jvm-tiered1`, Rust `pulldown-cmark` parity, offline Draft 2020-12 JSON Schema validation of Nix-generated `packages.<system>.schemas`, and `nix-dev-modules` hygiene checks (`dev-flake-input-shadowing`, `flake-lock-hygiene`, `plans`); stage new files first so Nix evaluates tracked paths.
- `menu`: lists categorized dev shell commands (`bench-*`, `build-*`, `gen-graal-config`, `lint`, `perf-*`, `tests`, `tests-junit`, `update-deps`, `update-flake`, `clj-skill`, `repl`, `repl-eval`, `repl-nrepl`, `repl-test`), with `bench-*`/`perf-*` and `repl-*`/`tests-junit` provided via `nix-dev-modules`.
- `repl-nrepl`: starts the `:test:dev` headless `cider-nrepl` server on `127.0.0.1` port `0` (`.nrepl-port`), with `repl-eval` and `repl-test` wrapping `clj-skill`.

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev`, defaulting `packages.<system>.default` and `packages.<system>.citena` to `citena-graal` (or `citena-leyden` where GraalVM is unsupported) and generating `packages.<system>.schemas` purely in Nix.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`) and contributor module (`dev/flake-module.nix`) adopting `nix-dev-modules` for `devShells`, `treefmt`, and `checks`.
- `deps.edn` and `deps-lock.json`: Clojure dependencies and `clj-nix` Maven lockfile (documents `:git/url` + `:git/sha` and `:local/root` downstream consumption).
- `resources/citena/defaults.yaml`: complete shipped defaults (`drift.strict: true`) loaded via `citena.yaml` and merged recursively (maps merge, vectors replace whole).
- `resources/clj-kondo.exports/io.github.nhooey/citena/`: exported `clj-kondo` hook configuration for `citena.result/let-ok`.
- `src/citena/`: `57` pure core and thin-shell Clojure namespaces (`api`, `anchor`, `cli/*`, `compose`, `dag`, `defaults`, `drift`, `emit/*`, `frontend`, `frontends/*`, `graph/*`, `hash`, `html`, `ir`, `json_parser`, `ledger`, `markdown/*`, `parser`, `path`, `pin`, `policy`, `privacy`, `provider`, `rationale`, `recovery`, `result`, `routes`, `schema/*`, `shell/*`, `snapshot`, `source_cache`, `synth`, `utf8`, `watch`, `yaml`).
- `test/`: Kaocha unit and `test.check` property tests plus standalone YAML 1.2 schema validation fixtures under `test/fixtures/schemas/`.
- `tools/`: standalone contributor scripts, Rust `pulldown-cmark` parity and NDJSON worker crate (`tools/pulldown-cmark-parity/`), on-demand schema export (`tools/export-schemas`), and check runners invoked by `devshells.default` and `checks.*`.
- `plans/`: declarative implementation plans.
