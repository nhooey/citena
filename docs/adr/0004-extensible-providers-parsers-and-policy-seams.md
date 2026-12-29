# ADR 0004 — Extensible providers, parsers, and policy seams

- **Status:** Accepted.
- **Normative spec:** [`spec/SPEC.md`](../../spec/SPEC.md).

## 1. Non-pluggable core invariants

Four foundational verification subsystems remain strictly closed and non-pluggable across every extension seam (`citena.parser`, `citena.provider`, `citena.routes`, `citena.frontend`, and `citena.policy`):

- **Cryptographic and canonical hashing (`citena.hash`):** `SHA-256` digest computation, prose/verbatim whitespace normalization, and RFC 8785 JCS canonical JSON serialization are never overridable by providers, parsers, frontends, or policy plugins.
- **Drift classification truth table (`citena.drift/classification-table`):** the 4-state anchored truth table (`fresh`, `ambient-update`, `context-drift`, `quote-drift`) plus `:unanchored` classification is immutable; plugins supply canonical bytes or audit findings, never custom drift statuses.
- **Universal privacy redaction (`citena.privacy`):** every report, diff, provenance export, recovery proposal, and policy finding passes through `citena.privacy` unless `:show-private true` is explicitly granted.
- **Ancestry DAG integrity (`citena.graph`):** cycle detection, referential integrity across `works`/`sources`/`witnesses`/`nodes`, and closed Malli schema validation run unconditionally before any policy check or emitter.

- **Rejected — custom hash algorithms or custom drift statuses:** fractures `drift-report.schema.json`, breaks downstream tooling assumptions, and lets misconfigured plugins silently downgrade `quote-drift` to `fresh`.
- **Rejected — delegating privacy scrubbing to individual policy checks or providers:** invites leakage bugs whenever a third-party provider formats private file paths or excerpts inside diagnostic messages.

## 2. Cross-language parser transport: persistent stdio NDJSON vs. JDK 25 Panama FFM

`citena.parser/ContentParser` unifies built-in JVM backends (`commonmark-java`, `org.jsoup/jsoup`, JSON RFC 6901 + JCS, and CLI `output_scope`) behind one format-indexed, transport-agnostic protocol, while `citena.shell.parser-worker` uses a **persistent stdio NDJSON worker** (one long-lived child process per `citena` run streaming N documents over stdin/stdout with zero per-citation fork overhead, allowlisted strictly from Nix wrappers or `$XDG_CONFIG_HOME/citena/config.yaml`, never from project manifests) as the primary cross-language external parser transport.
This turns `tools/verify-pulldown-cmark-parity.rs` into a conformant Rust `markdown` parser plugin usable directly from Clojure without sacrificing process isolation, while leaving an optional JDK 25 Foreign Function & Memory API (`java.lang.foreign`, Panama FFM) `cdylib` adapter open to benchmark later using the [runtime packaging and benchmarking](0005-runtime-packaging-and-benchmarking.md) suite if IPC serialization ever becomes measurable.

| Dimension                               | Persistent stdio NDJSON worker (chosen default)                                                                           | JDK 25 Panama FFM (`java.lang.foreign` + Rust `cdylib`)                                                                                                                         |
| --------------------------------------- | ------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Startup and per-doc latency             | One ~1–3 ms process spawn per `citena` run; sub-millisecond NDJSON frame round-trip per document                          | Zero process spawn; sub-microsecond in-process `MemorySegment` call overhead                                                                                                    |
| Crash, OOM, and timeout isolation       | Full OS process isolation; `ProcessBuilder` enforces env scrubbing, killable timeouts, and stdout byte caps               | None: a native segfault, abort, or unhandled panic kills the JVM; timeouts require cooperative native cancellation                                                              |
| JDK 25 and Project Leyden AOT cache     | Standard `ProcessBuilder`; zero extra JVM flags during Leyden `-XX:AOTCacheOutput` / `-XX:AOTCache` runs                  | Supported in JDK 25 (JEP 454 + JEP 514/515), but requires `--enable-native-access=ALL-UNNAMED` on both training and production runs and cannot serialize live off-heap segments |
| GraalVM 25 `native-image` compatibility | Zero extra build configuration (`ProcessBuilder` works out of the box)                                                    | Requires `--enable-native-access=ALL-UNNAMED` plus build-time `RuntimeForeignAccess.registerForDowncall` registration for every C signature                                     |
| Cross-language and Phase 2 Rust reuse   | Language-agnostic wire protocol usable by Rust, Go, C, or Babashka plugins and directly reusable by Phase 2 Rust `citena` | JVM-specific C-ABI binding requiring an explicit C shim, manual memory-ownership free functions, and separate host glue outside JVM                                             |
| Nix packaging surface                   | Single allowlisted executable binary in `/nix/store/.../bin/...`                                                          | Platform-specific shared libraries (`.dylib` on `aarch64-darwin`, `.so` on `x86_64-linux`/`aarch64-linux`) plus loader path wiring                                              |

