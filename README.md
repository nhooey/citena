# citena

Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.

`citena` blends `cite` and `catena` (Latin for chain).
It ships as a pure Clojure core engine packaged as a native GraalVM binary (`citena-graal`, with `citena-leyden` fallback on unsupported hosts) behind language-agnostic YAML 1.2 manifests, offline Draft 2020-12 JSON Schemas, `clj-kondo.exports`, and a live conformance fixture suite (`spec/fixtures/`):

- **Nested-envelope anchoring:** pin external excerpts with `file_sha256`, logical AST/DOM/JSON/CLI container addresses (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`, `html_element`, `json_pointer`, `output_scope`), or whole-file border spans rather than brittle line numbers.
- **4-state drift detection:** distinguish fresh references (including quiet `outer_churn_suppressed`), ambient upstream updates, context drift, quote drift or removal, and unanchored witnesses, defaulting to `drift.strict: true` uniformly across `citena.api`, `citena.drift`, and `citena.cli`.
- **Ancestry and rationale graphs:** separate canonical works from witnesses, preserve dispositions (`included`, `omitted`, `rejected`, `superseded`), redact private `local_file` paths and copyrighted excerpts universally, and split maintainer rationale from emitted output.
- **Authoritative offline JSON Schemas:** define strict closed Malli schemas under `src/citena/schema/` (with programmatic IR extension helpers via `citena.schema/build-ir-node-schemas`) and publish 14 validated Draft 2020-12 JSON Schemas (`citations.schema.json`, `config.schema.json`, `defs.schema.json`, `drift-report.schema.json`, `ir.schema.json`, `ledger.schema.json`, `policy.schema.json`, `provenance.schema.json`, `routes.schema.json`, `snapshot-check.schema.json`, `sources.schema.json`, `synth-lock.schema.json`, `verify-report.schema.json`, `watch.schema.json`) as `packages.<system>.schemas` with `#/$defs/` and zero remote `$id` fields.
- **Hybrid-determinism composition:** combine deterministic leaf and assembly nodes with lock-verified synthesis nodes (`synth.lock.yaml`) so builds and checks remain reproducible and offline.

## Downstream consumption

Consume `citena` from Clojure projects via `deps.edn` using a pinned Git SHA for reproducible builds (`clj-nix`), or override with `:local/root` during multi-repo REPL sessions:

```clojure
;; Reproducible build (`clj-nix`)
io.github.nhooey/citena
{:git/url "https://github.com/nhooey/citena.git"
 :git/sha "<40-char-commit-sha>"}

;; Local multi-repo REPL override
:aliases {:local-citena {:override-deps {io.github.nhooey/citena {:local/root "../citena"}}}}
```

`citena` ships `resources/clj-kondo.exports/io.github.nhooey/citena/` so downstream Clojure consumers resolve `citena.result/let-ok` automatically via `clj-kondo` classpath config discovery without copying local hook files.
Data-only repositories consume the exported Draft 2020-12 schema bundle directly from the Nix flake output `packages.<system>.schemas`, or run the default native CLI from `packages.<system>.default` (`citena-graal`, or `citena-leyden` on `x86_64-darwin`).

### Nix flake inputs

Add `citena` to a downstream `flake.nix` using the public GitHub shorthand:

```nix
inputs.citena = {
  url = "github:nhooey/citena";
  inputs.nixpkgs.follows = "nixpkgs";
};
```

Pinning `inputs.nixpkgs.follows` deduplicates `nixpkgs` in downstream `flake.lock` files.
`citena`'s root `flake.nix` sets `clj-nix.inputs.devshell.follows = ""`, so downstream flakes do not inherit an extra `devshell` input from `clj-nix`.

## Development

```bash
nix develop
menu
nix fmt
nix flake check
```

## Layout

- `flake.nix` and `dev/`: consumer flake (`packages.<system>.default` → `citena-graal`/`citena-leyden`, `citena-jvm`, `citena-leyden`, `citena-custom-jdk`, Nix-generated `packages.<system>.schemas`) and development partition adopting `nix-dev-modules` (`devshells.default`, `devshells.analysis`, `treefmt`, `checks`).
- `src/citena/`: `57` Clojure namespaces spanning pure core modules (`api`, `anchor`, `compose`, `dag`, `defaults`, `drift`, `emit/*`, `frontend`, `frontends/*`, `graph/*`, `hash`, `html`, `ir`, `json_parser`, `ledger`, `markdown/*`, `parser`, `path`, `pin`, `policy`, `privacy`, `provider`, `rationale`, `recovery`, `result`, `routes`, `schema/*`, `snapshot`, `source_cache`, `synth`, `utf8`, `watch`, `yaml`) and thin shells (`cli/*`, `shell/*`).
- `resources/citena/`: shipped defaults (`defaults.yaml`), declarative provider descriptors (`providers.yaml`), layered route defaults (`routes.yaml`), `VERSION`, and `resources/clj-kondo.exports/io.github.nhooey/citena/` hook exports.
- `spec/`: normative specification (`spec/SPEC.md`) and live cross-language conformance fixtures (`spec/fixtures/`).
- `tools/`: standalone contributor scripts, Rust `pulldown-cmark` parity and NDJSON worker crate (`tools/pulldown-cmark-parity/`), on-demand schema export (`tools/export-schemas`), and check runners.
