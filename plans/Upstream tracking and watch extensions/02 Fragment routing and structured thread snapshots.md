---
state: implemented
needs:
  - global-identity-and-provider-plugin-seams
touches:
  - resources/citena/providers.yaml
  - resources/citena/routes.yaml
  - src/citena/routes.clj
  - src/citena/provider.clj
  - src/citena/schema/definitions.clj
  - src/citena/schema/invariants.clj
  - spec/SPEC.md
  - spec/fixtures/
  - test/
observed-commit: ff009e1
---

# Fragment routing and structured thread snapshots

## Observed state

`citena.routes` parses scheme, host, path, and query while ignoring URL `#fragment` identifiers (blocking `#issuecomment-<id>` and GitLab `#note_<id>` routing), and shipped issue/PR providers project only `/body` (`json_pointer`) without tracking state transitions, labels, merge status, or appended comments.

## Desired state

- `citena.routes` and `:citena/RouteRule` support optional URL `fragment` templates over `URI/.getRawFragment()` (rejecting malformed or percent-smuggled fragments fail-closed and ranking fragment-matched routes above bare thread routes) so GitHub `#issuecomment-{comment_id}`, GitLab `#note_{comment_id}`, and Discourse/Codeberg comment URLs route declaratively via YAML.
- `src/citena/schema/definitions.clj` defines one canonical forge-neutral structured thread snapshot envelope for `discussion` and `change_request` (`state`, `state_reason`, `labels`, `draft`, `merged_at`, `body`, and `comments[]` with `{id, author, created_at, body}`, stripping volatile reaction counts, `updated_at`, and viewer-specific fields).
- `resources/citena/providers.yaml` and `resources/citena/routes.yaml` ship first-party GitHub presets (`github_issue`, `github_issue_comment`, `github_pr`, `github_pr_comment` mapping onto `discussion` / `change_request`) alongside a generic forge-neutral `discussion` preset (`message_id` / `thread_uri` for mailing lists, Discourse, GitLab, Codeberg, and Bugzilla).
- `citena.provider` projects structured thread snapshots cleanly so `/body` or individual comment citations resolve deterministically while reactions, `updated_at`, and transient API metadata classify as `outer_churn_only`.

### Check

- `checks.<system>.schemas` validates positive and negative YAML 1.2 fixtures for fragment route rules, `discussion` / `change_request` witnesses (including mailing-list `message_id` and comment IDs), and canonical structured thread snapshots.
- Route tests in `test/citena/routes_test.clj` confirm `#issuecomment-<id>` (GitHub) and `#note_<id>` (custom YAML GitLab route) match cleanly with higher specificity than bare thread routes and fail closed on malformed fragments.
- Drift and snapshot-check fixtures confirm thread closure, merge, and appended comments trigger `kernel_changed`, while reaction-count or `updated_at` changes classify as `outer_churn_only`.

## Transition

1. Extend `citena.routes` and `:citena/RouteRule` with optional `fragment` template matching and specificity ranking over `URI/.getRawFragment()`.
2. Add the canonical structured thread snapshot schema to `src/citena/schema/definitions.clj` and update shipped presets in `resources/citena/providers.yaml` and `resources/citena/routes.yaml`.
3. Add structured thread snapshot projection in `citena.provider` preserving `/body` and per-comment JSON Pointer citations while exposing thread state and comment arrays.
4. Add route, schema, drift, and snapshot-check fixtures (including a declarative non-GitHub forge fixture) and update `spec/SPEC.md`.
