# Decisions — Upstream tracking and watch extensions

## Reuse and dependency verification

Every sub-capability builds on native `git`/`gh` CLI primitives, Babashka, existing estate conventions (`git-worktree-manager` bare archives), and existing `citena` seams with zero new Maven dependencies.

| Sub-capability                                            | Tier  | Pinned library / tool                                         | Verified public API entry point                                                                                                 |
| --------------------------------------------------------- | ----- | ------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| Git object lookup, ancestry & force-push check            | 1     | Native `git` CLI (in opt-in capture adapter)                  | `git cat-file -e <rev>^{commit}`, `git cat-file blob <rev>:<path>`, `git merge-base --is-ancestor <old> <new>`, `git ls-remote` |
| Local bare mirror & pre-force-push archiving              | 1 / 2 | Native `git` CLI + `git-worktree-manager` bare archive layout | `git clone --mirror`, `git update-ref refs/archive/<source>/<ts> <old-rev>`                                                     |
| GitHub REST API & conditional `ETag` requests             | 1     | Native `gh` CLI (in opt-in capture adapter)                   | `gh api --include -H "If-None-Match: <etag>" <endpoint>`                                                                        |
| URL fragment routing (`#issuecomment-<id>`, `#note_<id>`) | 2     | `citena.routes` over `java.net.URI`                           | `URI/.getRawFragment` + `citena.routes/compile-route-table`                                                                     |
| Declarative provider traits & projection                  | 2     | `citena.provider` + `resources/citena/providers.yaml`         | `citena.provider/resolve-providers`, `citena.provider/render-presentation-url`                                                  |
| Programmatic schema extension pattern                     | 2     | `citena.schema.definitions`                                   | `citena.schema.definitions/build-ir-node-schemas` (template for `build-witness-schemas`)                                        |
| Structured JSON projection and RFC 8785 JCS               | 2     | `citena.json-parser`, `citena.hash`                           | `citena.json-parser/extract-json-pointer`, `citena.hash/sha256-canonical-json`                                                  |
| Pure offline watch gap detection & custom evaluators      | 2     | `citena.watch`                                                | `citena.watch/detect-watch-gaps`                                                                                                |
| Out-of-band capture wire protocol & atomic writes         | 2     | `citena.shell.capture-cmd`, `citena.shell.fs`                 | `citena.shell.capture-cmd/fetch-source!`, `citena.shell.fs/write-outputs-atomically!`                                           |
| Opt-in capture adapter scripts                            | 1 / 2 | `pkgs.babashka` (`bb`, already in devshell & `nixpkgs`)       | `babashka.process/shell`, `cheshire.core/parse-string`                                                                          |

## Guiding principle: conventions without enforced over-specificity

Design every witness, locator, provider, and watch schema around domain concepts rather than single-vendor brand names so the 90% Git + GitHub case stays terse through shipped conventions (`providers.yaml`, `routes.yaml`, `--git-store`, inline `watch.yaml` baselines), while adding another forge (GitLab, Codeberg, Forgejo, SourceHut, mailing lists) or VCS (Jujutsu, Mercurial, Pijul, Fossil) requires zero Clojure edits in `citena` core.

## Domain-shaped witness kinds, provider traits, and ephemeral fetch cache

- **Status:** Open (blocks `global-identity-and-provider-plugin-seams`).
- **Recommended default:** Separate every cited resource into four orthogonal planes and remove forge/VCS brand names from core schemas:
  1. **Domain-shaped core witness kinds:** replace Git/GitHub-named kinds (`git_file`, `github_issue`, `github_pr`, `github_pr_comment`) with clean domain kinds (`vcs_file`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, plus an open `external` witness kind with `{provider, id, fields, locators}` and programmatic `build-witness-schemas` mirroring `build-ir-node-schemas`).
     Generalize `:citena/GitRev` (`^[0-9a-f]{7,64}$`) to `:citena/VcsRev` (non-empty printable token without whitespace/control characters) so Jujutsu `k-z` change IDs, Pijul base32 states, Mercurial hashes, and SVN revision numbers validate natively while Git adapters enforce Git-specific hex rules.
     Keep `vcs_file.repo`, `web_doc.url`, and `remotes`/`locators` optional so minimal global identity (`(rev, path)` or content digest) never breaks when remotes move or force-push.
  2. **Declarative capability traits in `providers.yaml`:** add `snapshot_backed`, `code_ref_target`, `conditional_http`, and `fetch_url_template` to `:citena/ProviderDescriptor` (and remove hardcoded `https://github.com/...` templates from `git_file` / `ci_run` and `capture_cmd.clj`), eliminating the four scattered hardcoded witness-kind sets in `citena.drift`, `citena.privacy`, `citena.graph`, and `citena.shell.capture-cmd`.
  3. **Open layered `stores:` config:** merge `stores.<ns>` across CLI (`--store <ns>=<spec>`, with `--git-store <spec>` as shorthand) → `$XDG_CONFIG_HOME/citena/config.yaml` → `citena.yaml` → witness hints, providing typed defaults for `git`, `web`, and `identifiers` while permitting open VCS/forge store keys (`stores.jj`, `stores.hg`, `stores.gitlab`) without schema changes.
  4. **Ephemeral transport cache:** remove `etag`, `last_modified`, `api_url`, and `retrieved_at` from committed `Witness` schemas in favor of `$XDG_CACHE_HOME/citena/fetch-cache.yaml` (keeping optional `accessed_at` only where scholarly provenance wants a date), and keep all local-machine fields (`mirror_ref`, `archived_rev`, `previous_rev`, `ancestry_status`) off committed witnesses.
