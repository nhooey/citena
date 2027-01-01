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

          viewer = import ./nix/viewer.nix {
            inherit
              pkgs
              lib
              clj-nix
              toolchain
              ;
            version = citenaVersion;
          };

          inherit (viewer) citena-viewer-assets;

          citenaBaseSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./deps-lock.json
              ./resources/META-INF
              ./resources/citena
              ./src
            ];
          };

          citenaSrc = viewer.stageViewerAssets {
            name = "citena-src-${citenaVersion}";
            baseSrc = citenaBaseSrc;
          };

          baseCljModule = {
            jdk = toolchain.pinnedJdk;
            lockfile = ./deps-lock.json;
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
                      "--initialize-at-run-time=sun.net.httpserver,com.sun.net.httpserver"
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

          rsTrafilaturaSrc = lib.fileset.toSource {
            root = ./tools/normalizers/citena-normalizer-rs-trafilatura;
            fileset = ./tools/normalizers/citena-normalizer-rs-trafilatura;
          };

          citena-normalizer-rs-trafilatura = pkgs.rustPlatform.buildRustPackage {
            pname = "citena-normalizer-rs-trafilatura";
            version = citenaVersion;
            src = rsTrafilaturaSrc;
            cargoLock.lockFile = ./tools/normalizers/citena-normalizer-rs-trafilatura/Cargo.lock;
          };

          defaultCitena = if supportsGraal then citena-graal else citena-jvm;
        in
        {
          packages = {
            inherit
              citena-capture-adapters
              citena-jvm
              citena-normalizer-rs-trafilatura
              citena-viewer-assets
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
