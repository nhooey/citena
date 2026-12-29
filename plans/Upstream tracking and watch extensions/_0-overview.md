---
state: proposed
needs:
  - global-identity-and-provider-plugin-seams
  - fragment-routing-and-structured-thread-snapshots
  - mutable-ref-cursors-and-rewrite-provenance
  - pluggable-offline-watch-kinds-and-conditional-capture
  - first-party-git-and-github-capture-adapters
---

# Upstream tracking and watch extensions

Establish a forge- and VCS-neutral four-plane provenance model in `citena`—separating immutable global **Identity**, precedence-ordered **Locators**, pure minimal-kernel **Projections**, and temporal **Tracking / Fetch Cache**—so new forges (GitLab, Codeberg, Forgejo, SourceHut, mailing lists) and new VCSes (Jujutsu, Mercurial, Pijul, Fossil) plug in via YAML config and allowlisted capture adapters with zero Clojure core edits.
Ship Git and GitHub as concise first-party conventions (`routes.yaml`, `providers.yaml`, `--git-store`, and opt-in `packages.<system>.citena-capture-adapters`) on top of that pluggable foundation while keeping `citena`'s core 100% pure, offline, deterministic, and skill-agnostic.

| Before                                                                                                                                                                                                                                                                                                                                           | After                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `:citena/Witness` is a closed Git/GitHub-coupled union (`git_file` with hex-only `GitRev` + mandatory `repo`, `github_issue`, `github_pr`, `github_pr_comment`), rotating HTTP headers (`etag`, `last_modified`, `api_url`, `retrieved_at`) live on witnesses, and 4 modules hardcode parallel witness-kind sets + `https://github.com/...` URLs | Domain-shaped witness kinds (`vcs_file` with non-hex-locked `VcsRev` + optional `repo`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, `external`) plus `build-witness-schemas`; capability traits live in `providers.yaml`, transport cache moves to `$XDG_CACHE_HOME/citena/fetch-cache.yaml`, and open `stores:` layers CLI → XDG config → `citena.yaml` → witness hints |
| `citena.routes` lacks `#fragment` matching, and shipped issue/PR providers project only `/body`                                                                                                                                                                                                                                                  | `citena.routes` supports optional `#fragment` templates (`#issuecomment-{comment_id}`, `#note_{comment_id}`), and canonical noise-filtered structured thread snapshots serve `discussion` and `change_request` across GitHub, GitLab, Codeberg, Discourse, and mailing lists (`Message-ID`)                                                                                                                                                 |
| Mutable or rebased VCS branches have no `track_ref` cursor, no rewrite classification, and no fallback lookup across local checkouts, mirrors, forks, or bare archives                                                                                                                                                                           | Optional `track_ref` drives `snapshot refresh`, `stores.<vcs>` resolves global `<rev>` across local mirrors, checkouts, `git-worktree-manager` bare archives, forks, remotes, and Software Heritage, and VCS-neutral `fast_forward` vs. `non_fast_forward` appears strictly in refresh/watch reports                                                                                                                                        |
| `citena.watch` is closed to single-tree `file_glob` rules with hand-edited hashes, and `capture-cmd` lacks `ETag` / `304 Not Modified` caching                                                                                                                                                                                                   | `citena.watch` provides pure offline `file_glob`, `vcs_refs`, `thread`, and `json_collection` kinds plus a `:watch-evaluators` plugin seam and optional committed `watch.lock.yaml`, while `capture-cmd` uses `$XDG_CACHE_HOME` `ETag`/`304` and provider `fetch_url_template`                                                                                                                                                              |
| Every downstream tracking repository hand-rolls `git` and `gh` capture glue                                                                                                                                                                                                                                                                      | Opt-in `packages.<system>.citena-capture-adapters` ships allowlisted reference `git` and `gh` adapters with layered `stores.git`, private mirror retention, and `ETag`/`304` outside `citena-graal`'s runtime closure                                                                                                                                                                                                                       |

**Scope:** Forge/VCS-neutral four-plane architecture, provider capability traits, pluggable watch seam, and opt-in reference capture adapters · Targets `citena` (`resources/citena/`, `src/citena/`, `tools/capture/`, `flake.nix`, `spec/SPEC.md`, `spec/fixtures/`, `test/`) · Appetite: zero new Maven dependencies; core `verify`/`drift`/`watch` remain 100% offline and deterministic.

## Decisions needed