- **Drivers:** Eliminates the exact closed-schema bottlenecks preventing new forges and VCSes from plugging into `citena`'s existing `routes.yaml` + `providers.yaml` + `capture-cmd` seams, while keeping `sources.yaml` portable, privacy-clean, and diff-quiet.

### Alternatives Considered

- **Keep `git_file`, `github_issue`, `github_pr`, `github_issue_comment`, and `github_pr_comment` as separate core witness kinds:** Rejected because every additional forge (GitLab, Codeberg, Forgejo, Gitea, Gerrit, Jira) or VCS (Jujutsu, Mercurial, Pijul, Fossil) would either require editing `citena` core or shoehorning metadata into `web_doc` / fake `github_*` witnesses.
- **Keep `etag`, `last_modified`, `api_url`, `retrieved_at`, and `mirror_ref` on committed witnesses:** Rejected because local paths leak machine layout and CDN ETags rotate without content changes, causing constant git churn in `sources.yaml`.
- **Drop all typed fields in favor of untyped maps everywhere:** Rejected because domain-shaped schemas (`vcs_file`, `discussion`, `change_request`, `ci_run`) preserve strict Draft 2020-12 validation and concise ergonomics for the 90% case while `external` + `build-witness-schemas` cover bespoke domains cleanly.

## Forge-neutral thread snapshots and fragment routing

- **Status:** Open (blocks `fragment-routing-and-structured-thread-snapshots`).
- **Recommended default:** Add optional `fragment` templates to `:citena/RouteRule` over `URI/.getRawFragment()` (supporting `#issuecomment-{comment_id}` on GitHub, `#note_{comment_id}` on GitLab, etc.).
  Define one canonical noise-filtered structured thread snapshot envelope for `discussion` and `change_request` (`state`, `state_reason`, `labels`, `draft`, `merged_at`, `body`, and `comments[]` with `{id, author, created_at, body}`, stripping volatile reaction counts, `updated_at`, and viewer-specific fields).
  Ship GitHub provider presets (`github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment`) and generic `discussion` (`message_id` / `thread_uri`) in `resources/citena/providers.yaml` and `resources/citena/routes.yaml`.
- **Drivers:** Gives GitHub threads crisp out-of-the-box conventions while allowing any other forge or mailing-list archive to reuse the identical thread snapshot, anchor projection, and drift/watch logic by declaring a route, provider, and capture adapter.

### Alternatives Considered

- **Keep `/body`-only projection on issues and PRs:** Rejected because long-running upstream threads evolve primarily through closure/merge state transitions and appended comments.
- **Hash raw forge REST JSON verbatim:** Rejected because reactions, `updated_at`, and transient API fields trigger constant false drift.

## Forge/VCS-neutral pluggable watch kinds and optional `watch.lock.yaml`

- **Status:** Open (blocks `pluggable-offline-watch-kinds-and-conditional-capture`).
- **Recommended default:** Extend `watch.yaml` and `citena.watch` with a pluggable `:kind` dispatch supporting four pure offline built-in watch kinds plus caller-registered `:watch-evaluators` (mirroring `:source-providers` and `:parsers`):
  - `file_glob` (single-tree file inventory globs)
  - `vcs_refs` (pinned vs. observed `{ref_name -> rev}` map plus optional ref glob detecting `:added`, `:deleted`, `:fast_forward`, and `:non_fast_forward` branch/bookmark/tag/release updates across any VCS)
  - `thread` (pinned watermark `{state, labels, draft, merged_at, last_comment_id, comment_count}` vs. observed canonical structured thread snapshot detecting `:state_changed`, `:labels_changed`, and `:comments_added` across any forge or mailing list)
  - `json_collection` (generic keyed-array diff over any canonical JSON snapshot using `pointer` + `key_field` + `pinned_keys`/`pinned_hashes` so external account/repo/gist/search feeds plug into `citena watch` cleanly without network logic in core).
    Support inline pinned baselines in `watch.yaml` for small hand-curated rules alongside an optional committed `watch.lock.yaml` (mirroring `synth.lock.yaml`) separating authored rules from machine-updatable cursors and watermarks.
- **Drivers:** Removes the last closed seam in `citena`'s pure offline pipeline while eliminating manual SHA/comment-ID edits in authored watch files.

### Alternatives Considered

- **Ship closed GitHub/Git-named `git_refs` and `github_thread` kinds with no `:watch-evaluators` seam:** Rejected because every other VCS or forge would either abuse GitHub-named watch rules or be blocked from extending `citena.watch`.
- **Require `watch.lock.yaml` for every repository:** Rejected because small repositories benefit from concise inline baselines in `watch.yaml`.

## Opt-in capture adapter package vs. bundled runtime

- **Status:** Open (blocks `first-party-git-and-github-capture-adapters`).
- **Recommended default:** Ship first-party Babashka reference capture adapters backed by `git` and `gh` as a separate Nix package `packages.<system>.citena-capture-adapters` (explicitly allowlisted via Nix wrapper, `--capture-cmd`, or `$XDG_CONFIG_HOME/citena/config.yaml`) rather than bundling `git`, `gh`, or `babashka` into `packages.<system>.citena-graal`.
- **Drivers:** Eliminates hand-rolled capture scripts across downstream Git/GitHub tracking repos, proves the pluggable capture contract end-to-end, keeps `citena-graal` at `~48 MiB` with zero runtime subprocess dependencies, and preserves `citena.shell.capture-cmd`'s explicit allowlist security boundary.

### Alternatives Considered

- **Embed HTTP and Git clients directly inside `citena-graal`:** Rejected because it bloats the native binary, duplicates `gh` authentication/OAuth/SSO and `git` SSH/mirror handling, and weakens the pure-offline vs. allowlisted-capture boundary.
