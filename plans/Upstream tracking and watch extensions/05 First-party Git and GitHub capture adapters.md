---
state: implemented
needs:
  - pluggable-offline-watch-kinds-and-conditional-capture
touches:
  - tools/capture/
  - flake.nix
  - dev/flake-module.nix
  - spec/SPEC.md
  - test/citena/capture_cmd_test.clj
observed-commit: ff009e1
---

# First-party Git and GitHub capture adapters

## Observed state

`citena` ships the `citena.shell.capture-cmd` wire protocol and `citena snapshot fetch`/`refresh` subcommands, but ships zero first-party capture adapters, forcing every downstream tracking repository to hand-roll `git` and `gh` wrapper scripts for `vcs_file`, `discussion`, `change_request`, and `vcs_refs`.

## Desired state

- `tools/capture/` provides opt-in, Babashka-implemented reference capture adapters speaking the `citena.shell.capture-cmd` stdin/stdout JSON wire protocol for:
  - Git (`git_file` / `vcs_file` with `vcs: git`, and `vcs_refs`): backed by native `git`, resolving global `<rev>` across the precedence-ordered `stores.git` search path (local mirrors, local checkouts, `git-worktree-manager` bare-archive directories, forks, witness `repo`/`remotes` hints, and optional Software Heritage fallback) via `git cat-file -e <rev>^{commit}`, computing `git merge-base --is-ancestor` ancestry classification (`fast_forward` vs. `non_fast_forward`) on refresh, and privately retaining overwritten commits under `refs/archive/<source>/<timestamp>` inside any configured writable mirror store without writing local paths into manifests.
  - GitHub (`github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment`, `github_actions`, and `github_releases`): backed by native `gh api --include` with `If-None-Match` (`ETag`) conditional requests returning `{not_modified: true}` on HTTP `304`, and normalizing issue/PR + comments into the canonical noise-filtered thread snapshot.
- `flake.nix` exposes `packages.<system>.citena-capture-adapters` (wrapping the adapters with pinned `babashka`, `git`, and `gh` in their `PATH`) without adding `git`, `gh`, or `babashka` to `packages.<system>.citena-graal`'s runtime closure.
- `spec/SPEC.md` documents allowlisting the adapters, provisioning `stores.*` via `--store` / `--git-store` or `$XDG_CONFIG_HOME/citena/config.yaml`, and a complete "Adding a new forge or VCS without editing `citena`" recipe (demonstrating GitLab + Jujutsu via `routes:`, `providers:`, `stores:`, and `--capture-cmd`).

### Check

- Offline integration tests in `test/citena/capture_cmd_test.clj` exercise the Git adapter against temporary local bare Git repos (including fallback resolution of a commit deleted from the primary remote via a secondary local store, and a real force-push reporting `non_fast_forward` + preserving `refs/archive/...` privately in a writable mirror) and exercise the GitHub adapter against a deterministic mock `gh` shim (including `304 Not Modified`).
- `nix path-info -S` verifies `packages.<system>.citena-graal` does not depend on `citena-capture-adapters`, `git`, `gh`, or `babashka`.
- `nix flake check` passes all checks.

## Transition

1. Implement standalone Babashka reference adapters under `tools/capture/` for Git (`git_file`, `vcs_refs` with precedence-ordered `stores.git` resolution and private writable-mirror retention) and GitHub (`github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment`, `github_actions`, `github_releases` with `ETag` / `304`).
2. Package `packages.<system>.citena-capture-adapters` in `flake.nix` with pinned `babashka`, `git`, and `gh` isolated from `citena-graal`.
3. Add offline local-git (including force-push + fallback-store lookup) and mock-`gh` integration tests in `test/citena/capture_cmd_test.clj`, and document adapter setup plus the zero-core-edit GitLab/Jujutsu extension guide in `spec/SPEC.md`.
