# Decisions — Extensible providers, parsers, and policy seams

This document records the settled architectural boundaries and open design trade-offs for [Extensible providers, parsers, and policy seams](_0-overview.md).
Every open decision states a reversible recommended default and the serious alternatives evaluated against `citena`'s pure-core / thin-shell architecture, offline determinism, pre-1.0 (`0.x`) schema posture, and cross-language Rust conformance.

## Non-pluggable core invariants

- **Status:** Settled.
- **Decision:** Keep four foundational verification subsystems strictly closed and non-pluggable across every extension seam:
  - **Cryptographic and canonical hashing (`citena.hash`):** `SHA-256` digest computation, prose/verbatim whitespace normalization, and RFC 8785 JCS canonical JSON serialization are never overridable by providers, parsers, frontends, or policy plugins.
  - **Drift classification truth table (`citena.drift/classification-table`):** the 4-state anchored truth table (`fresh`, `ambient-update`, `context-drift`, `quote-drift`) plus `:unanchored` classification from [Registry ergonomics and schema composition](../Registry%20ergonomics%20and%20schema%20composition/_0-overview.md) is immutable; plugins supply canonical bytes or audit findings, never custom drift statuses.
  - **Universal privacy redaction (`citena.privacy`):** every report, diff, provenance export, recovery proposal, and policy finding passes through `citena.privacy` unless `:show-private true` is explicitly granted.
  - **Ancestry DAG integrity (`citena.graph`):** cycle detection, referential integrity across `works`/`sources`/`witnesses`/`nodes`, and closed Malli schema validation run unconditionally before any policy check or emitter.
- **Drivers:** Allowing plugins to alter hashing, drift semantics, redaction, or graph soundness would destroy cross-repository auditability and make conformance across JVM Clojure and the planned Rust port impossible.

### Alternatives Considered

- **Allow plugins to register custom hash algorithms or custom drift statuses:** Flexible for niche workflows, but fractures `drift-report.schema.json`, breaks downstream tooling assumptions, and lets misconfigured plugins silently downgrade `quote-drift` to `fresh`.
- **Delegate privacy scrubbing to individual policy checks or providers:** Invites leakage bugs whenever a third-party provider formats private file paths or excerpts inside diagnostic messages.

## Cross-language parser transport: persistent stdio NDJSON vs. JDK 25 Panama FFM

- **Status:** Open (blocks `cross-language-external-parser-transport`).
- **Recommended default:** Use a **persistent stdio NDJSON worker** (Babashka-pod / LSP style: one long-lived child process per `citena` run streaming N documents over stdin/stdout with zero per-citation fork overhead, allowlisted strictly from Nix wrappers or `$XDG_CONFIG_HOME/citena/config.yaml`, never from project manifests) as the primary cross-language external parser transport, while keeping `citena.parser/ContentParser` transport-agnostic so an optional JDK 25 Foreign Function & Memory API (`java.lang.foreign`, Panama FFM) `cdylib` adapter can be benchmarked later under [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) if IPC serialization ever becomes measurable.
- **Drivers:** `citena` already pins `pkgs.jdk25` (`nix/toolchain.nix`) and ships `tools/verify-pulldown-cmark-parity.rs`, which already implements nearly the entire Rust Markdown container extractor.
  Elevating that binary into an NDJSON worker lets `citena` swap `commonmark-java` → Rust `pulldown-cmark`, `jsoup` → Rust `scraper`, or add Rust `tree-sitter` `code_form` parsing incrementally while keeping the application in Clojure—without sacrificing process isolation or tying the plugin wire protocol to the JVM.

| Dimension | Persistent stdio NDJSON worker (recommended default) | JDK 25 Panama FFM (`java.lang.foreign` + Rust `cdylib`) |
| --- | --- | --- |
| Startup and per-doc latency | One ~1–3 ms process spawn per `citena` run; sub-millisecond NDJSON frame round-trip per document | Zero process spawn; sub-microsecond in-process `MemorySegment` call overhead |
| Crash, OOM, and timeout isolation | Full OS process isolation; `ProcessBuilder` enforces env scrubbing, killable timeouts, and stdout byte caps | None: a native segfault, abort, or unhandled panic kills the JVM; timeouts require cooperative native cancellation |
| JDK 25 and Project Leyden AOT cache | Standard `ProcessBuilder`; zero extra JVM flags during Leyden `-XX:AOTCacheOutput` / `-XX:AOTCache` runs | Supported in JDK 25 (JEP 454 + JEP 514/515), but requires `--enable-native-access=ALL-UNNAMED` on both training and production runs and cannot serialize live off-heap segments |
| GraalVM 25 `native-image` compatibility | Zero extra build configuration (`ProcessBuilder` works out of the box) | Enabled by default in GraalVM 25, but requires `--enable-native-access=ALL-UNNAMED` plus build-time `RuntimeForeignAccess.registerForDowncall` feature registration for every C signature |
| Cross-language and Phase 2 Rust reuse | Language-agnostic wire protocol usable by Rust, Go, C, or Babashka plugins and directly reusable by Phase 2 Rust `citena` | JVM-specific C-ABI binding; requires explicit C shim, manual memory-ownership free functions, and separate host glue outside JVM |
| Nix packaging surface | Single allowlisted executable binary in `/nix/store/.../bin/...` | Platform-specific shared libraries (`.dylib` on `aarch64-darwin`, `.so` on `x86_64-linux`/`aarch64-linux`) plus loader path wiring |

