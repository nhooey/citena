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
      inherit (toolchain)
        pinnedClojure
        pinnedJdk
        pinnedNodejs
        pinnedTailwind
        ;
      cljPkgs = pkgs.extend inputs.clj-nix.overlays.default;
      citenaVersion = lib.strings.trim (builtins.readFile ../resources/citena/VERSION);
      sentencePerLine = inputs.document-skills.packages.${system}.markdown-sentence-per-line;

      viewer = import ../nix/viewer.nix {
        inherit
          pkgs
          lib
          toolchain
          ;
        clj-nix = inputs.clj-nix;
        version = citenaVersion;
      };

      depsCache = cljPkgs.mk-deps-cache {
        clojure = pinnedClojure;
        jdk = pinnedJdk;
        lockfile = ../deps-lock.json;
      };

      cljBaseSrc = lib.fileset.toSource {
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

      cljSrc = viewer.stageViewerAssets {
        name = "citena-clj-src-${citenaVersion}";
        baseSrc = cljBaseSrc;
        viewerAssets = self.packages.${system}.citena-viewer-assets;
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
        }:
        pkgs.runCommand "citena-conformance-${name}" {
          inherit depsCache;
          citenaBin = "${pkg}/bin/citena";
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-conformance-cli);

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
            citena-jvm = {
              attr = "citena-jvm";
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
          markdownSentencePerLinePkg = sentencePerLine;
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

        conformance-jvm = mkConformanceCheck {
          name = "jvm";
          pkg = self.packages.${system}.citena-jvm;
        };

        harness-specs = pkgs.runCommand "citena-harness-specs-check" {
          agentHarnessSpecsRev = inputs.agent-harness-specs.rev;
          projectJq = ../tools/project-harness-specs.jq;
          registryJson = inputs.agent-harness-specs.lib.registryJsonPath;
          shippedHarnessSpecs = ../resources/citena/harness-specs.json;
          nativeBuildInputs = [
            pkgs.diffutils
            pkgs.jq
          ];
        } (builtins.readFile ../tools/check-harness-specs);

        normalizer-conformance = pkgs.runCommand "citena-normalizer-conformance" {
          inherit depsCache;
          CITENA_NORMALIZER_RS_TRAFILATURA = "${
            self.packages.${system}.citena-normalizer-rs-trafilatura
          }/bin/citena-normalizer-rs-trafilatura";
          schemasPackage = self.packages.${system}.schemas;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.check-jsonschema
          ];
        } (builtins.readFile ../tools/check-normalizer-conformance);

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
          citenaBin = "${self.packages.${system}.citena}/bin/citena";
          schemasPackage = self.packages.${system}.schemas;
          src = cljSrc;
          nativeBuildInputs = [
            pkgs.check-jsonschema
            pkgs.diffutils
            pkgs.jq
          ];
        } (builtins.readFile ../tools/check-schemas);

        tests = pkgs.runCommand "citena-tests" {
          inherit depsCache;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.babashka
            pkgs.git
          ];
        } (builtins.readFile ../tools/check-tests);

        viewer-resources = pkgs.runCommand "citena-viewer-resources" {
          citenaJvmLib = self.packages.${system}.citena-jvm.lib;
          citenaGraalBin = lib.optionalString supportsGraal "${
            self.packages.${system}.citena-graal
          }/bin/citena";
          nativeBuildInputs = [ pinnedJdk ];
        } (builtins.readFile ../tools/check-viewer-resources);

        viewer-tests = pkgs.runCommand "citena-viewer-tests" {
          inherit (viewer) uiDepsCache uiNodeModules;
          src = viewer.viewerTestSrc;
          viewerFixture = ../spec/fixtures/viewer/view-model.valid.json;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pinnedNodejs
          ];
        } (builtins.readFile ../tools/check-viewer-tests);

        web-normalizer-benchmark = pkgs.runCommand "citena-web-normalizer-benchmark" {
          inherit depsCache;
          citenaBin = "${self.packages.${system}.citena}/bin/citena";
          CITENA_NORMALIZER_RS_TRAFILATURA = "${
            self.packages.${system}.citena-normalizer-rs-trafilatura
          }/bin/citena-normalizer-rs-trafilatura";
          schemasPackage = self.packages.${system}.schemas;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
            pkgs.check-jsonschema
            pkgs.clj-kondo
          ];
        } (builtins.readFile ../tools/check-web-normalizer-benchmark);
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

        packages = [
          cljPkgs.deps-lock
          config.treefmt.build.wrapper
          inputs.declarative-plans.packages.${system}.plans
          pinnedNodejs
          pinnedTailwind
          pkgs.babashka
          pkgs.check-jsonschema
          pkgs.cljfmt
          pkgs.git
          pkgs.jq
        ];

        env = [
          {
            name = "CITENA_NORMALIZER_RS_TRAFILATURA";
            value = "${
              self.packages.${system}.citena-normalizer-rs-trafilatura
            }/bin/citena-normalizer-rs-trafilatura";
          }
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
            command = "nix flake update && nix flake update --flake ./dev";
            help = "Update root and dev flake.lock inputs";
            name = "update-flake";
          }
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/update-ui-deps" "$@"'';
            help = "Regenerate ui/deps-lock.json and ui/package-lock.json";
            name = "update-ui-deps";
          }
        ];
      };

      treefmt = {
        programs.cljfmt.enable = true;
        settings.global.excludes = [ "spec/fixtures/**" ];
      };
    };
}
