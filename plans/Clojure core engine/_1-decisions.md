# Decisions and alternatives considered

This document records the core architectural trade-offs and live-researched prior-art selections for [Clojure core engine](_0-overview.md).

## 1. Implementation language: Clojure (JVM) first, native Rust later

| Option | Strengths | Constraint that decides it |
| --- | --- | --- |
| **Clojure (JVM) + `clj-nix` (chosen for Phase 1)** | Instant REPL iteration across `citena`, `agent-skills-citena`, and `agent-harness-specs`; native data orientation for evolving IR trees and Malli schemas; direct JVM library access (`commonmark-java`, `snakeyaml-engine`, RFC 8785 JCS, `diff-match-patch`, `java-diff-utils`). | Higher cold startup on plain JVM and JRE closure weight until Leyden/GraalVM optimization or the planned native rewrite recorded in [Native Rust port](../Native%20Rust%20port/_0-overview.md). |
| **Rust (target for Phase 2)** | `<10 ms` native binary, tiny closure, cross-language FFI (C ABI / PyO3 / WASM), first-class `tree-sitter` and `pulldown-cmark`, compile-time exhaustive `match`. | Slower compile/borrow-checker iteration while authoring formats, IR shapes, and client seams are still fluid across three repositories; deferring code-form anchoring lets the spec stabilize first behind a shared conformance suite. |
| **OCaml** | `<10 ms` native binary, fast `dune` builds, native UTF-8 byte offsets (`cmarkit`), algebraic types that port almost 1:1 to Rust. | Forces either an OCaml client stack or CLI-only integration with Clojure skill tooling, and still requires C-stub glue for `tree-sitter` later. |
| **Haskell** | Type-enforced purity and `autodocodec` single-source JSON/YAML/Schema codecs. | Heavy GHC Nix closures, slower macOS builds, line/col-only `commonmark-hs` source positions, and high FFI maintenance cost for `tree-sitter`. |
| **Babashka for core (rejected)** | `~20 ms` native startup with built-in `clj-yaml`, `cheshire`, and `babashka.cli`. | Live verification on `bb v1.13.229` confirmed `nextjournal.markdown` strips source spans, `org.commonmark.parser.Parser` is absent, and `malli`/`charred`/`snakeyaml-engine` are unavailable without JVM deps; `bb` is used strictly for standalone `tools/` scripts instead. |

To keep this language choice strictly ephemeral (per `ideal-then-compromise`), every spreading artifact—YAML 1.2 manifests, `PROVENANCE.json`, `synth.lock.json`, offline Draft 2020-12 JSON Schemas, UTF-8 byte hashing, and `spec/fixtures/`—is language-agnostic from commit one.

## 2. Prior-art reuse map (zero bespoke infrastructure)

Following the 5-tier reuse ladder (`native/built-in -> local/estate -> shared unit -> third-party -> bespoke last resort`), every solved subsystem reuses maintained upstream libraries rather than custom implementations:

