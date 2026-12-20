# citena

Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.
Phase 1 ships in Clojure (JVM) behind language-agnostic YAML 1.2 manifests, offline Draft 2020-12 JSON Schemas, and conformance fixtures.
Plans live in `plans/`.

## Build and test

- `nix develop`: enters the Clojure development shell (`pinnedJdk` JDK 25, `clojure`, `babashka`, `clj-skill`, `clojure-lsp`, `clj-kondo`, `cljfmt`, `ripgrep`, `check-jsonschema`, `jq`, `git`, `deps-lock`) and updates the gitignored `nix-jdk` symlink; project skills live in `.agents/skills.yaml`.
- `nix fmt`: formats Nix, Clojure, YAML, and Markdown files via `treefmt` (`nixfmt`, `cljfmt`, `yamlfmt`, `rumdl-check`, `markdown-sentence-per-line`).
- `nix flake check`: runs formatting, `clj-kondo`, `clj-skill` smoke tests, offline Kaocha tests, CLI conformance, Markdown parity, and offline Draft 2020-12 JSON Schema validation of Nix-generated `packages.<system>.schemas`; stage new files first so Nix evaluates tracked paths.
- `menu`: lists categorized dev shell commands (`lint`, `tests`, `tests-junit`, `update-deps`, `update-flake`, `clj-skill`, `repl`, `repl-eval`, `repl-nrepl`, `repl-test`).

## Warm-REPL development loop

- **Start per-worktree server:** run `repl-nrepl` (or `tools/repl-nrepl`) inside the active worktree to launch a headless `cider-nrepl` JVM on an ephemeral loopback port (`--bind 127.0.0.1 --port 0`) with `:test:dev` paths and dependencies, writing gitignored `.nrepl-port` at the worktree root so parallel worktrees never collide.
- **Evaluate and hot-reload:** run `repl-eval` (`clj-skill repl eval`) to require edited source or test namespaces with `:reload` and evaluate expressions against the warm JVM; `clj-skill` automatically selects the deepest matching worktree server and keeps `*ns*`, `*1`, and `*e` across calls.
- **Run fast tests and inspect failures:** run `repl-test <ns>` (`clj-skill cider test <ns>` or `<ns>/<var>`), `clj-skill cider retest`, and `clj-skill cider stacktrace` inside the warm JVM instead of paying cold JVM startup on every edit; use `clj-skill lsp ...` for static navigation via `clojure-lsp`.
- **Shut down cleanly:** terminate the `repl-nrepl` PID with `SIGTERM` when done so `nrepl.cmdline`'s shutdown hook removes `.nrepl-port` and no orphan JVM remains.
- **Keep cold runners for verification:** reserve cold Kaocha (`tests` / `clojure -M:test`) and `nix flake check` for non-blocking background checks and final pre-commit verification.

## Layout

- `flake.nix`: root consumer-facing flake using `flake-parts` `partitions.dev`, building `packages.<system>.citena` and generating `packages.<system>.schemas` purely in Nix.
- `dev/`: development-only flake inputs (`dev/flake.nix`, `dev/flake.lock`) and contributor module (`dev/flake-module.nix`) holding `devShells`, `treefmt`, and `checks`.
- `deps.edn` and `deps-lock.json`: Clojure dependencies and `clj-nix` Maven lockfile (documents `:git/url` + `:git/sha` and `:local/root` downstream consumption).
- `resources/citena/defaults.yaml`: complete shipped defaults loaded via `citena.yaml` and merged recursively (maps merge, vectors replace whole).
- `src/citena/`: core pure Clojure namespaces (`result`, `yaml`, `defaults`, `privacy`, `schema`), with `src/citena/schema.clj` as the sole checked-in schema source of truth.
- `test/`: Kaocha unit and `test.check` property tests plus standalone YAML 1.2 schema validation fixtures under `test/fixtures/schemas/`.
- `tools/`: standalone contributor, on-demand schema export (`tools/export-schemas`), and check scripts invoked by `devshells.default` and `checks.*`.
- `plans/`: declarative implementation plans.
