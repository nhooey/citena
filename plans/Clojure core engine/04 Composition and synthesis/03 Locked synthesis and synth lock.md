---
state: implemented
needs:
  - deterministic-tree-assembly-and-heading-rebasing
touches:
  - src/citena/synth.clj
  - src/citena/schema.clj
  - schemas/
  - test/citena/synth_test.clj
---

# Locked synthesis and synth lock

## Observed state

No FOD-style synthesis lock verifier, RFC 8785 JCS input/prompt hasher, or pluggable synthesis runner seam exists in `src/citena/`.

## Desired state

- `src/citena/synth.clj` registers the `synth.lock.json` schema in `citena.schema` and implements hybrid-determinism synthesis nodes as Fixed-Output Derivations verified strictly offline:
  - Computes canonical SHA-256 digests (`citena.hash/sha256-canonical-json`, RFC 8785 JCS) over each `synthesize` node's ordered deterministic child outputs (`input_hash`), prompt template (`prompt_hash`), and model/parameter config (`config_hash`).
  - Matches each node against committed `synth.lock.json` entries and verifies `output_hash` matches the locked `output` bytes, classifying every synthesis node as `:fresh`, `:stale-inputs`, `:stale-prompt`, `:stale-config`, `:missing-lock`, or `:corrupt-output`.
  - Applies `citena.privacy` guards so private `local_file` paths and raw copyrighted inputs never leak into committed `synth.lock.json` metadata.
  - Resolves `:fresh` locked outputs directly into the assembled tree during offline `build` and `verify` with zero network calls.
  - Exposes `plan-synthesis` (listing stale/missing nodes with unified input diffs) and `run-synthesis` accepting an injected runner adapter `(fn [{:keys [node-id inputs prompt model params]}] ...)` so out-of-band `citena synth` updates `synth.lock.json` deterministically while core tests use pure fake adapters.
- `test/citena/synth_test.clj` verifies RFC 8785 JCS hash stability across map key orders and numeric representations, private-witness redaction, all stale/corrupt failure modes, offline zero-network verification, and deterministic `synth.lock.json` regeneration with fake adapters.

## Transition

- Implement RFC 8785 JCS synthesis hashing, `citena.privacy` guards, lock verification, and the pluggable runner seam in `src/citena/synth.clj`.
- Register `synth.lock.json` in `citena.schema` and update exported offline Draft 2020-12 schemas.
- Add unit and property tests in `test/citena/synth_test.clj` covering key-order invariance, stale input/prompt/config detection, privacy redaction, and fake-adapter lock updates.