| Decision                                             | Recommended default                                                                                                                                                                                                                                                                                                                                                      | Blocks                                                  | Details in `_1-decisions.md`                                                                                                                                     |
| ---------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Domain-shaped witness kinds and provider traits      | Replace Git/GitHub-named witness kinds (`git_file`, `github_*`) with domain-shaped kinds (`vcs_file`, `discussion`, `change_request`, `ci_run`, plus `external` and `build-witness-schemas`), generalize `GitRev` → `VcsRev`, move transport cache fields to `$XDG_CACHE_HOME/citena/fetch-cache.yaml`, and move capability traits + URL templates into `providers.yaml` | `global-identity-and-provider-plugin-seams`             | [Domain-shaped witness kinds, provider traits, and ephemeral fetch cache](_1-decisions.md#domain-shaped-witness-kinds-provider-traits-and-ephemeral-fetch-cache) |
| Structured thread snapshots and fragment routing     | Use one canonical noise-filtered structured thread snapshot envelope for `discussion` and `change_request` across all forges, paired with `#fragment` route templates and shipped GitHub presets (`github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment`)                                                                                              | `fragment-routing-and-structured-thread-snapshots`      | [Forge-neutral thread snapshots and fragment routing](_1-decisions.md#forge-neutral-thread-snapshots-and-fragment-routing)                                       |
| Pluggable watch kinds and optional `watch.lock.yaml` | Ship VCS/forge-neutral `file_glob`, `vcs_refs`, `thread`, and `json_collection` watch kinds plus a caller-injected `:watch-evaluators` seam, supporting both inline `watch.yaml` baselines and optional committed `watch.lock.yaml`                                                                                                                                      | `pluggable-offline-watch-kinds-and-conditional-capture` | [Forge/VCS-neutral pluggable watch kinds and optional `watch.lock.yaml`](_1-decisions.md#forgevcs-neutral-pluggable-watch-kinds-and-optional-watchlockyaml)      |
| First-party capture adapter packaging                | Ship opt-in `packages.<system>.citena-capture-adapters` (Babashka wrappers over `git` and `gh`) separate from `citena-graal` so core runtime closure stays `~48 MiB`                                                                                                                                                                                                     | `first-party-git-and-github-capture-adapters`           | [Opt-in capture adapter package vs. bundled runtime](_1-decisions.md#opt-in-capture-adapter-package-vs-bundled-runtime)                                          |

## Desired state

- Core witness schemas use domain-shaped kinds (`vcs_file`, `discussion`, `change_request`, `ci_run`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`, `external`) plus `build-witness-schemas`, separate minimal global identity (`(rev, path)` with non-hex-locked `VcsRev`) from optional locator hints (`repo`, `remotes`, `url`, `locators`), omit ephemeral transport/local state (`etag`, `last_modified`, `api_url`, `retrieved_at`, `mirror_ref`, `archived_rev`, `ancestry_status`), and drive drift, privacy, `code_ref`, and capture URL behavior from declarative `providers.yaml` traits.
- Layered `stores:` config supports typed conventions (`git`, `web`, `identifiers`) plus open per-VCS/forge store namespaces across `--store <ns>=<spec>` (`--git-store` shorthand) → `$XDG_CONFIG_HOME/citena/config.yaml` → `citena.yaml` → witness hints.
- `citena.routes` supports `#fragment` templates (`#issuecomment-{comment_id}`, `#note_{comment_id}`), and `citena.provider` projects canonical noise-filtered structured thread snapshots (`state`, `state_reason`, `labels`, `draft`, `merged_at`, `body`, `comments[]`) for `discussion` and `change_request` across GitHub, GitLab, Codeberg, Discourse, and mailing lists.
- `VcsFileWitness` supports optional `track_ref` for mutable branches, while VCS-neutral `fast_forward` vs. `non_fast_forward` rewrite classification appears strictly in refresh/watch reports and overwritten commits are retained privately in configured writable mirror stores.
- `citena.watch` evaluates pure offline `file_glob`, `vcs_refs`, `thread`, and `json_collection` kinds plus caller-registered `:watch-evaluators` (reading baselines from inline `watch.yaml` or committed `watch.lock.yaml`), and `citena.shell.capture-cmd` reads/writes `ETag` (`If-None-Match`) / `304 Not Modified` state in `$XDG_CACHE_HOME/citena/fetch-cache.yaml`.
- `packages.<system>.citena-capture-adapters` provides opt-in allowlisted reference `git` and `gh` capture adapters honoring `stores.git`, bare-mirror `refs/archive/...` retention, and `ETag`/`304` without adding `git`, `gh`, or `babashka` to `citena-graal`'s runtime closure.

### Check

- `nix flake check` passes all Kaocha unit/property tests, offline Draft 2020-12 JSON Schema validation (`packages.<system>.schemas`), and multi-runtime CLI conformance (`citena-jvm`, `citena-leyden`, `citena-graal`).
- Offline fixtures verify repo-optional `vcs_file` witnesses (including non-hex Jujutsu/SVN revisions), custom GitLab/Jujutsu provider + route + store declarations with zero Clojure edits, `#issuecomment-<id>` and `#note_<id>` fragment routing, structured thread state transitions and appended comments, `non_fast_forward` refresh/watch reporting, `vcs_refs`/`thread`/`json_collection` + custom `:watch-evaluators` (both inline and `watch.lock.yaml`), and `304 Not Modified` conditional capture skipping writes.
- `nix path-info -S` confirms `packages.<system>.citena-graal` does not pull `git`, `gh`, or `babashka` into its runtime closure.

## Scope boundaries

### Non-Goals

- **Ambient network polling or background daemon scheduling inside `citena`:** `citena verify`, `citena drift`, and `citena watch` remain strictly offline; scheduled refreshes belong to host cron, CI workflows, or external orchestrators invoking `citena snapshot refresh`.
- **Direct forge search/account scraping inside `citena` core:** account-wide discovery feeds into `citena` via external scripts or opt-in capture adapters producing canonical JSON snapshots validated by `json_collection` watch rules.
- **Bundling adapters for every forge or VCS in `citena`:** core ships only the pluggable seams plus optional reference `git` and `gh` adapters; GitLab, Codeberg, Jujutsu, Mercurial, and other tools plug in externally via YAML config and allowlisted capture commands.

### Rabbit Holes

> [!WARNING]
> Do not embed an HTTP client or invoke `git`/`gh` inside `citena.drift`, `citena.watch`, `citena.snapshot`, or `citena.api`; every network or subprocess call must stay strictly behind `citena.shell.capture-cmd` and `citena snapshot fetch`/`refresh`.
> Do not hardcode forge brand names, `https://github.com/...` URLs, or parallel witness-kind sets outside `resources/citena/providers.yaml` and `resources/citena/routes.yaml`.
> Do not write host-specific paths, local mirror locations, or rotating HTTP `ETag` headers into committed `sources.yaml` manifests.
> Do not hash raw unprojected forge API responses as the sole kernel for evolving threads, or routine reaction counts and `updated_at` bumps will trigger constant false drift.

## Architecture and domains

```mermaid
flowchart LR
  subgraph Committed["Plane 1 & 3: Committed citena/ (portable, pure)"]
    Sources["sources.yaml (domain witnesses + optional hints + kernel)"]
    WatchCfg["watch.yaml + optional watch.lock.yaml"]
    Snaps["citena/snapshots/ (pinned offline bytes)"]
  end

  subgraph Pluggable["Plane 2: YAML & Protocol Seams (zero core edits per forge/VCS)"]
    Routes["routes.yaml + #fragment templates"]
    Providers["providers.yaml (capability traits + projections + URL templates)"]
    Stores["stores.<ns> (CLI -> XDG config -> citena.yaml -> witness hints)"]
  end

  subgraph Impure["Plane 4: Impure Refresh & Ephemeral Cache"]
    Cache["$XDG_CACHE_HOME/citena/fetch-cache.yaml (ETag / 304) + writable mirrors"]
    Adapters["Allowlisted capture adapters (reference git/gh or custom gitlab/jj/...)"]
    Capture["citena.shell.capture-cmd"]
  end

  subgraph Offline["Pure Offline Verification (nix flake check)"]
    Core["citena.drift + citena.watch (+ :watch-evaluators) + citena.snapshot"]
  end

  Sources --> Core
  WatchCfg --> Core
  Snaps --> Core
  Routes --> Capture
  Providers --> Core
  Providers --> Capture
  Stores --> Adapters --> Capture
  Cache <--> Capture
  Capture -->|"atomic write (skip on 304 / outer_churn_only)"| Snaps
```

| Deliverable                                           | Owns                                                                                                                                                                                                                                                 | Leaf                                                                                                                                  |
| ----------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| Global identity and provider plugin seams             | Domain-shaped witnesses (`vcs_file`, `discussion`, `change_request`, `ci_run`, `external`, `build-witness-schemas`), `VcsRev`, provider capability traits replacing hardcoded sets, open `stores:` config, `$XDG_CACHE_HOME/citena/fetch-cache.yaml` | [01 Global identity and provider plugin seams](01%20Global%20identity%20and%20provider%20plugin%20seams.md)                           |
| Fragment routing and structured thread snapshots      | `#fragment` route templates, canonical forge-neutral noise-filtered thread snapshots, shipped GitHub and generic `discussion` presets                                                                                                                | [02 Fragment routing and structured thread snapshots](02%20Fragment%20routing%20and%20structured%20thread%20snapshots.md)             |
| Mutable ref cursors and rewrite provenance            | Optional `track_ref` on `VcsFileWitness`, report-only `ancestry_status` (`fast_forward` vs. `non_fast_forward`), bare-archive directory roots in `stores.<vcs>`                                                                                      | [03 Mutable ref cursors and rewrite provenance](03%20Mutable%20ref%20cursors%20and%20rewrite%20provenance.md)                         |
| Pluggable offline watch kinds and conditional capture | `file_glob`, `vcs_refs`, `thread`, `json_collection` + `:watch-evaluators` seam, optional `watch.lock.yaml`, `ETag`/`304` + template-driven `capture-cmd`                                                                                            | [04 Pluggable offline watch kinds and conditional capture](04%20Pluggable%20offline%20watch%20kinds%20and%20conditional%20capture.md) |
| First-party Git and GitHub capture adapters           | Opt-in `packages.<system>.citena-capture-adapters` (reference `git` and `gh` adapters) + "Adding a new forge or VCS" guide in `spec/SPEC.md`                                                                                                         | [05 First-party Git and GitHub capture adapters](05%20First-party%20Git%20and%20GitHub%20capture%20adapters.md)                       |

- **Design decisions, four-plane model, pluggability seams, and reuse verification:** [`_1-decisions.md`](_1-decisions.md)
