---
state: implemented
touches:
  - flake.nix
  - flake.lock
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
  - deps.edn
  - deps-lock.json
  - tests.edn
  - .cljfmt.edn
  - .clj-kondo/config.edn
  - .gitignore
  - .agents/skills.yaml
  - AGENTS.md
  - README.md
  - resources/citena/defaults.yaml
observed-commit: efd7034
---

# Clojure and Nix bootstrap

## Observed state

`flake.nix` uses `flake-parts` `partitions.dev` pointing at `dev/` (`dev/flake.nix`, `dev/flake.lock`, `dev/flake-module.nix`), where `dev/flake-module.nix` installs Rust toolchain packages (`cargo`, `clippy`, `rust-analyzer`, `rustc`, `rustfmt`) via `pkgs.mkShell` and configures `treefmt-nix` (`nixfmt`, `rustfmt`, `yamlfmt`).
`.agents/skills.yaml` lists 12 Rust-focused skills, and `README.md` and `AGENTS.md` describe a Rust library and CLI.
No `deps.edn`, `deps-lock.json`, `clj-nix` wiring, `numtide/devshell` commands, REPL tooling, Kaocha config, or `resources/citena/defaults.yaml` exists.

## Desired state

- `flake.nix` keeps the consumer-facing `flake-parts` `partitions.dev` split (root inputs: `nixpkgs`, `flake-parts`, `systems`, `clj-nix`) while `dev/flake.nix` and `dev/flake-module.nix` hold development-only inputs (`numtide/devshell`, `numtide/treefmt-nix`, `github:nhooey/document-skills` following `dev-nixpkgs`), `devshells.default`, `treefmt`, and `checks.<system>`.
- A single `pinnedJdk` constant (JDK 25) is threaded into `clojure.override { jdk = pinnedJdk; }`, `clj-nix` (`jdkRunner = pinnedJdk`), and a `devshell.startup.link-jdk` hook creating gitignored `$PRJ_ROOT/nix-jdk`.
- `deps.edn` (locked in `deps-lock.json`, documenting `:git/url` + `:git/sha` downstream consumption for `clj-nix` and `:local/root` alias override for simultaneous multi-repo REPL work) pins maintained upstream libraries:
  - **Runtime:** `org.commonmark/commonmark` (`>= 0.24.0`, plus GFM tables and strikethrough extensions), `org.snakeyaml/snakeyaml-engine`, `metosin/malli`, `cheshire/cheshire`, `io.github.erdtman/java-json-canonicalization`, `babashka/cli`, `io.github.java-diff-utils/java-diff-utils`, and `org.bitbucket.cowwoc/diff-match-patch`.
  - **Development and testing:** `:dev` (`nrepl/nrepl`, `cider/cider-nrepl`, `com.bhauman/rebel-readline`) and `:test` (`lambdaisland/kaocha`, `lambdaisland/kaocha-junit-xml`, `org.clojure/test.check`, `com.networknt/json-schema-validator`).
- `devshells.default` ships contributor tools (`clojure`, `babashka`, `clj-kondo`, `cljfmt`, `check-jsonschema`, `jq`, `git`) and exposes categorized commands (no builtin shadows):
  - **`repl` category:** `repl` (interactive `rebel-readline` + nREPL writing `.nrepl-port`) and `repl-nrepl` (headless `cider-nrepl` server for editor attachment).
  - **`dev` category:** `tests` (Kaocha with `:kaocha.plugin/profiling`), `tests-junit` (Kaocha writing JUnit XML to a per-run directory under `${XDG_CACHE_HOME:-$HOME/.cache}/citena/`), `lint` (`clj-kondo`), `update-deps` (regenerate `deps-lock.json`), and `update-flake` (`nix flake update`).
- `treefmt-nix` formats Nix (`programs.nixfmt`), Clojure (`programs.cljfmt`), YAML (`programs.yamlfmt`), and Markdown (`programs.rumdl-check` plus `treefmt.settings.formatter.markdown-sentence-per-line` from `document-skills`), wired into `checks.<system>` alongside `clj-kondo` and deterministic Kaocha tests.
- `resources/citena/defaults.yaml` defines the complete shipped defaults (anchor match mode, drift strictness, emitter filenames, synthesis lock path, privacy redaction default, and timeout/size caps) and `.gitignore` anchors `/result`, `/result-*`, `/nix-jdk`, `/target`, and `/.nrepl-port`.
- `.agents/skills.yaml` keeps `family: applications`, replaces the 12 Rust skills with `clojure-skills`, `malli`, `functional-programmer`, `data-hygiene`, and `spec-to-code-compliance`, and `README.md` and `AGENTS.md` reflect the Clojure Phase 1 core engine and language-agnostic conformance contract.

## Transition

- Update `flake.nix`, `dev/flake.nix`, and `dev/flake-module.nix` to preserve the `partitions.dev` split while adopting `clj-nix`, `numtide/devshell`, `document-skills`, `pinnedJdk`, `treefmt-nix` (`programs.rumdl-check` + `markdown-sentence-per-line`), deterministic `checks.<system>`, and the `repl` and `dev` devshell commands.
- Create `deps.edn`, `tests.edn`, `.cljfmt.edn`, `.clj-kondo/config.edn`, and `resources/citena/defaults.yaml`, then generate `deps-lock.json` via `clj-nix#deps-lock`.
- Update `.gitignore`, `AGENTS.md`, `README.md`, and `.agents/skills.yaml` and reconcile repo skills with `agent-skills-nix#reconcile`.
- Verify `nix flake check`, `nix develop -c menu`, and `nix-store --query --requisites` on the devshell derivation.
