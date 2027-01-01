# CommonMark Normalizer Conformance

Keep Markdown container extraction deterministic across LF and CRLF inputs with café accents, 日本語テスト CJK text, and 🚀launch🚀 emoji.

## Code and Tables

```clojure
(defn digest [s]
  {:sha256 s})
```

| Field | Requirement |
| --- | --- |
| canonical_text | LF-normalized UTF-8 |
| doc_hash | sha256 over canonical_text |
