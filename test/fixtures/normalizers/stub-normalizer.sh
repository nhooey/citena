#!/usr/bin/env sh
set -eu

mode="ok"
req_dump=""
env_dump=""
normalizer_id="cmd:stub-norm"
canonical_text="Stub normalized canonical body."

while [ "$#" -gt 0 ]; do
  case "$1" in
  --mode)
    mode="$2"
    shift 2
    ;;
  --req-dump)
    req_dump="$2"
    shift 2
    ;;
  --env-dump)
    env_dump="$2"
    shift 2
    ;;
  --id)
    normalizer_id="$2"
    shift 2
    ;;
  --text)
    canonical_text="$2"
    shift 2
    ;;
  *)
    shift
    ;;
  esac
done

if [ -n "$req_dump" ]; then
  cat >"$req_dump"
else
  cat >/dev/null
fi

if [ -n "$env_dump" ]; then
  printf 'SECRET=%s\nALLOWED=%s\n' "${UNRELATED_SECRET:-}" "${CITENA_NORM_TEST_VAR:-}" >"$env_dump"
fi

case "$mode" in
ok)
  sha="sha256:6b2e90f8c1d7e8d8b7d4b37466725a79573f33e79b22179d9f6f8360b4ef60f5"
  printf '{"canonical_text":"%s","envelopes":[{"kind":"css","selector":{"type":"CssSelector","value":"main > article"},"text":"%s","exact_sha256":"%s","norm_sha256":"%s","byte_start":0,"byte_end":31}],"doc_hash":"%s","metadata":{"title":"Stub Title","normalizer_id":"%s","normalizer_version":"0.1.0-stub","quality_score":0.95}}\n' \
    "$canonical_text" "$canonical_text" "$sha" "$sha" "$sha" "$normalizer_id"
  ;;
timeout)
  sleep 5 &
  wait
  ;;
overflow)
  i=0
  while [ "$i" -lt 256 ]; do
    printf 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
    i=$((i + 1))
  done
  ;;
bad-json)
  printf 'not-valid-json'
  ;;
bad-output)
  printf '{"canonical_text":"missing fields"}\n'
  ;;
fail)
  printf 'stub normalizer deliberate failure\n' >&2
  exit 7
  ;;
*)
  printf 'unknown stub mode: %s\n' "$mode" >&2
  exit 2
  ;;
esac
