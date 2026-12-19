---
state: implemented
needs:
  - ancestry-graph-and-provenance-queries
  - dispositions-and-observation-ledgers
---

# Ancestry and rationale

## Observed state

No canonical `Work`/`Witness`/`sources.yaml` graph engine, universal private-witness redactor, provenance query API, disposition/dual-reason classifier, or 3-state observation ledger validator exists in `src/citena/`.

## Non-goals

- Executing live external commands or `tmux` probes to generate observation ledgers is out of scope for the pure core (`agent-harness-specs` and out-of-band runners produce ledgers; `citena` validates and projects them offline).
- Skill-specific ablation runners (`pass^k`) and model-tier profile catalogs (`frontier`, `small`, `legacy`) belong to `agent-skills-citena`; `citena` provides the generic `:node-classifier` seam and ledger staleness primitives.

## Rabbit holes

> [!WARNING]
> Enforce universal private-witness redaction (`citena.privacy`) across every emitted artifact and report (`PROVENANCE.json`, `RATIONALE.md`, `pairs`, `drift` diffs, `verify` JSON, and `synth.lock.json`) and never leak `maintainer` reasons or `omitted`/`rejected`/`superseded` items into primary emitted output.

- Do not require a canonical `Work` record on every witness; allow standalone witnesses and `sources.yaml` `source_id` catalogs so `agent-harness-specs` validates cleanly without synthetic FRBR wrappers.
- Do not call wall-clock time (`System/currentTimeMillis` or `Instant/now`) inside `citena.ledger`; accept an explicit `:as-of` ISO-8601 instant (default `nil`, skipping age checks unless provided) so `nix flake check` stays 100% deterministic.

## Subsystem contract

`03 Ancestry and rationale` runs in parallel with Domain `02` after `01 Foundation` and splits into two pure modules: graph validation, privacy redaction, and provenance queries (`citena.graph` + `citena.privacy`), followed by disposition classification, dual-audience reason partitioning, and 3-state observation ledger evaluation (`citena.rationale` + `citena.ledger`).

## Desired state

- `citena.graph` validates optional `Work` links, `sources.yaml` `source_id` overlays, `traces_to` DAGs (cycles, dangling references), and 4-state `verification_status` rules (`verified`, `partial`, `unverified`, `unsupported`), exposing `author-clusters`, `first-party-frontier`, `blast-radius`, and `claim-source-pairs`.
- `citena.privacy` provides a single witness-redaction policy stripping private `local_file` filesystem paths and copyrighted excerpts from all public artifacts and reports unless interactive `--show-private` is enabled.
- `citena.rationale` partitions items by `disposition` plus an optional structured `:node-classifier`, splitting vector `reasons` (`{:audience :maintainer|:agent :text str}`) cleanly.
- `citena.ledger` evaluates unified 3-state observation ledgers (`observed_at`, `outcome`, `artifact_hashes`, `max_age_days`, `release_range`, and caller `:details` extensions) offline using deterministic `:as-of` clock injection.

### Check

- Unit and `test.check` tests verify DAG cycle detection, optional `work_id`, `sources.yaml` overlay resolution, 4-state `verification_status` (including `unsupported`), universal private-witness redaction, `:node-classifier` omission rationale, zero `maintainer`-reason leakage, and deterministic `:as-of` ledger staleness checks.
