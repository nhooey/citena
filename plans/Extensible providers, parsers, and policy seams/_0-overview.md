---
state: proposed
needs:
  - Registry ergonomics and schema composition/goal
  - content-parser-protocol-and-built-in-backends
  - cross-language-external-parser-transport
  - canonical-source-providers-and-execution-attestation
  - layered-url-pattern-routing-configuration
  - out-of-band-capture-and-fetch-plugin-protocol
  - authoring-frontend-ingestion-seam
  - pure-verification-policy-checks-and-audit-gates
---

# Extensible providers, parsers, and policy seams

Replace brittle webpage scraping, parser-specific dispatch, ad-hoc ingestion scripts, and scattered audit flags with five orthogonal, data-driven extension seams across `citena`'s pure Clojure core and hardened CLI shell.
Every seam preserves strictly offline verification (`verify`, `drift`, `recover`, `compose`, `build`, `pin`), immutable core invariants, zero checked-in `schemas/*.schema.json`, and byte-for-byte cross-language conformance parity with the planned native Rust port under `citena`'s pre-1.0 (`0.x`) unstable-API posture.

| Before | After |
| --- | --- |
| Cited forge, issue, PR, CI, and Git-backed docs URLs fall back to scraping noisy rendered HTML pages and mix provenance with self-reported runs | Canonical source providers (`git_blob`, `github_issue`, `github_pr`, `github_pr_comment`, `ci_run`, `code_experiment`, `web_doc`, `bibliographic`) separate canonical payload extraction, human-clickable `presentation_url`, and orthogonal execution `attestation` (`ci_signed`, `ci_logged`, `local_reproducible`, `local_claimed`) linked via `code_ref` |
| Mapping public forges, self-hosted Enterprise/GitLab/Forgejo instances, or docs sites to canonical Git/API sources requires manual URL rewriting per citation | Layered RFC 6570-style host and path segment route templates merge across shipped defaults, user/org config, and project `citena.yaml` with deterministic specificity precedence and zero arbitrary regexes |
| Markdown (`commonmark-java`), HTML (`org.jsoup/jsoup`), JSON, and CLI stdout extraction live in separate parser call paths tied to JVM libraries | One format-indexed `citena.parser/ContentParser` protocol unifies JVM backends and fast cross-language Rust parser workers (persistent stdio NDJSON, reusing `tools/verify-pulldown-cmark-parity.rs`) behind byte-identical `spec/fixtures/` conformance |
| Domain registries like `agent-harness-specs` require out-of-band `jq` or Babashka bridge scripts to reshape authoring trees into `citena` manifests | A pure `citena.frontend` ingestion seam lowers Hybrid B (`document.yaml`), future Hybrid A (`*.src.md`), and custom domain trees directly into canonical `citena` IR and graph inputs in memory |
| Audit rules (`--public-only`, unused witnesses, attestation floors) accumulate as ad-hoc CLI flags with inconsistent reporting | Pure `:policy-checks` hooks on `citena.api/verify` and declarative `citena.yaml` policy gates (`require_public`, `min_attestation`, `forbid_unused_witnesses`) report through one unified JSON, human, and exit-code pipeline while locking down non-pluggable core invariants |

**Scope:** API / architecture extension · Targets `citena` core protocols (`citena.parser`, `citena.provider`, `citena.routes`, `citena.frontend`, `citena.policy`), canonical schemas (`src/citena/schema.clj`, Nix-generated `packages.<system>.schemas`), `citena.api`, hardened CLI capture/routing shell, and `spec/SPEC.md` conformance fixtures · Hard constraints: zero network I/O in offline `verify`/`drift`/`pin`, allowlisted Nix/user commands only (never manifest-supplied commands), zero checked-in `schemas/*.schema.json`, and pre-1.0 (`0.x`) unstable-API iteration with zero backwards-compatibility shims.

## Decisions needed