| Subsystem | Prior art selected | What it replaces |
| --- | --- | --- |
| **Markdown AST + source spans** | `org.commonmark/commonmark` (`>= 0.24.0`, `SourceSpan.getInputIndex()`) + GFM tables and strikethrough extensions | Regex Markdown splitting or custom parsers |
| **YAML 1.2 Core Schema** | `org.snakeyaml/snakeyaml-engine` behind `citena.yaml` | SnakeYAML 1.1 (`clj-yaml`), which coerces ISO dates to `java.util.Date`, coerces `on`/`no` to booleans, emits `LazySeq`, and permits aliases by default |
| **JSON & RFC 8785 canonical JSON** | `cheshire/cheshire` plus `io.github.erdtman/java-json-canonicalization` (RFC 8785 JCS, matching Rust `serde_json_canonicalizer`) | Unsorted map serialization or ad-hoc key-sorting that diverges on float/Unicode formatting across JVM and Rust |
| **Schemas & Draft 2020-12 validation** | `metosin/malli` (`#/$defs/` + `$schema` normalization) validated offline by `check-jsonschema` and `com.networknt/json-schema-validator` | Hand-maintained parallel JSON Schema files or unvalidated Draft-07 exports |
| **Unified diffs & Hypothes.is recovery** | `io.github.java-diff-utils/java-diff-utils` and `org.bitbucket.cowwoc/diff-match-patch` (Bitap `match_main`) | Custom Myers diff or mismatched edit-distance heuristics |
| **CLI parsing** | `babashka/cli` with static AOT-safe dispatch | Ad-hoc `args` parsing or GraalVM-incompatible `requiring-resolve` |
| **REPL & editor tooling** | `nrepl/nrepl`, `cider/cider-nrepl`, `com.bhauman/rebel-readline` | Custom REPL launchers |
| **Tests, property tests, profiling** | `lambdaisland/kaocha`, `:kaocha.plugin/profiling`, `lambdaisland/kaocha-junit-xml`, `org.clojure/test.check` | Bespoke test runners or manual timing scripts |
| **Packaging & formatting** | `jlesquembre/clj-nix` (`mkCljApp` with `jdkRunner = pinnedJdk`), `numtide/devshell`, `numtide/treefmt-nix` (`programs.rumdl-check`), `github:nhooey/document-skills#markdown-sentence-per-line` | Hand-written Nix/jar scripts |
| **Benchmarking & history (sibling plan)** | `hyperfine`, `nix-fast-build --result-file`, `nix eval --eval-profiler flamegraph`, `nix path-info -Sh`, `kaihowl/git-perf` (packaged from pinned `git-perf-src` via `buildRustPackage`) | Ad-hoc `time` loops, bespoke stat databases, or mandatory SaaS servers |

## 3. Canonical cross-language Markdown container slicing

`commonmark-java` emits per-line `SourceSpan`s (indexed in UTF-16 `char` code units via `getInputIndex()`, excluding trailing `\n`/`\r\n`, and producing disjoint spans inside `BlockQuote`/`ListItem`), whereas Rust `pulldown-cmark` `into_offset_iter()` yields contiguous UTF-8 byte `Range<usize>` slices that commonly include trailing newlines and blank separators.
To guarantee identical SHA-256 hashes across Clojure and Rust:

- **UTF-8 byte normalization:** `citena.markdown.commonmark` builds a UTF-16-to-UTF-8 byte offset table once per document and slices raw UTF-8 document bytes.
- **Canonical trimmed container bytes:** every container slice trims trailing `\r`/`\n` and trailing inter-section blank separator lines, and inner blocks nested inside `blockquote` or `list_item` strip one canonical outer quote/list prefix per line consistently across parsers; `spec/SPEC.md` specifies exact heading slugification, Setext-to-ATX rebasing above H2, and a normative AST plain-text walker for `rendered_text`.
- **Container-kind-aware `container_norm_sha256`:** prose containers (`heading_section`, `paragraph`, `list_item`, `blockquote`) normalize CRLF to LF and fold single soft line breaks and inline whitespace runs so paragraph rewrapping stays `rewrap-only`; line-sensitive containers (`fenced_code`, `table`) normalize line endings and trailing per-line spaces without folding newlines.
- **Early Rust parity verification:** `05/03` includes a minimal Rust `pulldown-cmark` parity test over the edge-case fixtures before freezing `spec/fixtures/`.

## 4. Sub-line border matching semantics: explicit `raw_markdown` vs `rendered_text`

Matching border selectors solely on raw Markdown bytes preserves inline formatting (`**bold**`, `` `code` ``, links) during `transclude`, while matching solely on rendered plain text tolerates cosmetic Markdown syntax edits (`*em*` vs `_em_`) at the cost of losing formatting on transclusion.
`citena` makes `match_mode` explicit on span selectors (`raw_markdown` default for verbatim `transclude`; `rendered_text` optional for semantic `cite`/`diverge`).

## 5. Unified canonical schema across `citena`, `agent-skills-citena`, and `agent-harness-specs`

Rather than maintaining incompatible closed schemas or lossy adapters across the three repositories, `citena.schema` defines one shared contract:

