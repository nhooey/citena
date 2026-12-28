# citena

Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition.

`citena` blends `cite` and `catena` (Latin for chain).
Phase 1 ships the pure Clojure (JVM) core engine with language-agnostic YAML 1.2 manifests, offline Draft 2020-12 JSON Schemas, and planned conformance fixtures feeding downstream clients such as `agent-skills-citena` and `agent-harness-specs`:

- **Nested-envelope anchoring:** pin external excerpts with `file_sha256`, logical AST container addresses (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`, or Phase 2 `code_form`), or whole-file border spans rather than brittle line numbers.
- **4-state drift detection:** distinguish fresh references, ambient upstream updates, context drift, and quote drift or removal.
- **Ancestry and rationale graphs:** separate canonical works from witnesses, preserve dispositions (`included`, `omitted`, `rejected`, `superseded`), redact private `local_file` paths and copyrighted excerpts universally, and split maintainer rationale from emitted output.
- **Authoritative offline JSON Schemas:** define strict closed Malli schemas in `src/citena/schema.clj` and publish 14 validated Draft 2020-12 JSON Schemas (`citations.schema.json`, `config.schema.json`, `defs.schema.json`, `drift-report.schema.json`, `ir.schema.json`, `ledger.schema.json`, `policy.schema.json`, `provenance.schema.json`, `routes.schema.json`, `snapshot-check.schema.json`, `sources.schema.json`, `synth-lock.schema.json`, `verify-report.schema.json`, `watch.schema.json`) as `packages.<system>.schemas` with `#/$defs/` and zero remote `$id` fields.
- **Hybrid-determinism composition:** combine deterministic leaf and assembly nodes with lock-verified synthesis nodes so builds and checks remain reproducible and offline.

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

Data-only repositories consume the exported Draft 2020-12 schema bundle directly from the Nix flake output `packages.<system>.schemas`, or run the CLI from `packages.<system>.citena`.

### Nix flake inputs

Add `citena` to a downstream `flake.nix` using either the public GitHub shorthand or SSH transport:

```nix
# Public GitHub flake input
inputs.citena = {
  url = "github:nhooey/citena";
  inputs.nixpkgs.follows = "nixpkgs";
};

# SSH flake input
inputs.citena = {
  url = "git+ssh://git@github.com/nhooey/citena";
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

- `flake.nix` and `dev/`: consumer flake (`packages.<system>.citena`, Nix-generated `packages.<system>.schemas`) and development partition (`devshells.default`, `treefmt`, `checks`).
- `src/citena/`: core pure namespaces (`result`, `yaml`, `defaults`, `privacy`, `schema`), with `src/citena/schema.clj` as the sole checked-in source of truth for Draft 2020-12 JSON Schemas.
- `resources/citena/defaults.yaml`: single shipped defaults file merged recursively for maps while replacing vectors whole.
- `tools/`: standalone REPL, test, lockfile, on-demand local schema export (`tools/export-schemas`), and check scripts.
