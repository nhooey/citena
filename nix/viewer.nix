{
  pkgs,
  lib,
  clj-nix,
  toolchain,
  version,
}:
let
  cljPkgs = pkgs.extend clj-nix.overlays.default;

  uiDepsCache = cljPkgs.mk-deps-cache {
    clojure = toolchain.pinnedClojure;
    jdk = toolchain.pinnedJdk;
    lockfile = ../ui/deps-lock.json;
  };

  uiNodeModules = pkgs.importNpmLock.buildNodeModules {
    npmRoot = ../ui;
    nodejs = toolchain.pinnedNodejs;
  };

  viewerSrc = lib.fileset.toSource {
    root = ../ui;
    fileset = lib.fileset.unions [
      ../ui/deps.edn
      ../ui/deps-lock.json
      ../ui/package.json
      ../ui/package-lock.json
      ../ui/shadow-cljs.edn
      ../ui/src
      ../ui/styles
    ];
  };

  viewerTestSrc = lib.fileset.toSource {
    root = ../ui;
    fileset = lib.fileset.unions [
      ../ui/deps.edn
      ../ui/deps-lock.json
      ../ui/package.json
      ../ui/package-lock.json
      ../ui/shadow-cljs.edn
      ../ui/src
      ../ui/styles
      ../ui/test
    ];
  };

  citena-viewer-assets = pkgs.runCommand "citena-viewer-assets-${version}" {
    inherit uiDepsCache uiNodeModules;
    src = viewerSrc;
    nativeBuildInputs = [
      toolchain.pinnedClojure
      toolchain.pinnedJdk
      toolchain.pinnedNodejs
      toolchain.pinnedTailwind
    ];
  } (builtins.readFile ../tools/build-viewer-assets);

  stageViewerAssets =
    {
      name,
      baseSrc,
      viewerAssets ? citena-viewer-assets,
    }:
    pkgs.runCommand name {
      inherit baseSrc viewerAssets;
    } (builtins.readFile ../tools/stage-viewer-assets);
in
{
  inherit
    citena-viewer-assets
    stageViewerAssets
    uiDepsCache
    uiNodeModules
    viewerSrc
    viewerTestSrc
    ;
}