| Decision | Recommended default | Blocks | Details in `_1-decisions.md` |
| --- | --- | --- | --- |
| Cross-language external parser transport | Persistent stdio NDJSON worker (one process per run streaming N documents, allowlisted Nix/user binaries only); keep `ContentParser` transport-agnostic for optional future JDK 25 Panama FFM evaluation | `cross-language-external-parser-transport` | [Cross-language parser transport: persistent stdio NDJSON vs. JDK 25 Panama FFM](_1-decisions.md#cross-language-parser-transport-persistent-stdio-ndjson-vs-jdk-25-panama-ffm) |
| Source provider schema and registration model | Closed canonical witness variants + declarative YAML/JSON provider descriptors (`providers.yaml`) + in-process Clojure `:source-providers` map on `citena.api` | `canonical-source-providers-and-execution-attestation` | [Source provider representation and declarative descriptors](_1-decisions.md#source-provider-representation-and-declarative-descriptors) |
| Execution attestation tiers and `code_ref` staleness model | Orthogonal `:citena/Attestation` (`ci_signed \| ci_logged \| local_reproducible \| local_claimed`) plus explicit `code_ref` → `git_span` / `git_blob` link flagging experiment-code staleness | `canonical-source-providers-and-execution-attestation` | [Orthogonal execution attestation and `code_ref` staleness](_1-decisions.md#orthogonal-execution-attestation-and-code_ref-staleness) |
| URL route template syntax and 3-layer merge semantics | Regex-free RFC 6570-style host + path segment templates merged across shipped → user/org → project layers with deterministic specificity precedence (`project > user > shipped`) | `layered-url-pattern-routing-configuration` | [Layered URL route templates and precedence](_1-decisions.md#layered-url-route-templates-and-precedence) |
| Out-of-band capture trust boundary and plugin invocation | Explicit opt-in `citena capture` and `citena pin --url` invoking allowlisted argv-only fetchers strictly from Nix/user config (never project manifests) via `citena.shell.synth-cmd` isolation | `out-of-band-capture-and-fetch-plugin-protocol` | [Out-of-band capture trust boundary](_1-decisions.md#out-of-band-capture-trust-boundary) |
| Authoring frontend ingestion protocol shape | Pure `citena.frontend/Frontend` protocol (`raw-files, opts → {:sources :citations :ir :ledgers :watch :works :witnesses}`) injected via `:frontend` / `:frontends` on `citena.api/load-project` | `authoring-frontend-ingestion-seam` | [Authoring frontend ingestion protocol](_1-decisions.md#authoring-frontend-ingestion-protocol) |
| Policy check severity and declarative gate unification | Pure `:policy-checks` hooks returning `[{:code :severity :message :path}]` unified with declarative `citena.yaml` gates (`require_public`, `min_attestation`, `forbid_unused_witnesses`) | `pure-verification-policy-checks-and-audit-gates` | [Verification policy checks and non-pluggable invariants](_1-decisions.md#verification-policy-checks-and-non-pluggable-invariants) |

## Desired state

- `citena.parser` exposes one format-indexed `ContentParser` protocol (`list-containers`, `extract-container`, `render-plain-text` over UTF-8 bytes + selector map) unifying Markdown (`commonmark-java`), HTML (`org.jsoup/jsoup`), JSON (RFC 6901 + RFC 8785 JCS), CLI stdout (`output_scope`), and future formats (`code_form`, YAML, TOML) behind one deep module.
- An external parser transport (`citena.shell.parser-worker`) runs allowlisted Nix/user binaries as persistent stdio NDJSON workers (zero per-citation fork overhead, zero network access, scrubbed environment, bounded timeouts and byte limits), turning `tools/verify-pulldown-cmark-parity.rs` into a conformant Rust `markdown` parser plugin that passes 100% of `spec/fixtures/` byte-for-byte from Clojure.
- `citena.provider` and `src/citena/schema.clj` cleanly separate canonical source entities (`git_blob`, `github_issue`, `github_pr`, `github_pr_comment`, `ci_run`, `code_experiment`, `web_doc`, `bibliographic` with optional human-clickable `presentation_url`), offline canonical payload/kernel extraction via `citena.parser`, and orthogonal execution `attestation` (`ci_signed`, `ci_logged`, `local_reproducible`, `local_claimed`) with explicit `code_ref` → `git_span`/`git_blob` staleness linking—extensible via declarative YAML/JSON provider descriptors and `:source-providers` on `citena.api`.
- `citena.routes` merges regex-free RFC 6570-style host and path segment route templates across shipped defaults (`resources/citena/routes.yaml`), user/org config (`$XDG_CONFIG_HOME/citena/config.yaml` or Nix module), and project `citena.yaml` with deterministic specificity precedence (`project > user > shipped`), mapping public forges, self-hosted instances, and Git-backed docs sites directly to canonical providers without HTML scraping.
- Out-of-band `citena capture` and `citena pin --url` invoke allowlisted argv-only capture plugins strictly from Nix/user config (never project manifests) under `citena.shell.synth-cmd` process isolation, writing vendored canonical snapshots and emitting verified witness/attestation snippets while keeping `verify`, `drift`, `recover`, `compose`, `build`, and offline `pin` 100% network-free.
- `citena.frontend` formalizes a pure ingestion protocol lowering domain authoring trees (`raw-files, opts → {:sources :citations :ir :ledgers :watch :works :witnesses}`), refactoring `citena.frontends.yaml-tree` as the built-in Hybrid B adapter so future Hybrid A (`*.src.md`) and downstream registries like `agent-harness-specs` plug directly into `citena.api` without shell or `jq` bridges.
- `citena.policy` unifies pure `:policy-checks` hooks `(graph, drift-report, ledger-report, opts) → [{:code :severity :message :path}]` on `citena.api/verify` with declarative `citena.yaml` gates (`require_public`, `min_attestation`, `forbid_unused_witnesses`) under one redacted JSON, human, and exit-code report while keeping `SHA-256`/JCS hashing, the 4-state + `:unanchored` drift truth table, `citena.privacy` redaction, and DAG cycle invariants strictly non-pluggable.

### Check

- `nix flake check` passes offline with `treefmt`, `clj-kondo`, Kaocha unit and `test.check` property tests, `checks.<system>.schemas` (Nix-generated `packages.<system>.schemas` validated against `test/fixtures/schemas/*.yaml`), and the full `spec/fixtures/` conformance suite.
- Running the Markdown conformance suite through the built-in `commonmark-java` backend and through the external Rust `pulldown-cmark` NDJSON worker produces byte-identical hashes, container slices, rendered plain text, and drift classifications with zero network access.
- Provider and attestation fixtures verify declarative JSON/Markdown providers, `presentation_url` preservation without scraping, all four `attestation` tiers, and staleness detection when a `code_ref`-linked experiment file changes.
- Route-matching property tests verify deterministic 3-layer precedence (`project > user > shipped`), exact-host and literal-prefix specificity, Git-backed docs-site projection (`docs.vendor.com/{*slug}` → `git_blob`), and `web_doc` fallback with zero regex evaluation.
- Capture security tests verify `citena capture` and `citena pin --url` reject manifest-supplied plugin commands, enforce env scrubbing, timeouts, and stdout byte caps, and never touch the network during `verify`, `drift`, or offline `pin`.
- Frontend and policy tests verify a custom domain frontend lowers in-memory files into `citena.api/verify` cleanly, declarative `citena.yaml` policy gates and custom `:policy-checks` emit unified redacted diagnostics with accurate exit codes, and no plugin hook can alter core hashing, drift classification, privacy redaction, or cycle detection.

## Scope boundaries

### Non-Goals

- **Baseline registry ergonomics and schema bundling:** unanchored witness drift status (`:unanchored`), offline `--source` snapshots, `local_cli` `output_scope`, `mode: absence`, `html_element` + `exclude` DOM anchoring, `citena schema bundle`, and offline `citena pin` are owned by [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md) and assumed as prerequisites.
- **Full Rust core rewrite and `tree-sitter` grammar rollout:** replacing the Clojure runtime with a zero-JRE Rust binary and shipping full multi-language `tree-sitter` grammars remain owned by [Native Rust port](../Native%20Rust%20port/_0-overview.md); this plan defines the external parser worker transport that enables incremental Rust parser adoption from Clojure beforehand.
- **Runtime packaging matrix and `hyperfine`/`git-perf` benchmarking:** owned by [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md), which will measure NDJSON worker overhead versus optional Panama FFM when evaluating runtime trade-offs.
- **Pluggable core security or cryptographic primitives:** `SHA-256` + RFC 8785 JCS hashing, the 4-state + `:unanchored` drift truth table, universal `citena.privacy` redaction, and ancestry DAG cycle invariants are intentionally closed and non-pluggable.
- **Concrete downstream domain frontends or proprietary forge fetchers:** `agent-harness-specs` domain schemas/frontends and organization-specific enterprise capture scripts live in consuming repositories or user Nix modules rather than `citena` core.

### Rabbit Holes

> [!WARNING]
> Do not allow untrusted project files (`citena.yaml`, `sources.yaml`, `citations.yaml`, `document.yaml`) to declare executable commands for external parsers or capture plugins; executable allowlists must come strictly from Nix wrappers, CLI flags, or user-owned `$XDG_CONFIG_HOME/citena/config.yaml`.
> Do not let `verify`, `drift`, `recover`, `compose`, `build`, or default `pin` trigger capture plugins or network I/O implicitly; capture is always an explicit out-of-band shell step.
> Do not add arbitrary regular expressions to URL route templates, or route precedence becomes undecidable and diverges between JVM `java.util.regex` and Rust `regex`.
> Do not spawn one OS subprocess per citation for external parsers; amortize process startup across a persistent stdio NDJSON worker session per `citena` run.
> Do not let `:policy-checks`, `:source-providers`, or `:frontends` bypass `citena.privacy` redaction, override `citena.hash` digests, or mutate `citena.drift/classification-table`.

## Architecture and domains

The plan decomposes into seven leaves across parser unification, external Rust transport, canonical providers and attestation, layered URL routing, hardened capture, pure frontends, and policy checks:

```mermaid
flowchart LR
  reg["Registry ergonomics and schema composition (goal)"]
  l01["01 Content parser protocol and built-in backends"]
  l02["02 Cross-language external parser transport"]
  l03["03 Canonical source providers and execution attestation"]
  l04["04 Layered URL-pattern routing configuration"]
  l05["05 Out-of-band capture and fetch plugin protocol"]
  l06["06 Authoring frontend ingestion seam"]
  l07["07 Pure verification policy checks and audit gates"]

  reg --> l01
  l01 --> l02
  l01 --> l03
  l01 --> l06
  l03 --> l04
  l03 --> l05
  l04 --> l05
  l03 --> l07
```

| Workstream | Owns | Leaf |
| --- | --- | --- |
| Content parser seam | Format-indexed `citena.parser/ContentParser` protocol unifying Markdown (`commonmark-java`), HTML (`jsoup`), JSON (RFC 6901 + JCS), and CLI `output_scope` behind one deep module | [01 Content parser protocol and built-in backends](01%20Content%20parser%20protocol%20and%20built-in%20backends.md) |
| External parser transport | Persistent stdio NDJSON worker protocol (`citena.shell.parser-worker`) with offline isolation and Rust `pulldown-cmark` plugin parity | [02 Cross-language external parser transport](02%20Cross-language%20external%20parser%20transport.md) |
| Providers & attestation | Canonical entity providers, `presentation_url`, declarative JSON/Markdown providers, `:source-providers` seam, orthogonal `attestation` tiers, and `code_ref` staleness linking | [03 Canonical source providers and execution attestation](03%20Canonical%20source%20providers%20and%20execution%20attestation.md) |
| Layered URL routing | Regex-free RFC 6570-style host/path templates merged across shipped, user/org, and project layers with deterministic specificity precedence and docs-to-Git projection | [04 Layered URL-pattern routing configuration](04%20Layered%20URL-pattern%20routing%20configuration.md) |
| Out-of-band capture | Explicit opt-in `citena capture` and `citena pin --url` executing allowlisted argv-only fetch plugins under `citena.shell.synth-cmd` isolation | [05 Out-of-band capture and fetch plugin protocol](05%20Out-of-band%20capture%20and%20fetch%20plugin%20protocol.md) |
| Authoring frontends | Pure `citena.frontend` protocol lowering Hybrid B, future Hybrid A, and domain trees into canonical IR and graph inputs without bridge scripts | [06 Authoring frontend ingestion seam](06%20Authoring%20frontend%20ingestion%20seam.md) |
| Policy checks | Pure `:policy-checks` hooks on `citena.api/verify` and declarative `citena.yaml` gates unified under one redacted verification report | [07 Pure verification policy checks and audit gates](07%20Pure%20verification%20policy%20checks%20and%20audit%20gates.md) |

- **Settled invariants, trade-offs, and open ADRs:** [`_1-decisions.md`](_1-decisions.md)