### Alternatives Considered

- **Adopt JDK 25 Panama FFM (`java.lang.foreign`) as the sole external parser transport:** Minimizes call overhead on thousands of tiny inputs, but sacrifices process crash isolation, killable per-call timeouts, polyglot plugin simplicity, and Nix packaging ergonomics while forcing `--enable-native-access` and GraalVM downcall registration before IPC overhead has been shown to matter.
- **One-shot subprocess per document (fork+exec per citation):** Simplest lifecycle management, but pays process startup on every citation in a registry with hundreds of claims, turning a 50 ms verification pass into multi-second fork churn.
- **JNI (`System.loadLibrary` + C headers):** Obsolete boilerplate and brittle native compilation compared with JDK 25's finalized `java.lang.foreign` API while sharing every FFM safety drawback.

## Source provider representation and declarative descriptors

- **Status:** Open (blocks `canonical-source-providers-and-execution-attestation`).
- **Recommended default:** Combine closed canonical witness variants (`git_blob`, `github_issue`, `github_pr`, `github_pr_comment`, `ci_run`, `code_experiment` alongside `git_span`, `web_doc`, `local_file`, `local_cli`, `experiment`, `bibliographic`), an optional human-clickable `presentation_url` field preserved solely for display/links (never scraped when a canonical provider exists), **declarative YAML/JSON provider descriptors** (`resources/citena/providers.yaml` + user/project overrides mapping a provider name to canonical `format`, kernel projection rules such as RFC 6901 JSON Pointer + JCS or Markdown/HTML container defaults, and `presentation_url` template), and an in-process Clojure `:source-providers` map on `citena.api` (mirroring `:leaf-handlers` and `:projectors`).
- **Drivers:** Roughly 90% of forge and API entities (`github_issue`, `github_pr`, `github_pr_comment`, GitLab/Forgejo issues, CI run JSON payloads, Git blobs) project canonically into `citena`'s 3-level envelope purely via declarative JSON Pointer + JCS or Markdown/HTML container extraction, requiring zero custom Clojure code.
  Retaining an in-process `:source-providers` protocol on `citena.api` covers the remaining custom offline transformations cleanly without breaking closed schema validation.

### Alternatives Considered

- **Make `:citena/Witness` an open untyped map (`additionalProperties: true`):** Avoids defining closed schemas for canonical entity fields, but forfeits typo detection and Draft 2020-12 static validation across downstream registries.
- **Clojure-only `:source-providers` without declarative provider descriptors:** Forces every downstream consumer or self-hosted forge user to write and compile Clojure code just to extract `.body` from a vendored GitLab issue JSON file.
- **Replace `web_doc` completely instead of keeping it as a fallback:** Breaks citations targeting genuine HTML-only documentation or legacy pages that have no canonical Git or API representation.

## Orthogonal execution attestation and `code_ref` staleness

- **Status:** Open (blocks `canonical-source-providers-and-execution-attestation`).
- **Recommended default:** Add an orthogonal closed `:citena/Attestation` metadata schema attachable to execution-backed witnesses (`ci_run`, `code_experiment`, `experiment`, `local_cli`) with four ordered trust tiers:
  - `ci_signed`: cryptographically attested CI execution (`run_url`, `workflow`, `commit`, `oidc_issuer` / `slsa_provenance_sha256`, optional `artifact_sha256`).
  - `ci_logged`: publicly or internally logged CI job (`run_url`, `workflow`, `commit`, optional `job_name`).
  - `local_reproducible`: pinned local reproduction (`repo`, `rev`, `env_lock_sha256`, `command`, `stdout_sha256`, optional `stderr_sha256`).
  - `local_claimed`: self-reported local developer run (`observed_at`, optional `host_note`, `command`).
  Pair `attestation` with an optional `code_ref` (`source_id` referencing a `git_span` or `git_blob` witness, optionally pinning `rev` or anchor `hashes`) so `citena.drift` and `citena.verify` cross-check the experiment's code revision against the mounted checkout and flag staleness whenever the experiment source code changes.