- **Rejected — JDK 25 Panama FFM as the sole external parser transport:** sacrifices process crash isolation, killable per-call timeouts, polyglot plugin simplicity, and Nix packaging ergonomics while forcing `--enable-native-access` and GraalVM downcall registration before IPC overhead is proven significant.
- **Rejected — one-shot subprocess per document (fork+exec per citation):** pays process startup on every citation in a registry with hundreds of claims, turning a fast verification pass into multi-second fork churn.
- **Rejected — JNI (`System.loadLibrary` + C headers):** obsolete boilerplate and brittle native compilation compared with JDK 25's finalized `java.lang.foreign` API while sharing every FFM safety drawback.

## 3. Canonical source providers, declarative descriptors, and orthogonal execution attestation

`citena.provider` and `src/citena/schema.clj` combine closed canonical witness variants (`git_blob`, `github_issue`, `github_pr`, `github_pr_comment`, `ci_run`, `code_experiment` alongside `git_span`, `web_doc`, `local_file`, `local_cli`, `experiment`, and `bibliographic`), an optional human-clickable `presentation_url` preserved solely for display/links (never scraped when a canonical provider exists), declarative YAML/JSON provider descriptors (`resources/citena/providers.yaml` plus user/project overrides mapping a provider name to canonical `format`, RFC 6901 JSON Pointer + JCS or Markdown/HTML container projection rules, and `presentation_url` template), and an in-process `:source-providers` map on `citena.api`.
Execution trust is modeled orthogonally via a closed `:citena/Attestation` schema attachable to execution-backed witnesses (`ci_run`, `code_experiment`, `experiment`, `local_cli`) with four ordered tiers:

- `ci_signed`: cryptographically attested CI execution (`run_url`, `workflow`, `commit`, `oidc_issuer` / `slsa_provenance_sha256`, optional `artifact_sha256`).
- `ci_logged`: publicly or internally logged CI job (`run_url`, `workflow`, `commit`, optional `job_name`).
- `local_reproducible`: pinned local reproduction (`repo`, `rev`, `env_lock_sha256`, `command`, `stdout_sha256`, optional `stderr_sha256`).
- `local_claimed`: self-reported local developer run (`observed_at`, optional `host_note`, `command`).

Pairing `attestation` with an optional `code_ref` (`source_id` referencing a `git_span` or `git_blob` witness, optionally pinning `rev` or anchor `hashes`) lets `citena.drift` and `citena.verify` cross-check the experiment's code revision offline against the mounted checkout and flag staleness whenever the experiment source code changes.

- **Rejected — open untyped `:citena/Witness` maps (`additionalProperties: true`):** forfeits typo detection and Draft 2020-12 static validation across downstream registries.
- **Rejected — Clojure-only `:source-providers` without declarative descriptors:** forces every downstream consumer or self-hosted forge user to write and compile Clojure code just to extract `.body` from a vendored issue JSON file.
- **Rejected — encoding attestation trust inside `witness.kind` or free-text `notes`:** explodes witness variants combinatorially or prevents declarative `min_attestation` policy gates from ranking tiers deterministically across Clojure and Rust.
- **Rejected — re-running experiment code during `citena verify` to detect staleness:** violates `citena`'s strictly offline, zero-execution verification guarantee.

## 4. Three-layer regex-free RFC 6570-style URL routing

`citena.routes` defines a closed, regex-free RFC 6570-inspired host and path segment template grammar merged across three `citena.defaults` layers:

1. **Shipped defaults (`resources/citena/routes.yaml`):** public forge projections (`github.com/{owner}/{repo}/blob/{ref}/{*path}` → `git_blob`, `raw.githubusercontent.com/{owner}/{repo}/{ref}/{*path}` → `git_blob`, `github.com/{owner}/{repo}/issues/{number}` → `github_issue`, `github.com/{owner}/{repo}/pull/{number}` → `github_pr`, `github.com/{owner}/{repo}/actions/runs/{run_id}` → `ci_run`, and lowest-precedence catch-all `schemes: [https, http]`, `host: "*"`, `path: "/{*rest}"` → `web_doc`).
2. **User / org config (`$XDG_CONFIG_HOME/citena/config.yaml` or Nix module):** self-hosted forges (GitHub Enterprise, GitLab, Forgejo), Buildkite, Jira, or Linear routes.
3. **Project config (`citena.yaml`):** repository-specific routes—including projecting rendered documentation sites (`docs.vendor.com/{*slug}`) straight to their canonical Git Markdown repository (`github.com/vendor/docs` `content/{slug}.md`), eliminating HTML scraping completely.

