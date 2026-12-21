---
state: implemented
needs:
  - canonical-source-providers-and-execution-attestation
touches:
  - resources/citena/routes.yaml
  - resources/citena/defaults.yaml
  - src/citena/defaults.clj
  - src/citena/schema.clj
  - src/citena/routes.clj
  - src/citena/api.clj
  - src/citena/cli.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/citena/routes_test.clj
  - test/fixtures/schemas/
observed-commit: 0c1ffc2
---

# Layered URL-pattern routing configuration

## Observed state

`citena` has no URL-to-provider router or layered route configuration in `resources/citena/defaults.yaml` or `src/citena/defaults.clj`.
Mapping public GitHub URLs, self-hosted forge URLs (GitHub Enterprise, GitLab, Forgejo, Buildkite, Jira/Linear), or rendered documentation sites backed by Git Markdown repositories to canonical providers must be done manually outside `citena`.

## Desired state

- `resources/citena/routes.yaml` ships complete, closed default URL route definitions (keyed by route ID so sparse overrides add or replace individual routes without copying the entire table) covering well-known public projections:
  - `github.com/{owner}/{repo}/blob/{ref}/{*path}` → `git_blob`
  - `raw.githubusercontent.com/{owner}/{repo}/{ref}/{*path}` → `git_blob`
  - `github.com/{owner}/{repo}/issues/{number}` → `github_issue`
  - `github.com/{owner}/{repo}/pull/{number}` → `github_pr`
  - `github.com/{owner}/{repo}/actions/runs/{run_id}` → `ci_run`
  - Lowest-precedence catch-all fallback (`schemes: [https, http]`, `host: "*"`, `path: "/{*rest}"`) → `web_doc`
- Route tables merge cleanly through `citena.defaults` across three ordered configuration layers:
  1. **Shipped defaults:** `resources/citena/routes.yaml`.
  2. **User / organization config:** `$XDG_CONFIG_HOME/citena/config.yaml` (or Nix module wrapper config) for self-hosted GitHub Enterprise, GitLab, Forgejo, Buildkite, Jira, and Linear hosts.
  3. **Project config:** `citena.yaml` for repository-specific projections—including mapping rendered docs sites (`docs.vendor.com/{*slug}`) straight to their canonical Git Markdown repository (`github.com/vendor/docs`, path template `content/{slug}.md`), eliminating HTML scraping completely while recording the original URL as `presentation_url`.
- `src/citena/routes.clj` implements a strictly pure, regex-free RFC 6570-style host and path segment template compiler and matcher (`match-url [route-table url] → citena.result {:route_id :layer :provider :params :presentation_url :target}`) supporting:
  - Exact host matching (`github.com`) and single-label/suffix host wildcards (`*.ghe.example.com`, `*`) with case-insensitive host normalization.
  - Path segment literals, single-segment `{var}` captures, trailing multi-segment `{*var}` captures, optional query parameter bindings, and deterministic target templates (`repo`, `ref`, `path`, `number`, `run_id`) with percent-decoding and path-traversal rejection (`..` segments rejected fail-closed).
  - Deterministic specificity precedence identical across JVM Clojure and Phase 2 Rust: layer rank (`project > user > shipped`), then exact host over wildcard host, then longer literal path prefix, then fewer wildcard segments, then stable route ID order.
- `citena.api/route-url` and offline `citena route <url> [--format human|json]` expose pure route resolution and explain which layer and route matched (redacting private host/path config unless `--show-private`), with zero network I/O.
- `spec/SPEC.md` and `spec/fixtures/` specify the route template grammar, specificity tuple, and portable routing conformance fixtures (`case.yaml`).

### Check

- Unit and `test.check` property tests in `test/citena/routes_test.clj` confirm:
  - All shipped GitHub/raw routes resolve to expected canonical providers and extracted parameters, while unknown URLs fall back cleanly to `web_doc`.
  - Three-layer merges honor `project > user > shipped` precedence and deterministic specificity ordering independent of map insertion order.
  - Project docs-site route (`docs.vendor.com/{*slug}` → `github.com/vendor/docs` `content/{slug}.md`) resolves to `git_blob` with `presentation_url` preserved and rejects encoded `..` path traversal segments fail-closed.
  - Route validation rejects malformed templates, duplicate capture variables, non-trailing `{*var}` wildcards, and unknown schema keys.
- `nix flake check` passes offline including `checks.<system>.schemas` and `checks.<system>.conformance-cli` with URL routing conformance fixtures.

## Transition

1. Settle the alias-keyed route map layout and specificity precedence tuple in [`_1-decisions.md`](_1-decisions.md#layered-url-route-templates-and-precedence).
2. Add `:citena/RouteTable` and `:citena/RouteRule` schemas to `src/citena/schema.clj`, ship default routes in `resources/citena/routes.yaml`, and extend `src/citena/defaults.clj` to validate and merge layered `routes` across shipped, user/org, and project configs.
3. Implement pure regex-free template compilation, matching, target expansion, and traversal rejection in `src/citena/routes.clj`.
4. Expose `citena.api/route-url` and offline `citena route` in `src/citena/cli.clj` using `babashka.cli/format-opts`.
5. Add property tests (`test/citena/routes_test.clj`) and language-agnostic route conformance fixtures under `spec/fixtures/` and `spec/SPEC.md`.