- **Hash keys:** `file_sha256`, `container_exact_sha256`, `container_norm_sha256` (optional for non-Markdown containers), and `quote_sha256` (all `sha256:<lowercase-hex>`).
- **Optional `Work` and `sources.yaml` overlays:** `work_id` is optional on `Witness`, and claim-level `citations` may reference a named entry in a shared `sources.yaml` catalog via `source_id` plus per-claim `path`, `container`, `span`, and `hashes` overlays.
- **Container anchors:** Markdown AST containers (`heading_section`, `paragraph`, `list_item`, `blockquote`, `fenced_code`, `table`), Phase 2 `code_form` (`symbol`), and an explicit Phase 1 `line_range` fallback (emitting a soft warning during `verify`/`drift` so `agent-harness-specs` non-Markdown citations verify cleanly before `tree-sitter` lands).
- **Verification statuses and ledgers:** 4-state `verification_status` (`verified`, `partial`, `unverified`, `unsupported`), base observation ledger (`observed_at`, `outcome` in `confirmed | changed | inconclusive`, `artifact_hashes`, optional `max_age_days`, optional `release_range` with `since`/`changed_in`/`differs_in`/`fails_in`, plus caller-typed `:details`), and deterministic `:as-of` clock injection.
- **Dual-audience reasons and node names:** `reasons` is always a vector of `{:audience :maintainer|:agent :text "..."}`, citation fields are always `citations`, and observation leaves are always `observation`.

## 6. Authoring frontends: Hybrid B first, Hybrid A deferred

Standard CommonMark (`commonmark-java`) does not parse Pandoc/PHP-Extra `{#node-id}` block attributes; implementing Hybrid A (`*.src.md` + `{#node-id}` + sidecar YAML) in Phase 1 would require building a bespoke attribute/slot grammar before real pilots validate authoring ergonomics.
Phase 1 implements **Hybrid B** (YAML rule tree + Markdown micro-template bodies with `{{ref:id}}` slots, matching `agent-skills-citena`'s original MVP scope) lowering into `citena.ir`; Hybrid A can be added later as an alternative frontend with an explicit EBNF if real skill/spec authoring warrants it.

## 7. Non-blocking runtime matrix and `git-perf` packaging

Alternative runtime variants (`TieredStopAtLevel=1`, `customJdk`, JDK 25 Leyden AOT cache, and optional GraalVM `native-image` gated off `x86_64-darwin` since GraalVM 25 dropped Intel macOS), `hyperfine`/`nix-fast-build` benchmarking, and `kaihowl/git-perf` historical tracking live in the non-blocking sibling plan [Runtime packaging and benchmarking](../Runtime%20packaging%20and%20benchmarking/_0-overview.md) rather than gating `Clojure core engine/goal`.
Redundant classic AppCDS (superseded by JDK 25 Leyden) and dated `criterium` (nanosecond loop micro-benchmarks unrelated to CLI startup) are omitted, and `kaihowl/git-perf` is packaged explicitly via a pinned `git-perf-src` flake input + `pkgs.rustPlatform.buildRustPackage` because `pkgs.git-perf` does not exist in `nixpkgs`.

## 8. Extension seams for `agent-skills-citena` and downstream clients

`citena.api` keeps domain-specific concepts out of core via explicit, typed extension hooks:

- **`:leaf-handlers`:** maps custom leaf kinds (such as `linter_rule`) to `{:schema MalliSchema :render-markdown (fn [node ctx] string-or-nil)}` so `citena.compose` renders projected Markdown inline and collapses empty parent headings accurately when `:render-markdown` returns `nil`.
- **`:node-classifier`:** `(fn [node ctx] {:disposition :included|:omitted :reason {:audience :maintainer :text "..."}})` (or `nil` to keep existing disposition), letting model-tier profiles prune rules while recording profile-specific omission rationale.
- **`:primary-output`:** `{:path "SKILL.md" :transform (fn [md resolved-ctx] md)}` (or `:emit-primary? false` with exposed `citena.emit.markdown/render`) so clients prepend YAML frontmatter or emit multi-profile layouts (`profiles/<profile>/SKILL.md`) without hitting duplicate-path collisions.
- **Universal privacy redaction (`citena.privacy`):** redacts private `local_file` paths and copyrighted excerpts uniformly across `PROVENANCE.json`, `RATIONALE.md`, `pairs`, `drift` diffs, `verify` JSON, and `synth.lock.json` unless `--show-private` is passed interactively.
