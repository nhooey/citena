{ pkgs }:
rec {
  pinnedJdk = pkgs.jdk25;
  pinnedClojure = pkgs.clojure.override { jdk = pinnedJdk; };
  pinnedNodejs = pkgs.nodejs_24;
  pinnedTailwind = pkgs.tailwindcss_4;
}
