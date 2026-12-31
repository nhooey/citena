# ADR 0009 — Forge- and VCS-neutral upstream tracking and watch extensions

- **Status:** Accepted.
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Four-plane provenance model and domain-shaped witness kinds

Every cited upstream artifact separates four orthogonal planes so new forges (GitLab, Codeberg, Forgejo, SourceHut, mailing lists) and new VCSes (Jujutsu, Mercurial, Pijul, Fossil) plug in through YAML configuration and allowlisted capture adapters with zero Clojure core edits:

- **Plane 1 — Global identity (`sources.yaml`):** `:citena/Witness` uses domain-shaped core kinds (`vcs_file`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, and open `external` with `{provider, id, fields, locators}`) plus programmatic `citena.schema.definitions/build-witness-schemas`.
  `:citena/VcsRev` replaces hex-locked `:citena/GitRev` so Git SHAs, Jujutsu change IDs, Mercurial hashes, Pijul states, and SVN revision numbers validate natively while adapters enforce VCS-specific rules.
  `VcsFileWitness` requires only `(rev, path)` with optional `vcs`, `repo`, `remotes`, `blob_sha`, and `locators`, keeping minimal global identity valid when remotes move or force-push.
- **Plane 2 — Pluggable locators and provider traits (`providers.yaml`, `routes.yaml`, `stores:`):** `:citena/ProviderDescriptor` declares capability traits (`snapshot_backed`, `code_ref_target`, `conditional_http`) and `fetch_url_template`, replacing hardcoded witness-kind sets and `https://github.com/...` URL builders in `citena.drift`, `citena.privacy`, `citena.graph`, and `citena.shell.capture-cmd`.
  Open layered `stores:` configuration merges `--store <ns>=<spec>` (`--git-store` shorthand) → `$XDG_CONFIG_HOME/citena/config.yaml` → `citena.yaml` → witness hints, providing typed defaults for `git`, `web`, and `identifiers` alongside arbitrary VCS/forge namespaces (`stores.jj`, `stores.hg`, `stores.gitlab`).
- **Plane 3 — Pure offline projections (`citena/snapshots/`, `watch.yaml`, `watch.lock.yaml`):** `citena.drift`, `citena.watch`, `citena.snapshot`, and `citena.api` stay 100% pure, offline, and deterministic with zero subprocess or network calls.
- **Plane 4 — Impure refresh and ephemeral cache (`$XDG_CACHE_HOME/citena/fetch-cache.yaml`):** rotating HTTP transport headers (`etag`, `last_modified`, `api_url`, `retrieved_at`) and local-machine state (`mirror_ref`, `archived_rev`, `previous_rev`, `ancestry_status`) never appear on committed witnesses.

- **Rejected — keeping Git/GitHub-coupled core witness kinds (`git_file`, `github_issue`, `github_pr`, `github_pr_comment`):** forces core schema edits or shoehorning metadata into `web_doc` for every additional forge or VCS.
- **Rejected — storing `etag`, `last_modified`, `retrieved_at`, or local mirror paths on committed witnesses:** leaks host paths and causes constant diff churn when CDN ETags rotate without content changes.

## 2. Fragment URL routing and canonical structured thread snapshots

`:citena/RouteRule` and `citena.routes` support optional `#fragment` templates over `URI/.getRawFragment()`, failing closed on malformed or percent-smuggled fragments and ranking fragment-matched routes above bare thread routes (`#issuecomment-{comment_id}` on GitHub, `#note_{comment_id}` on GitLab).

`citena.schema.definitions` and `citena.provider` define one canonical noise-filtered `:citena/ThreadSnapshot` envelope for `discussion` and `change_request` (`state`, `state_reason`, `labels`, `draft`, `merged_at`, `body`, and `comments[]` with `{id, author, created_at, body}`), stripping volatile reaction counts, `updated_at`, and viewer-specific API fields.
Shipped `resources/citena/providers.yaml` and `resources/citena/routes.yaml` provide first-party GitHub presets (`github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment`) alongside a generic `discussion` preset (`message_id` / `thread_uri`) for mailing lists and non-GitHub forges.

- **Rejected — `/body`-only projection or raw unprojected forge REST JSON:** `/body`-only misses state transitions and appended comments, while hashing raw REST JSON triggers constant false drift on reaction counts and `updated_at` bumps.

## 3. Mutable ref cursors and report-only rewrite provenance

`VcsFileWitness` supports an optional `track_ref` cursor (for example `refs/heads/main`, `refs/tags/v*`, or a bookmark) strictly for impure `citena snapshot refresh`, keeping `(rev, path)` as the immutable global identity.
`:citena/AncestryStatus` (`fast_forward`, `non_fast_forward`, `unrelated`, `unknown`) along with `previous_rev` and `observed_rev` appears strictly in refresh and watch reports, while `stores.<vcs>` supports read-only `bare_archive_dir` roots (matching `git-worktree-manager`'s bare-archive backup layout) and writable mirrors that privately archive overwritten commits under `refs/archive/<source>/<timestamp>`.

## 4. Pluggable offline watch kinds, `watch.lock.yaml`, and conditional capture

`citena.watch` dispatches on `:kind` across four pure offline built-in watch kinds plus caller-registered `:watch-evaluators`:

- **`file_glob`:** single-tree file inventory globs (`:added`, `:modified`).
- **`vcs_refs`:** pinned vs. observed `{ref_name -> rev}` maps with optional ref globs (`:added`, `:deleted`, `:fast_forward`, `:non_fast_forward`).
- **`thread`:** pinned watermarks (`state`, `labels`, `draft`, `merged_at`, `last_comment_id`, `comment_count`) against canonical `:citena/ThreadSnapshot` documents (`:state_changed`, `:labels_changed`, `:comments_added`).
- **`json_collection`:** keyed-array diffs (`pointer`, `key_field`, `pinned_keys`/`pinned_hashes`) over canonical JSON snapshots.

Small repositories can keep inline baselines in `watch.yaml`, while larger repositories can separate authored watch rules from machine-updatable cursors in an optional committed `watch.lock.yaml` (`watch-lock.schema.json`).
`citena.shell.capture-cmd` resolves fetch URLs through provider `fetch_url_template`, forwards cached `ETag` (`If-None-Match`) / `If-Modified-Since` values from `$XDG_CACHE_HOME/citena/fetch-cache.yaml` alongside `previous_rev` and resolved `stores`, and skips slicing and disk writes on `{not_modified: true}` (`304 Not Modified`).

- **Rejected — closed Git/GitHub-only watch kinds or mandatory `watch.lock.yaml`:** blocks custom watch evaluators and adds boilerplate for small hand-curated watch manifests.

## 5. Opt-in first-party Git and GitHub capture adapters

`flake.nix` exposes `packages.<system>.citena-capture-adapters` containing standalone Babashka reference adapters (`tools/capture/citena-capture-git`, `tools/capture/citena-capture-github`) wrapped with pinned `babashka`, `git`, and `gh` outside `packages.<system>.citena-graal`'s runtime closure.
Callers opt into adapters explicitly via `--capture-cmd` or `$XDG_CONFIG_HOME/citena/config.yaml`, preserving `citena.shell.capture-cmd`'s allowlist trust boundary and keeping `citena-graal` free of runtime subprocess dependencies.

- **Rejected — embedding HTTP and Git clients directly inside `citena-graal`:** bloats the native binary, duplicates `gh` authentication and `git` mirror/SSH handling, and blurs the offline vs. allowlisted-capture boundary.