- **Drivers:** Mixing execution trust into `witness.kind` would explode witness variants combinatorially, while omitting `code_ref` lets passing experiment results stay falsely `:fresh` after the probe script itself has been edited.
  Keeping `attestation` orthogonal lets `min_attestation` policy gates enforce provenance floors uniformly across CI runs, CLI probes, and code experiments.

### Alternatives Considered

- **Encode attestation trust inside `witness.kind` (for example, `ci_signed_experiment`, `local_claimed_cli`):** Duplicates schema fields across every witness kind and complicates adding new providers.
- **Store attestation solely in free-text `notes` or untyped `details` maps:** Prevents declarative `min_attestation` policy gates from ranking tiers deterministically across Clojure and Rust.
- **Re-run experiment code during `citena verify` to detect staleness:** Violates `citena`'s strictly offline, zero-execution verification guarantee; checking `code_ref` against vendored Git checkouts keeps staleness detection pure and reproducible.

## Layered URL route templates and precedence

- **Status:** Open (blocks `layered-url-pattern-routing-configuration`).
- **Recommended default:** Define a closed, regex-free RFC 6570-inspired host and path segment template grammar merged across three `citena.defaults` layers:
  1. **Shipped defaults (`resources/citena/routes.yaml`):** public forge projections (`github.com/{owner}/{repo}/blob/{ref}/{*path}` → `git_blob`, `raw.githubusercontent.com/{owner}/{repo}/{ref}/{*path}` → `git_blob`, `github.com/{owner}/{repo}/issues/{number}` → `github_issue`, `github.com/{owner}/{repo}/pull/{number}` → `github_pr`, `github.com/{owner}/{repo}/actions/runs/{run_id}` → `ci_run`, and lowest-precedence catch-all `schemes: [https, http]`, `host: "*"`, `path: "/{*rest}"` → `web_doc`).
  2. **User / org config (`$XDG_CONFIG_HOME/citena/config.yaml` or Nix module):** self-hosted forges (GitHub Enterprise, GitLab, Forgejo), Buildkite, Jira, or Linear routes.
  3. **Project config (`citena.yaml`):** repository-specific routes—including mapping rendered documentation sites (`docs.vendor.com/{*slug}`) straight to their canonical Git Markdown repository (`github.com/vendor/docs` `content/{slug}.md`), eliminating HTML scraping completely.
  Merge alias-keyed route maps by route ID through `citena.defaults` (tagging each route with its origin layer) and resolve matches deterministically by `(layer_rank: project > user > shipped, exact_host > wildcard_host, longer_literal_path_prefix, fewer_wildcard_segments, stable route ID order)` so resolution is independent of map insertion order.
- **Drivers:** Structured segment templates prevent catastrophic regex backtracking, compile to a trivial portable matcher identical across Clojure and Rust, and let projects override or shadow individual hosts without copying the entire shipped route table.

### Alternatives Considered

