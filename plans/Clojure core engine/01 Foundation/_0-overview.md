---
state: implemented
needs:
  - clojure-and-nix-bootstrap
  - core-schemas-and-json-schema-export
---

# Foundation

## Observed state

The repository has an initial Rust `flake.nix`, Rust-oriented `.agents/skills.yaml`, and a short `README.md`.
No Clojure toolchain, `deps.edn`, `clj-nix` lockfile, REPL devshell commands, YAML 1.2 loader, shipped defaults file, Malli domain schemas, or offline Draft 2020-12 JSON Schema files exist yet.

## Non-goals

- Markdown AST parsing, byte-offset hashing, and drift algorithms belong to [02 Anchoring and drift](../02%20Anchoring%20and%20drift/_0-overview.md).
- Alternative runtime packages (`TieredStopAtLevel=1`, `customJdk`, JDK Leyden AOT cache, GraalVM `native-image`), benchmark harnesses, and `git-perf` historical statistics belong to [Runtime packaging and benchmarking](../../Runtime%20packaging%20and%20benchmarking/_0-overview.md); this domain establishes the pinned JDK 25 toolchain, REPL workflow, YAML 1.2 + defaults infrastructure, and core canonical schemas first.

## Rabbit holes

> [!WARNING]
> Keep `devShells.default` free of `citena`'s own compiled Nix package derivation so `direnv` and `nix develop` stay instant across source edits, and never reference non-existent `pkgs.git-perf` or `treefmt.programs.rumdl` attributes.

- Do not parse YAML with SnakeYAML 1.1 (`clj-yaml`); use `org.snakeyaml/snakeyaml-engine` configured for YAML 1.2 Core Schema with ISO dates preserved as strings, vector sequences, aliases disabled, and duplicate keys rejected.
- Do not scatter default configuration values in Clojure `get` fallback calls; put every default in `resources/citena/defaults.yaml` and merge sparse user overrides recursively (maps merge, lists replace whole).
- Do not leave `malli.json-schema` on its Draft-07 `#/definitions/` default; normalize exported schemas to Draft 2020-12 (`#/$defs/`, `$schema`, zero remote `$id`) and validate them offline with `check-jsonschema` and `com.networknt/json-schema-validator`.

## Subsystem contract

`01 Foundation` splits into two sequential deliverables so the reproducible Clojure + Nix + REPL + Kaocha development loop lands before defining the YAML 1.2 loader, shipped defaults, and unified canonical domain schemas.

## Desired state

- `flake.nix`, `deps.edn`, `deps-lock.json`, `tests.edn`, `.cljfmt.edn`, and `.clj-kondo/config.edn` configure a reproducible Clojure (JVM) workspace pinned to one `pinnedJdk` (JDK 25) with `clj-nix`, `numtide/devshell`, `treefmt-nix` (`programs.rumdl-check` + `document-skills#markdown-sentence-per-line`), Kaocha (`:kaocha.plugin/profiling` + `kaocha-junit-xml`), and interactive REPL commands (`repl`, `repl-nrepl`).
- `citena.yaml` parses YAML 1.2 Core Schema strictly via `org.snakeyaml/snakeyaml-engine`, and `citena.defaults` loads and merges `resources/citena/defaults.yaml`.
- `src/citena/schema.clj` defines the single authoritative, strict, closed Malli schemas (`:map {:closed true}`, explicit `{:kind :...}` tagged unions) for works, optional `work_id`, witnesses, `sources.yaml` overlays, strictly structural and whole-file anchors, 4-state `verification_status`, observation ledgers, and incremental domain registries, exporting validated offline Draft 2020-12 JSON Schemas (`schemas/citations.schema.json`, `schemas/sources.schema.json`, `schemas/ledger.schema.json`, plus incremental domain schemas) published as `packages.<system>.schemas` so downstream clients (`agent-harness-specs`, `agent-skills-citena`) consume them directly without parallel hand-written copies.

### Check

- `nix flake check` passes formatting (`treefmt`), linting (`clj-kondo`), schema and YAML 1.2 unit tests, offline Draft 2020-12 JSON Schema validation (`check-jsonschema` and `json-schema-validator`), and `packages.<system>.schemas` build and byte-for-byte export parity.
- `nix develop` creates the gitignored `nix-jdk` symlink and exposes sorted `repl`, `repl-nrepl`, `tests`, `tests-junit`, `lint`, `update-deps`, and `update-flake` commands via `menu`.
- `nix-store --query --requisites "$(nix eval --raw .#devShells.<system>.default.drvPath)"` excludes all `citena` package derivations.
