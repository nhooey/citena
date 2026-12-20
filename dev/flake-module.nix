{
  inputs,
  self,
  ...
}:
{
  imports = [
    inputs.devshell.flakeModule
    inputs.treefmt-nix.flakeModule
  ];

  perSystem =
    {
      lib,
      pkgs,
      system,
      ...
    }:
    let
      toolchain = import ../nix/toolchain.nix { inherit pkgs; };
      inherit (toolchain) pinnedJdk pinnedClojure;
      cljPkgs = pkgs.extend inputs.clj-nix.overlays.default;
      cljSkill = import ./clj-skill.nix {
        inherit pkgs;
        src = inputs.clojure-skills-src;
      };
      sentencePerLine = inputs.document-skills.packages.${system}.markdown-sentence-per-line;
      sentencePerLineCheck = pkgs.writeShellApplication {
        name = "citena-markdown-sentence-per-line";
        runtimeInputs = [
          pkgs.babashka
          sentencePerLine
        ];
        text = ''exec bb ${../tools/markdown-sentence-per-line-check.clj} "$@"'';
      };

      depsCache = cljPkgs.mk-deps-cache {
        clojure = pinnedClojure;
        jdk = pinnedJdk;
        lockfile = ../deps-lock.json;
      };

      cljSrc = lib.fileset.toSource {
        root = ../.;
        fileset = lib.fileset.unions [
          ../deps.edn
          ../tests.edn
          ../.cljfmt.edn
          ../.clj-kondo
          ../resources
          ../spec
          ../src
          ../test
          ../tools
        ];
      };

      paritySrc = lib.fileset.toSource {
        root = ../.;
        fileset = lib.fileset.unions [
          ../tools/verify-pulldown-cmark-parity.rs
          ../tools/pulldown-cmark-parity
        ];
      };

      pulldownCmarkParity = pkgs.rustPlatform.buildRustPackage {
        pname = "verify-pulldown-cmark-parity";
        version = "0.1.0";
        src = paritySrc;
        cargoRoot = "tools/pulldown-cmark-parity";
        buildAndTestSubdir = "tools/pulldown-cmark-parity";
        cargoLock.lockFile = ../tools/pulldown-cmark-parity/Cargo.lock;
      };
    in
    {
      checks = {
        clj-kondo = pkgs.runCommand "citena-clj-kondo" {
          src = cljSrc;
          nativeBuildInputs = [ pkgs.clj-kondo ];
        } (builtins.readFile ../tools/check-clj-kondo);

        clj-skill = pkgs.runCommand "citena-clj-skill" {
          src = cljSrc;
          nativeBuildInputs = [
            cljSkill
            pkgs.gnugrep
            pkgs.ripgrep
          ];
        } (builtins.readFile ../tools/check-clj-skill);

        conformance-cli = pkgs.runCommand "citena-conformance-cli" {
          inherit depsCache;
          citenaBin = "${self.packages.${system}.citena}/bin/citena";
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-conformance-cli);

        pulldown-cmark-parity =
          pkgs.runCommand "citena-pulldown-cmark-parity"
            {
              fixtures = ../spec/fixtures;
              nativeBuildInputs = [ pulldownCmarkParity ];
            }
            ''
              verify-pulldown-cmark-parity --fixtures "$fixtures"
              touch "$out"
            '';

        schemas = pkgs.runCommand "citena-schemas-check" {
          inherit depsCache;
          schemasPackage = self.packages.${system}.schemas;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.check-jsonschema
            pkgs.diffutils
            pkgs.jq
          ];
        } (builtins.readFile ../tools/check-schemas);

        sentence-per-line-canary = pkgs.runCommand "citena-sentence-per-line-canary" {
          fixture = ../test/fixtures/markdown/gfm-alert-canary.md;
          nativeBuildInputs = [
            sentencePerLine
            pkgs.gnugrep
          ];
        } ''bash ${../tools/check-sentence-per-line-canary} "$fixture"'';

        tests = pkgs.runCommand "citena-tests" {
          inherit depsCache;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-tests);
      };

      devshells.default = {
        devshell = {
          name = "citena";
          motd = ''
            {bold}{14}Entering citena dev shell{reset}
            Run {bold}menu{reset} to list available commands.
          '';
          startup.link-jdk.text = ''
            ln -sfn ${pinnedJdk} "$PRJ_ROOT/nix-jdk"
          '';
        };

        packages = [
          pinnedClojure
          cljPkgs.deps-lock
          pkgs.babashka
          pkgs.check-jsonschema
          pkgs.clj-kondo
          pkgs.cljfmt
          pkgs.clojure-lsp
          pkgs.git
          pkgs.jq
          pkgs.ripgrep
        ];

        commands = [
          # dev
          {
            category = "dev";
            command = "clj-kondo --lint src test";
            help = "Lint Clojure source and test namespaces";
            name = "lint";
          }
          {
            category = "dev";
            command = "clojure -M:test";
            help = "Run Kaocha tests with profiling timings";
            name = "tests";
          }
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/tests-junit" "$@"'';
            help = "Run Kaocha tests and write JUnit XML under XDG_CACHE_HOME";
            name = "tests-junit";
          }
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/update-deps" "$@"'';
            help = "Regenerate deps-lock.json from deps.edn";
            name = "update-deps";
          }
          {
            category = "dev";
            command = "nix flake update";
            help = "Update root flake.lock inputs";
            name = "update-flake";
          }

          # repl
          {
            category = "repl";
            help = "Run Clojure structural, nREPL, cider-nrepl, and clojure-lsp commands";
            name = "clj-skill";
            package = cljSkill;
          }
          {
            category = "repl";
            command = ''exec "$PRJ_ROOT/tools/repl" "$@"'';
            help = "Start interactive rebel-readline REPL with test paths and nREPL (.nrepl-port)";
            name = "repl";
          }
          {
            category = "repl";
            command = ''exec clj-skill repl eval "$@"'';
            help = "Evaluate Clojure code in this worktree's running nREPL server";
            name = "repl-eval";
          }
          {
            category = "repl";
            command = ''exec "$PRJ_ROOT/tools/repl-nrepl" "$@"'';
            help = "Start headless test-ready cider-nrepl server on an ephemeral port (.nrepl-port)";
            name = "repl-nrepl";
          }
          {
            category = "repl";
            command = ''exec clj-skill cider test "$@"'';
            help = "Run loaded clojure.test namespaces or vars via cider-nrepl";
            name = "repl-test";
          }
        ];
      };

      treefmt = {
        projectRootFile = "flake.nix";
        programs = {
          cljfmt.enable = true;
          nixfmt.enable = true;
          rumdl-check.enable = true;
          yamlfmt.enable = true;
        };
        settings = {
          global.excludes = [ "spec/fixtures/**" ];
          formatter.markdown-sentence-per-line = {
            command = lib.getExe sentencePerLineCheck;
            includes = [ "*.md" ];
          };
        };
      };
    };
}
