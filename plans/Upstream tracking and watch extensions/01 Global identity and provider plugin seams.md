---
state: implemented
touches:
  - resources/citena/defaults.yaml
  - resources/citena/providers.yaml
  - resources/citena/routes.yaml
  - src/citena/schema/primitives.clj
  - src/citena/schema/definitions.clj
  - src/citena/schema/invariants.clj
  - src/citena/defaults.clj
  - src/citena/provider.clj
  - src/citena/drift.clj
  - src/citena/privacy.clj
  - src/citena/graph.clj
  - src/citena/shell/capture_cmd.clj
  - src/citena/shell/proc.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/
observed-commit: ff009e1
---

# Global identity and provider plugin seams

## Observed state

`:citena/Witness` is a closed Git/GitHub-coupled 10-kind union (`git_file` with hex-only `GitRev` and mandatory `repo`, `github_issue`, `github_pr`, `github_pr_comment`), rotating HTTP transport cache fields (`etag`, `last_modified`, `api_url`, `retrieved_at`) sit on committed witnesses, four modules (`citena.drift`, `citena.privacy`, `citena.graph`, `citena.shell.capture-cmd`) duplicate hardcoded witness-kind sets and `https://github.com/...` URL builders, and no layered `stores` locator config or ephemeral fetch cache exists.

## Desired state

- `:citena/Witness` defines domain-shaped core kinds (`vcs_file`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, and open `external` with `{provider, id, fields, locators}`), alongside `citena.schema.definitions/build-witness-schemas` (mirroring `build-ir-node-schemas`) for strict programmatic extension.
- `:citena/VcsRev` replaces hex-locked `:citena/GitRev` across `vcs_file`, `change_request`, `ci_run`, `code_ref`, and `attestation` so Git SHAs, Jujutsu `k-z` change IDs, Mercurial hashes, Pijul base32 states, and SVN numbers validate natively while adapters enforce VCS-specific rules.
- `VcsFileWitness` requires only `(rev, path)` (optional `vcs`, `repo`, `remotes`, `blob_sha`, `locators`), remote witnesses keep `repo`/`url` optional alongside `locators[]`, and rotating transport cache fields (`etag`, `last_modified`, `api_url`, `retrieved_at`) are removed from committed witnesses in favor of ephemeral `$XDG_CACHE_HOME/citena/fetch-cache.yaml` (keeping optional `accessed_at` only for scholarly dates).
- `:citena/ProviderDescriptor` in `resources/citena/providers.yaml` declares capability traits (`snapshot_backed`, `code_ref_target`, `conditional_http`) and optional `fetch_url_template`, eliminating hardcoded witness-kind sets in `citena.drift`, `citena.privacy`, `citena.graph`, and `citena.shell.capture-cmd` as well as hardcoded `https://github.com/...` URL construction.
- `resources/citena/defaults.yaml`, `citena.defaults`, and `:citena/Config` define open layered `stores:` resolution (typed conventions for `git`, `web`, and `identifiers`, plus arbitrary per-VCS/forge namespaces like `jj` or `gitlab`) merged across `--store <ns>=<spec>` (`--git-store` shorthand) → `$XDG_CONFIG_HOME/citena/config.yaml` → `citena.yaml` → witness hints.

### Check

- `checks.<system>.schemas` validates positive and negative YAML 1.2 fixtures for all domain witness kinds (including repo-optional `vcs_file` with non-hex `jj`/SVN revisions, `external`, and `build-witness-schemas`), `config.schema.json` open `stores:`, provider capability traits, and rejection of legacy `etag`/`last_modified`/`retrieved_at` witness fields.
- Unit tests verify a custom forge/VCS provider declared solely in YAML (`gitlab_mr`, `jj_file`) flows cleanly through `citena.provider`, `citena.graph` (`code_ref_target`), `citena.drift`, `citena.privacy`, and `citena.shell.capture-cmd` with zero Clojure edits.
- Unit tests verify layered `stores` precedence (`CLI > user > project > witness hints`), `$XDG_CACHE_HOME/citena/fetch-cache.yaml` read/write round-tripping, and zero cache-directory reads during offline `citena.api/verify`.

## Transition

1. Refactor `src/citena/schema/primitives.clj` and `src/citena/schema/definitions.clj` to replace `GitRev` with `VcsRev`, migrate `:citena/Witness` to domain-shaped kinds (`vcs_file`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, `external`), add `build-witness-schemas`, and remove `etag`, `last_modified`, `api_url`, and `retrieved_at` from committed witnesses.
2. Add capability traits (`snapshot_backed`, `code_ref_target`, `conditional_http`, `fetch_url_template`) to `:citena/ProviderDescriptor` and `resources/citena/providers.yaml`, and replace the parallel hardcoded witness-kind sets and GitHub URL builders in `citena.drift`, `citena.privacy`, `citena.graph`, and `citena.shell.capture-cmd`.
3. Add open layered `stores:` configuration to `resources/citena/defaults.yaml`, `citena.defaults`, and CLI flags (`--store`, `--git-store`), add ephemeral `$XDG_CACHE_HOME/citena/fetch-cache.yaml` helpers in `citena.shell.proc` / `citena.shell.capture-cmd`, and migrate existing fixtures, tests, and `spec/SPEC.md`.