- **Regular expression URL matchers:** Concise for ad-hoc URLs, but introduce ReDoS hazards, undecidable specificity ordering, and flavor divergence between `java.util.regex` and Rust `regex`.
- **Replace the entire route vector on project override (standard `deep-merge` vector replacement):** Forces every project adding one docs-site route to copy and maintain all shipped GitHub/forge routes; keying route definitions by route ID in a map (matching `design-hygiene`'s alias-keyed collection rule) lets sparse user and project layers add or override individual routes cleanly while remaining `deep-merge`-compatible.
- **Hardcode forge URL parsing inside Clojure functions:** Prevents organizations with self-hosted GitLab/Forgejo instances or Git-backed docs sites from declaring routes without forking `citena`.

## Out-of-band capture trust boundary

- **Status:** Open (blocks `out-of-band-capture-and-fetch-plugin-protocol`).
- **Recommended default:** Keep `verify`, `drift`, `recover`, `compose`, `build`, `pairs`, `provenance`, and default `citena pin` 100% offline; expose explicit opt-in `citena capture` and `citena pin --url` shell commands that resolve a URL through `citena.routes` and invoke an allowlisted argv-only capture plugin configured strictly in Nix wrappers, CLI `--capture-cmd`, or `$XDG_CONFIG_HOME/citena/config.yaml` (never in project `citena.yaml`, `sources.yaml`, or `document.yaml`), reusing `citena.shell.synth-cmd`'s `ProcessBuilder` env scrubbing, explicit env/secret allowlisting, timeouts, and bounded stdout limits.
- **Drivers:** Checking out an untrusted repository and running `citena capture` or `citena pin --url` must never execute arbitrary binaries declared inside the repository's manifests.
  Separating capture plugins from offline verification preserves reproducible `nix flake check` sandboxes while letting human and agent workflows capture canonical Git blobs, API JSON, or last-resort HTML snapshots through one uniform UX.

### Alternatives Considered

- **Allow project `citena.yaml` to specify capture plugin executables:** Creates an immediate arbitrary-code-execution supply-chain vulnerability when inspecting untrusted repositories.
- **Embed live HTTP, `gh`, and `git` network clients directly in `citena` core:** Pollutes the pure core with TLS, OAuth/credential storage, proxy configuration, and forge rate-limiting state while hardcoding forge support.
- **Omit `citena capture` completely and leave fetching to ad-hoc shell scripts:** Forces every downstream consumer to reimplement URL routing, canonical witness shaping, `presentation_url` preservation, and `attestation` recording by hand.

## Authoring frontend ingestion protocol

- **Status:** Open (blocks `authoring-frontend-ingestion-seam`).
- **Recommended default:** Define a pure `citena.frontend/Frontend` protocol with `(lower-project [frontend raw-files opts] → citena.result {:sources :citations :ir :ledgers :watch :works :witnesses})`, refactor `citena.frontends.yaml-tree` to implement it as the built-in `:yaml-tree` frontend alongside `:manifests`, and accept `:frontend` / `:frontends` in `citena.api/load-project` (and custom Nix-wrapped Clojure CLIs) so future Hybrid A (`*.src.md`) and domain registries like `agent-harness-specs` (`harnesses/<h>/<domain>.yaml`) lower directly in memory with zero external `jq` or Babashka bridge scripts.
- **Drivers:** `citena.api/load-project` normalizes in-memory maps without filesystem I/O, yet hardcodes Hybrid B (`citena.frontends.yaml-tree`) and flat `sources.yaml` + `citations.yaml` loading.
  Generalizing ingestion into a small pure protocol matches `:leaf-handlers` and `:projectors`, keeps `citena` strictly domain-agnostic, and eliminates brittle file-generation glue in downstream Nix flakes.

### Alternatives Considered

- **External preprocessor executables invoked by `citena` before `load-project`:** Reintroduces subprocess bridge fragility, temporary file churn, and manifest-command trust boundaries for what is purely an in-memory data transformation.
- **Bake `agent-harness-specs` directory conventions into `citena` core:** Breaks `citena`'s skill- and domain-agnostic design boundary.

## Verification policy checks and non-pluggable invariants

- **Status:** Open (blocks `pure-verification-policy-checks-and-audit-gates`).
- **Recommended default:** Add a pure `:policy-checks` option to `citena.api/verify` accepting check functions `(fn [graph drift-report ledger-report opts] → [{:code :severity :message :path}])` (with optional `:details`, `:severity` in `:error | :warning | :info`, and immutable `:synth`, `:unused-witnesses`, `:config`, and `:strict?` in `opts`), compile built-in declarative `policy:` gates in `citena.yaml` (`require_public`, `min_attestation`, `forbid_unused_witnesses`) into the exact same check runner (unifying `--public-only` and unused-witness checks), scrub every emitted finding through `citena.privacy`, and include `:policy_findings` in `verify` JSON/human output with uniform exit-code rules (`:error` → exit `1`; `:warning` → exit `1` under `--strict`; `:info` → exit `0`).
- **Drivers:** Downstream repositories enforce domain-specific audit policies (such as requiring `min_attestation: ci_logged` on production capability claims or forbidding private witnesses in public releases) alongside `citena`'s built-in checks.
  Unifying built-in declarative gates and custom pure Clojure `:policy-checks` under one read-only post-verification hook prevents flag sprawl while guaranteeing policy code can never alter core hashing, drift statuses, privacy redaction, or DAG soundness.

### Alternatives Considered

- **Keep `--public-only`, unused-witness detection, and future attestation checks as separate imperative branches inside `citena.api/verify`:** Duplicates exit-code, `--strict`, redaction, and JSON formatting logic with every new audit rule.
- **Allow policy checks to return a modified `DriftReport` or suppress `quote-drift` failures:** Violates the settled non-pluggable core invariants by letting plugins silence genuine hash drift.
