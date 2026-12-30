{
  description = "Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, epistemic provenance graphs, and deterministic document composition";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    flake-parts = {
      url = "github:hercules-ci/flake-parts";
      inputs.nixpkgs-lib.follows = "nixpkgs";
    };

    systems.url = "github:nix-systems/default";

    clj-nix = {
      url = "github:jlesquembre/clj-nix";
      inputs.nixpkgs.follows = "nixpkgs";
      inputs.devshell.follows = "";
    };
  };

  outputs =
    {
      flake-parts,
      systems,
      clj-nix,
      ...
    }@inputs:
    flake-parts.lib.mkFlake { inherit inputs; } {
      systems = import systems;

      imports = [
        flake-parts.flakeModules.partitions
      ];

      partitionedAttrs = {
        checks = "dev";
        devShells = "dev";
        formatter = "dev";
      };

      partitions.dev = {
        extraInputsFlake = ./dev;
        module = {
          imports = [ ./dev/flake-module.nix ];
        };
      };

      perSystem =
        {
          pkgs,
          lib,
          ...
        }:
        let
          toolchain = import ./nix/toolchain.nix { inherit pkgs; };
          citenaVersion = lib.strings.trim (builtins.readFile ./resources/citena/VERSION);

          citenaSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./deps-lock.json
              ./resources/META-INF
              ./resources/citena
              ./src
            ];
          };

          baseCljModule = {
            jdk = toolchain.pinnedJdk;
            projectSrc = citenaSrc;
            name = "io.github.nhooey/citena";
            version = citenaVersion;
            main-ns = "citena.cli";
          };

          citena-jvm = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage.enable = false;
                }
              )
            ];
          };

          citena-jvm-tiered1 = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  java-opts = [ "-XX:TieredStopAtLevel=1" ];
                  customJdk.enable = false;
                  nativeImage.enable = false;
                }
              )
            ];
          };

          citena-custom-jdk = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = true;
                  nativeImage.enable = false;
                }
              )
            ];
          };

          leydenTrainingFixture = lib.fileset.toSource {
            root = ./spec/fixtures/drift/01-fresh;
            fileset = ./spec/fixtures/drift/01-fresh;
          };

          citena-leyden-jar = pkgs.runCommand "citena-leyden-jar-${citenaVersion}" {
            citenaJvm = citena-jvm;
          } (builtins.readFile ./tools/stage-leyden-jar);

          citena-leyden = pkgs.runCommand "citena-leyden-${citenaVersion}" {
            citenaLeydenJar = citena-leyden-jar;
            pinnedJdk = toolchain.pinnedJdk;
            runtimeShell = pkgs.runtimeShell;
            trainingFixture = leydenTrainingFixture;
            trainingSourceSpec = "policy=${leydenTrainingFixture}/sources";
            meta.mainProgram = "citena";
          } (builtins.readFile ./tools/build-leyden);

          supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

          citena-graal = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage = {
                    enable = true;
                    extraNativeImageBuildArgs = [
                      "--initialize-at-build-time"
                      "-H:+ReportExceptionStackTraces"
                    ];
                  };
                }
              )
            ];
          };

          captureAdaptersSrc = lib.fileset.toSource {
            root = ./tools/capture;
            fileset = ./tools/capture;
          };

          citena-capture-adapters = pkgs.runCommand "citena-capture-adapters-${citenaVersion}" {
            src = captureAdaptersSrc;
            nativeBuildInputs = [ pkgs.makeWrapper ];
            babashka = pkgs.babashka;
            git = pkgs.git;
            gh = pkgs.gh;
          } (builtins.readFile ./tools/build-capture-adapters);

          defaultCitena = if supportsGraal then citena-graal else citena-leyden;
        in
        {
          packages = {
            inherit
              citena-capture-adapters
              citena-custom-jdk
              citena-jvm
              citena-jvm-tiered1
              citena-leyden
              ;
            citena = defaultCitena;
            default = defaultCitena;
            schemas = pkgs.runCommand "citena-schemas" { } ''
              export HOME="$TMPDIR"
              "${citena-jvm}/bin/citena" schema export --out "$out"
            '';
          }
          // lib.optionalAttrs supportsGraal {
            inherit citena-graal;
          };
        };
    };
}
