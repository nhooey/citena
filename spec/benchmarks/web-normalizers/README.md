# Noisy engineering web-doc normalizer benchmark

Offline, MIT-licensed engineering documentation benchmark comparing `builtin:jsoup` (unscoped `body` and explicit CSS-excluded containers) against opt-in `cmd:rs-trafilatura` across five documentation families.

## Corpus structure

Each family under `corpus/` pairs a baseline HTML5 document (`baseline.html`) with a noise-only revision (`noise.html`) and a semantic-mutation revision (`semantic.html`):

| Family directory                                                          | Documentation family              | Noise-only mutations                                                                                                                                 | Semantic mutations                                                                                           |
| ------------------------------------------------------------------------- | --------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------ |
| [`01-go-dev`](corpus/01-go-dev/baseline.html)                             | `go.dev` style/release pages      | Header nav, survey banner, script/noscript, sidebar TOC, breadcrumbs, `.PageMeta`, feedback aside, copyright bump, wrapper `<div>`s                  | `MUST` → `MUST NOT`, `-race -count=1` → `-short -count=0`, table cell, Go `t.Setenv` code                    |
| [`02-clojure-org`](corpus/02-clojure-org/baseline.html)                   | `clojure.org` reference guides    | Topnav, announcement banner, script/noscript, sidebar index, TOC, `.clj-meta`, edit footer, copyright bump, wrapper `<div>`s                         | `MUST` → `MUST NOT`, `-M:test:dev` → `-X:test:dev`, `:extra-deps` table cell, `deps.edn` code                |
| [`03-ietf-mdn-spec`](corpus/03-ietf-mdn-spec/baseline.html)               | IETF RFC / MDN web specifications | Top nav, promo banner, telemetry script, sidebar, breadcrumbs, TOC, `.mdn-metadata`, copyright bump, wrapper `<div>`s                                | `MUST` → `MUST NOT`, `--fail-with-body` → `--silent`, `Weak comparison` table cell, HTTP response code       |
| [`04-vendor-harness-docs`](corpus/04-vendor-harness-docs/baseline.html)   | Coding-agent vendor harness docs  | Navbar version badge, banner, analytics script, sidebar tree, breadcrumbs, page outline, pagination, copyright bump, wrapper `<div>`s                | `MUST NOT` → `MUST`, `--sandbox=strict` → `--sandbox=permissive`, exit-code `2` table cell, JSON hook config |
| [`05-github-discussion-pr`](corpus/05-github-discussion-pr/baseline.html) | GitHub discussion/PR HTML views   | Repo nav counters, flash banner, tracking script, `.gh-header-meta`, `.ReactionBar`, sidebar reviewers/labels/participants, footer, wrapper `<div>`s | `MUST` → `MUST NOT`, `--strict` → `--no-strict`, policy gate table cell, bash verification snippet           |

## Measured summary

All accuracy, survival, churn, recall, and preservation metrics are deterministically serialized in [`citena/snapshots/benchmark-report.json`](citena/snapshots/benchmark-report.json) and dogfooded through [`citena/sources.yaml`](citena/sources.yaml), [`citena/citations.yaml`](citena/citations.yaml), and [`citena/ledger.yaml`](citena/ledger.yaml).

| Strategy             | Normalizer           | Noise quote survival | Noise strict `:fresh` | False-positive doc churn | Semantic-drift recall | Code preservation | Table preservation | Reference median / p95 ms |
| -------------------- | -------------------- | -------------------- | --------------------- | ------------------------ | --------------------- | ----------------- | ------------------ | ------------------------- |
| `jsoup_css_excluded` | `builtin:jsoup`      | `20/20` (`100%`)     | `20/20` (`100%`)      | `0/5` (`0%`)             | `20/20` (`100%`)      | `14/14` (`100%`)  | `24/24` (`100%`)   | `0.83 / 0.96`             |
| `jsoup_unscoped`     | `builtin:jsoup`      | `20/20` (`100%`)     | `0/20` (`0%`)         | `5/5` (`100%`)           | `20/20` (`100%`)      | `14/14` (`100%`)  | `24/24` (`100%`)   | `0.80 / 1.02`             |
| `rs_trafilatura`     | `cmd:rs-trafilatura` | `20/20` (`100%`)     | `16/20` (`80%`)       | `1/5` (`20%`)            | `20/20` (`100%`)      | `14/14` (`100%`)  | `24/24` (`100%`)   | `13.13 / 14.25`           |

`builtin:jsoup` remains the Phase-1 default for `text/html` because CSS-excluded `builtin:jsoup` achieves `0%` document-level outer churn, `100%` semantic-drift recall, `100%` code/table fidelity, and sub-millisecond in-process latency inside `citena-graal`.
Opt-in `cmd:rs-trafilatura` reduces unscoped outer-churn false positives from `5/5` (`100%`) down to `1/5` (`20%`, leaking `.mdn-metadata` in `03-ietf-mdn-spec`) with zero per-site CSS rules while retaining `100%` semantic-drift recall and `100%` code/table fidelity.

## Running offline verification

```bash
clojure -M tools/bench-web-normalizers.clj --check
citena verify --project spec/benchmarks/web-normalizers/citena --strict --public-only
```
