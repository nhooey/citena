{
  inputs,
  self,
  ...
}:
{
  imports = [
    inputs.devshell.flakeModule
    inputs.nix-dev-modules.flakeModules.default
    inputs.treefmt-nix.flakeModule
  ];

  perSystem =
    {
      config,
      lib,
      pkgs,
      system,
      ...
    }:
    let
      toolchain = import ../nix/toolchain.nix { inherit pkgs; };
      inherit (toolchain) pinnedJdk pinnedClojure;
      cljPkgs = pkgs.extend inputs.clj-nix.overlays.default;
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
        fileset = ../tools/pulldown-cmark-parity;
      };

      supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

      mkConformanceCheck =
        {
          name,
          pkg,
          verifyLeydenAot ? false,
        }:
        pkgs.runCommand "citena-conformance-${name}" (
          {
            inherit depsCache;
            citenaBin = "${pkg}/bin/citena";
            src = cljSrc;
            nativeBuildInputs = [
              pinnedClojure
              pinnedJdk
            ];
          }
          // lib.optionalAttrs verifyLeydenAot {
            verifyLeydenAot = "1";
          }
        ) (builtins.readFile ../tools/check-conformance-cli);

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
      clojureRepl = {
        enable = true;
        aliases = "-M:test:dev";
        clojurePackage = pinnedClojure;
        junit = {
          enable = true;
          projectName = "citena";
        };
      };

      nixPerf = {
        enable = true;
        projectName = "citena";
        devShell.name = "default";

        bench.variants = {
          enable = true;
          packages = {
            citena-custom-jdk = {
              attr = "citena-custom-jdk";
              bin = "citena";
            };
            citena-jvm = {
              attr = "citena-jvm";
              bin = "citena";
            };
            citena-jvm-tiered1 = {
              attr = "citena-jvm-tiered1";
              bin = "citena";
            };
            citena-leyden = {
              attr = "citena-leyden";
              bin = "citena";
            };
          }
          // lib.optionalAttrs supportsGraal {
            citena-graal = {
              attr = "citena-graal";
              bin = "citena";
            };
          };
          extraRunners.clojure-m.command = [
            "clojure"
            "-M"
            "-m"
            "citena.cli"
          ];
          workloads = {
            build.args = [
              "build"
              "--project"
              "spec/fixtures/compose/01-hybrid-b-and-rebase"
              "--out"
              "{outDir}"
            ];
            help.args = [ "--help" ];
            verify.args = [
              "verify"
              "--project"
              "spec/fixtures/drift/01-fresh"
              "--source"
              "policy=spec/fixtures/drift/01-fresh/sources"
              "--format"
              "json"
            ];
          };
        };

        gitPerf = {
          enable = true;
          junit.command = "tests-junit";
        };
      };

      nixDevModules = {
        analysisShell = {
          enable = true;
          name = "citena-analysis";
          languages = [
            "clojure"
            "rust"
          ];
        };
        devFlakeInputShadowing.enable = true;
        flakeLockHygiene.enable = true;
        plansCheck = {
          enable = true;
          root = ../.;
          plansPackage = inputs.declarative-plans.packages.${system}.plans;
        };
        treefmtPresets = {
          enable = true;
          rust = true;
          yaml = true;
          markdownSentencePerLinePkg = sentencePerLineCheck;
        };
      };

      checks = {
        capture-adapters = pkgs.runCommand "citena-capture-adapters-check" {
          captureAdapters = self.packages.${system}.citena-capture-adapters;
          nativeBuildInputs = [
            pkgs.git
            pkgs.jq
          ];
        } (builtins.readFile ../tools/check-capture-adapters);

        clj-kondo = pkgs.runCommand "citena-clj-kondo" {
          src = cljSrc;
          nativeBuildInputs = [ pkgs.clj-kondo ];
        } (builtins.readFile ../tools/check-clj-kondo);

        conformance-custom-jdk = mkConformanceCheck {
          name = "custom-jdk";
          pkg = self.packages.${system}.citena-custom-jdk;
        };

        conformance-jvm = mkConformanceCheck {
          name = "jvm";
          pkg = self.packages.${system}.citena-jvm;
        };

        conformance-jvm-tiered1 = mkConformanceCheck {
          name = "jvm-tiered1";
          pkg = self.packages.${system}.citena-jvm-tiered1;
        };

        conformance-leyden = mkConformanceCheck {
          name = "leyden";
          pkg = self.packages.${system}.citena-leyden;
          verifyLeydenAot = true;
        };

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
          CITENA_RUST_PARSER_WORKER = "${pulldownCmarkParity}/bin/verify-pulldown-cmark-parity";
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.babashka
            pkgs.git
            pulldownCmarkParity
          ];
        } (builtins.readFile ../tools/check-tests);
      }
      // lib.optionalAttrs supportsGraal {
        conformance-graal = mkConformanceCheck {
          name = "graal";
          pkg = self.packages.${system}.citena-graal;
        };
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

        env = [
          {
            name = "CITENA_RUST_PARSER_WORKER";
            value = "${pulldownCmarkParity}/bin/verify-pulldown-cmark-parity";
          }
        ];

        packages = [
          cljPkgs.deps-lock
          config.treefmt.build.wrapper
          inputs.declarative-plans.packages.${system}.plans
          pkgs.babashka
          pkgs.check-jsonschema
          pkgs.cljfmt
          pkgs.git
          pkgs.jq
        ];

        commands = [
          # build
          {
            category = "build";
            command = ''exec "$PRJ_ROOT/tools/build-all.clj" "$@"'';
            help = "Build all host-supported citena runtime variants";
            name = "build-all";
          }
          {
            category = "build";
            command = ''nix build .#citena-custom-jdk "$@"'';
            help = "Build the jlink custom-JDK citena package";
            name = "build-custom-jdk";
          }
          {
            category = "build";
            command = ''nix build .#citena-graal "$@"'';
            help = "Build the GraalVM native-image citena package";
            name = "build-graal";
          }
          {
            category = "build";
            command = ''nix build .#citena-jvm "$@"'';
            help = "Build the base AOT uberjar citena package";
            name = "build-jvm";
          }
          {
            category = "build";
            command = ''nix build .#citena-leyden "$@"'';
            help = "Build the JDK 25 Project Leyden AOT cache citena package";
            name = "build-leyden";
          }
          {
            category = "build";
            command = ''nix build .#citena-jvm-tiered1 "$@"'';
            help = "Build the TieredStopAtLevel=1 citena package";
            name = "build-tiered1";
          }
          {
            category = "build";
            command = ''exec "$PRJ_ROOT/tools/gen-graal-config.clj" "$@"'';
            help = "Generate GraalVM native-image metadata via the tracing agent";
            name = "gen-graal-config";
          }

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
        ];
      };

      treefmt = {
        programs.cljfmt.enable = true;
        settings.global.excludes = [ "spec/fixtures/**" ];
      };
    };
}
