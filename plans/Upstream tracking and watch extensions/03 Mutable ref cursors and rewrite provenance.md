---
state: implemented
needs:
  - global-identity-and-provider-plugin-seams
touches:
  - src/citena/schema/definitions.clj
  - src/citena/snapshot.clj
  - src/citena/cli/format.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/
observed-commit: ff009e1
---

# Mutable ref cursors and rewrite provenance

## Observed state

`VcsFileWitness` has no optional `track_ref` cursor for mutable branches or bookmarks, and `citena.snapshot` refresh reports do not surface VCS-neutral `fast_forward` vs. `non_fast_forward` rewrite classification when an upstream branch is rebased or force-pushed.

## Desired state

- `VcsFileWitness` supports an optional `track_ref` field (for example `refs/heads/main`, `refs/tags/v*`, or a Jujutsu/Mercurial bookmark) strictly as an impure refresh cursor while keeping `(rev, path)` as the immutable global citation identity and storing zero local checkout, mirror, or ephemeral rewrite fields on the witness.
- `citena.snapshot` refresh reports and `citena.cli.format` surface optional `:citena/AncestryStatus` (`fast_forward` | `non_fast_forward` | `unrelated` | `unknown`) and `previous_rev` / `observed_rev` when comparing `(old_rev, new_rev)` during `snapshot refresh`, while offline `citena.drift` and `citena.verify` remain 100% pure with zero subprocess calls.
- `stores.<vcs>` supports read-only directory roots of bare repositories (matching `git-worktree-manager`'s bare-archive backup layout) alongside individual mirrors, local checkouts, forks, remotes, and Software Heritage SWHID locators.

### Check

- `checks.<system>.schemas` validates positive and negative YAML 1.2 fixtures for `VcsFileWitness.track_ref`, `stores.<vcs>` entries (including bare-archive directory roots), and `ancestry_status` in refresh reports.
- Offline snapshot-check and formatting tests verify `fast_forward` and `non_fast_forward` transitions render deterministically in JSON, YAML, and human output with zero subprocess calls.

## Transition

1. Add optional `track_ref` to `VcsFileWitness` and `:citena/AncestryStatus` to `src/citena/schema/definitions.clj`.
2. Surface `ancestry_status`, `previous_rev`, and `observed_rev` cleanly in `citena.snapshot` refresh reports and `citena.cli.format` without mutating committed witnesses.
3. Add schema, snapshot, and formatting tests and document bare-archive / `git-worktree-manager` store integration in `spec/SPEC.md`.