Alias-keyed route maps merge by route ID through `citena.defaults` (tagging each route with its origin layer) and resolve deterministically by `(layer_rank: project > user > shipped, exact_host > wildcard_host, longer_literal_path_prefix, fewer_wildcard_segments, stable route ID order)` so resolution is independent of map insertion order.

- **Rejected — regular expression URL matchers:** introduce ReDoS hazards, undecidable specificity ordering, and flavor divergence between `java.util.regex` and Rust `regex`.
- **Rejected — replacing a route vector on project override:** forces every project adding one docs-site route to copy and maintain all shipped forge routes instead of sparsely adding or overriding route IDs.
- **Rejected — hardcoding forge URL parsing inside Clojure functions:** prevents organizations with self-hosted GitLab/Forgejo instances or Git-backed docs sites from declaring routes without forking `citena`.

## 5. Out-of-band capture trust boundary

`verify`, `drift`, `recover`, `compose`, `build`, `pairs`, `provenance`, and default `citena pin` remain 100% offline.
Explicit opt-in `citena capture` and `citena pin --url` shell commands resolve a URL through `citena.routes` and invoke an allowlisted argv-only capture plugin configured strictly in Nix wrappers, CLI `--capture-cmd`, or `$XDG_CONFIG_HOME/citena/config.yaml` (never in project `citena.yaml`, `sources.yaml`, or `document.yaml`), reusing `citena.shell.synth-cmd`'s `ProcessBuilder` env scrubbing, explicit env/secret allowlisting, timeouts, and bounded stdout limits.

- **Rejected — allowing project `citena.yaml` to specify capture plugin executables:** creates an arbitrary-code-execution supply-chain vulnerability when inspecting untrusted repositories.
- **Rejected — embedding live HTTP, `gh`, and `git` network clients in `citena` core:** pollutes the pure core with TLS, OAuth/credential storage, proxy configuration, and forge rate-limiting state while hardcoding forge support.
- **Rejected — omitting `citena capture` in favor of ad-hoc shell scripts:** forces every downstream consumer to reimplement URL routing, canonical witness shaping, `presentation_url` preservation, and `attestation` recording by hand.

## 6. Pure `citena.frontend` ingestion seam

`citena.frontend/Frontend` defines a pure ingestion protocol `(lower-project [frontend raw-files opts] → citena.result {:sources :citations :ir :ledgers :watch :works :witnesses})`, with `citena.frontends.yaml-tree` refactored as the built-in `:yaml-tree` frontend alongside `:manifests`, and `:frontend` / `:frontends` accepted by `citena.api/load-project` so future Hybrid A (`*.src.md`) and downstream domain registries such as `agent-harness-specs` lower directly in memory with zero external `jq` or Babashka bridge scripts.

- **Rejected — external preprocessor executables invoked before `load-project`:** reintroduces subprocess bridge fragility, temporary file churn, and manifest-command trust boundaries for a pure in-memory data transformation.
- **Rejected — baking `agent-harness-specs` directory conventions into `citena` core:** violates `citena`'s skill- and domain-agnostic design boundary.

## 7. Unified `:policy-checks` and declarative `citena.yaml` audit gates

`citena.api/verify` accepts a pure `:policy-checks` option of functions `(fn [graph drift-report ledger-report opts] → [{:code :severity :message :path}])` (with optional `:details`, `:severity` in `:error | :warning | :info`, and immutable `:synth`, `:unused-witnesses`, `:config`, and `:strict?` in `opts`), compiles built-in declarative `policy:` gates in `citena.yaml` (`require_public`, `min_attestation`, `forbid_unused_witnesses`) into the exact same runner, scrubs every emitted finding through `citena.privacy`, and reports `:policy_findings` under uniform exit-code rules (`:error` → exit `1`; `:warning` → exit `1` under `--strict`; `:info` → exit `0`).

- **Rejected — keeping `--public-only`, unused-witness detection, and attestation checks as separate imperative branches inside `citena.api/verify`:** duplicates exit-code, `--strict`, redaction, and JSON formatting logic with every new audit rule.
- **Rejected — allowing policy checks to mutate `DriftReport` or suppress `quote-drift` failures:** violates the non-pluggable core invariants by letting plugins silence genuine hash drift.
