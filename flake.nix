{
  description = "Skill-agnostic Clojure core library and CLI for nested-envelope citation anchoring, 4-state drift detection, ancestry graphs, and hybrid-determinism document composition";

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
    };
  };

  outputs =
    {
      self,
      nixpkgs,
      flake-parts,
      systems,
      clj-nix,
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

          citenaSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./deps.edn
              ./deps-lock.json
              ./resources
              ./src
            ];
          };

          citena-jvm = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              {
                jdk = toolchain.pinnedJdk;
                projectSrc = citenaSrc;
                name = "io.github.nhooey/citena";
                version = "0.1.0";
                main-ns = "citena.cli";
                customJdk.enable = false;
                nativeImage.enable = false;
              }
            ];
          };

          schemasSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.fileFilter (file: file.hasExt "json") ./schemas;
          };
        in
        {
          packages = {
            inherit citena-jvm;
            citena = citena-jvm;
            default = citena-jvm;
            schemas = pkgs.runCommand "citena-schemas" { src = schemasSrc; } ''
              mkdir -p "$out"
              cp "$src"/schemas/*.schema.json "$out/"
            '';
          };
        };
    };
}
