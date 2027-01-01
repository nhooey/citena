use base64::Engine;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use rs_trafilatura::{Options, extract_with_options};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use unicode_normalization::UnicodeNormalization;

use crate::envelopes::{NormalizerEnvelope, extract_envelopes, normalize_line_endings, sha256_str};

pub const NORMALIZER_ID: &str = "cmd:rs-trafilatura";
pub const NORMALIZER_VERSION: &str = "0.1.0+rs-trafilatura-0.2.2";
pub const DEFAULT_MAX_FILE_BYTES: usize = 16 * 1024 * 1024;
pub const PROTOCOL_VERSION: u64 = 1;

#[derive(Debug, Clone, Deserialize, Default)]
pub struct NormalizerConfig {
    #[serde(default)]
    #[allow(dead_code)]
    pub css_exclude: Option<Vec<String>>,
    #[serde(default)]
    #[allow(dead_code)]
    pub css_selector: Option<String>,
    #[serde(default)]
    #[allow(dead_code)]
    pub output_scope: Option<Value>,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub max_file_bytes: Option<usize>,
    #[serde(default)]
    #[allow(dead_code)]
    pub max_ast_nodes: Option<usize>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct NormalizerRequest {
    pub protocol_version: u64,
    #[serde(default)]
    #[allow(dead_code)]
    pub normalizer_id: Option<String>,
    pub media_type: String,
    #[serde(default)]
    pub raw_utf8: Option<String>,
    #[serde(default)]
    pub raw_bytes_base64: Option<String>,
    #[serde(default)]
    pub config: Option<NormalizerConfig>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct NormalizerMetadata {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub authors: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub version_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub version_date: Option<String>,
    pub normalizer_id: String,
    pub normalizer_version: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub quality_score: Option<f64>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct NormalizerOutput {
    pub canonical_text: String,
    pub envelopes: Vec<NormalizerEnvelope>,
    pub doc_hash: String,
    pub metadata: NormalizerMetadata,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Diagnostic {
    pub code: &'static str,
    pub message: String,
}

impl Diagnostic {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }

    pub fn to_single_line_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|_| {
            "{\"code\":\"normalizer/internal\",\"message\":\"failed to serialize diagnostic\"}"
                .to_string()
        })
    }
}

fn canonicalize_media_type(raw: &str) -> String {
    let base = raw.split(';').next().unwrap_or("");
    base.trim().to_ascii_lowercase()
}

fn is_supported_media_type(mt: &str) -> bool {
    matches!(mt, "text/html" | "application/xhtml+xml")
}

fn is_iso8601(s: &str) -> bool {
    let bytes = s.as_bytes();
    if bytes.len() < 10 {
        return false;
    }
    let digits = |idxs: &[usize]| {
        idxs.iter()
            .all(|&i| bytes.get(i).is_some_and(u8::is_ascii_digit))
    };
    if !digits(&[0, 1, 2, 3, 5, 6, 8, 9]) || bytes[4] != b'-' || bytes[7] != b'-' {
        return false;
    }
    if bytes.len() == 10 {
        return true;
    }
    if bytes.len() < 20 || bytes[10] != b'T' || bytes[13] != b':' || bytes[16] != b':' {
        return false;
    }
    if !digits(&[11, 12, 14, 15, 17, 18]) {
        return false;
    }
    let mut pos = 19;
    if bytes.get(pos) == Some(&b'.') {
        pos += 1;
        let frac_start = pos;
        while bytes.get(pos).is_some_and(u8::is_ascii_digit) {
            pos += 1;
        }
        if pos == frac_start {
            return false;
        }
    }
    match bytes.get(pos) {
        Some(&b'Z') => pos + 1 == bytes.len(),
        Some(&b'+') | Some(&b'-') => {
            pos + 6 == bytes.len()
                && digits(&[pos + 1, pos + 2, pos + 4, pos + 5])
                && bytes[pos + 3] == b':'
        }
        _ => false,
    }
}

fn clean_optional_string(raw: Option<String>) -> Option<String> {
    raw.and_then(|s| {
        let trimmed: String = normalize_line_endings(&s).nfc().collect::<String>();
        let trimmed = trimmed.trim().to_string();
        if trimmed.is_empty() {
            None
        } else {
            Some(trimmed)
        }
    })
}

fn parse_authors(raw: Option<String>) -> Option<Vec<String>> {
    let text = clean_optional_string(raw)?;
    let mut out = Vec::new();
    for part in text.split(';') {
        let trimmed = part.trim();
        if !trimmed.is_empty() && !out.iter().any(|a| a == trimmed) {
            out.push(trimmed.to_string());
        }
    }
    if out.is_empty() { None } else { Some(out) }
}

fn normalize_quality_score(raw: f64) -> Option<f64> {
    if !raw.is_finite() {
        return None;
    }
    let clamped = raw.clamp(0.0, 1.0);
    Some((clamped * 1_000_000.0).round() / 1_000_000.0)
}

fn decode_request_html(
    req: &NormalizerRequest,
    max_file_bytes: usize,
) -> Result<String, Diagnostic> {
    if max_file_bytes == 0 {
        return Err(Diagnostic::new(
            "normalizer/invalid-config",
            "config.max_file_bytes must be a positive integer",
        ));
    }

    match (&req.raw_utf8, &req.raw_bytes_base64) {
        (Some(utf8), None) => {
            if utf8.len() > max_file_bytes {
                return Err(Diagnostic::new(
                    "normalizer/file-too-large",
                    format!(
                        "Input length {} exceeds max_file_bytes limit of {}",
                        utf8.len(),
                        max_file_bytes
                    ),
                ));
            }
            Ok(utf8.clone())
        }
        (None, Some(b64)) => {
            let decoded = BASE64_STANDARD.decode(b64.as_bytes()).map_err(|err| {
                Diagnostic::new(
                    "normalizer/invalid-base64",
                    format!("raw_bytes_base64 is not valid RFC 4648 base64: {}", err),
                )
            })?;
            if decoded.len() > max_file_bytes {
                return Err(Diagnostic::new(
                    "normalizer/file-too-large",
                    format!(
                        "Decoded input length {} exceeds max_file_bytes limit of {}",
                        decoded.len(),
                        max_file_bytes
                    ),
                ));
            }
            String::from_utf8(decoded).map_err(|err| {
                Diagnostic::new(
                    "normalizer/invalid-utf8",
                    format!("Input bytes are not valid UTF-8: {}", err),
                )
            })
        }
        (Some(_), Some(_)) | (None, None) => Err(Diagnostic::new(
            "normalizer/invalid-request",
            "Request must specify exactly one of raw_utf8 or raw_bytes_base64",
        )),
    }
}

pub fn normalize_request(req: &NormalizerRequest) -> Result<NormalizerOutput, Diagnostic> {
    if req.protocol_version != PROTOCOL_VERSION {
        return Err(Diagnostic::new(
            "normalizer/unsupported-protocol",
            format!(
                "Unsupported protocol_version {}; expected {}",
                req.protocol_version, PROTOCOL_VERSION
            ),
        ));
    }

    let media_type = canonicalize_media_type(&req.media_type);
    if !is_supported_media_type(&media_type) {
        return Err(Diagnostic::new(
            "normalizer/unsupported-media-type",
            format!(
                "Normalizer {} does not support media_type {:?}",
                NORMALIZER_ID, media_type
            ),
        ));
    }

    let cfg = req.config.as_ref();
    let max_file_bytes = cfg
        .and_then(|c| c.max_file_bytes)
        .unwrap_or(DEFAULT_MAX_FILE_BYTES);
    let raw_html = decode_request_html(req, max_file_bytes)?;
    let normalized_html = normalize_line_endings(&raw_html);

    let options = Options {
        include_tables: true,
        output_markdown: true,
        url: cfg.and_then(|c| c.url.clone()),
        ..Options::default()
    };

    let extracted = extract_with_options(&normalized_html, &options).map_err(|err| {
        Diagnostic::new(
            "normalizer/extraction-failed",
            format!("rs-trafilatura extraction failed: {}", err),
        )
    })?;

    let primary_text = extracted
        .content_markdown
        .as_deref()
        .filter(|md| !md.trim().is_empty())
        .unwrap_or(extracted.content_text.as_str());

    let lf_text = normalize_line_endings(primary_text);
    let canonical_text: String = lf_text.trim().nfc().collect();

    if canonical_text.trim().is_empty() {
        return Err(Diagnostic::new(
            "normalizer/empty-extraction",
            "rs-trafilatura extraction produced empty canonical_text",
        ));
    }

    let envelopes = extract_envelopes(&canonical_text);
    let doc_hash = sha256_str(&canonical_text);

    let version_date = extracted
        .metadata
        .date
        .map(|dt| dt.to_rfc3339())
        .filter(|s| is_iso8601(s));

    let metadata = NormalizerMetadata {
        title: clean_optional_string(extracted.metadata.title),
        authors: parse_authors(extracted.metadata.author),
        version_url: None,
        version_date,
        normalizer_id: NORMALIZER_ID.to_string(),
        normalizer_version: NORMALIZER_VERSION.to_string(),
        quality_score: normalize_quality_score(extracted.extraction_quality),
    };

    Ok(NormalizerOutput {
        canonical_text,
        envelopes,
        doc_hash,
        metadata,
    })
}

pub fn process_request_bytes(stdin_bytes: &[u8]) -> Result<String, Diagnostic> {
    let stdin_str = std::str::from_utf8(stdin_bytes).map_err(|err| {
        Diagnostic::new(
            "normalizer/invalid-utf8",
            format!("Request stdin is not valid UTF-8: {}", err),
        )
    })?;

    let req: NormalizerRequest = serde_json::from_str(stdin_str).map_err(|err| {
        Diagnostic::new(
            "normalizer/invalid-json",
            format!("Request stdin is not valid NormalizerRequest JSON: {}", err),
        )
    })?;

    let output = normalize_request(&req)?;
    serde_json::to_string(&output).map_err(|err| {
        Diagnostic::new(
            "normalizer/serialization-failed",
            format!("Failed to serialize NormalizerOutput JSON: {}", err),
        )
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE_HTML: &str = r#"<!doctype html>
<html>
<head>
  <title>Kernel Architecture Guide</title>
  <meta name="author" content="Alice Engineer">
  <meta property="article:published_time" content="2026-04-01T12:00:00Z">
</head>
<body>
  <header><nav><a href="/">Home</a> | <a href="/docs">Docs</a></nav></header>
  <main>
    <article>
      <h1>Kernel Architecture</h1>
      <p>Keep the verification kernel small, offline, and strictly deterministic across every run so cryptographic digests remain reproducible across hosts.</p>
      <p>External boilerplate extractors run out-of-process over a closed stdin and stdout JSON protocol with scrubbed environments and strict byte limits.</p>
      <table>
        <thead><tr><th>Boundary</th><th>Guarantee</th></tr></thead>
        <tbody><tr><td>Kernel</td><td>Deterministic SHA-256</td></tr></tbody>
      </table>
    </article>
  </main>
  <footer>Copyright 2026 Example Corp</footer>
</body>
</html>
"#;

    #[test]
    fn normalizes_html_and_is_crlf_and_repeat_invariant() {
        let req_lf = NormalizerRequest {
            protocol_version: 1,
            normalizer_id: Some(NORMALIZER_ID.to_string()),
            media_type: "text/html; charset=utf-8".to_string(),
            raw_utf8: Some(SAMPLE_HTML.to_string()),
            raw_bytes_base64: None,
            config: Some(NormalizerConfig {
                url: Some("https://example.org/kernel".to_string()),
                ..Default::default()
            }),
        };
        let req_crlf = NormalizerRequest {
            raw_utf8: Some(SAMPLE_HTML.replace('\n', "\r\n")),
            ..req_lf.clone()
        };

        let out1 = normalize_request(&req_lf).expect("lf extraction should succeed");
        let out2 = normalize_request(&req_lf).expect("repeat extraction should succeed");
        let out_crlf = normalize_request(&req_crlf).expect("crlf extraction should succeed");

        assert_eq!(out1, out2);
        assert_eq!(out1, out_crlf);
        assert!(!out1.canonical_text.contains('\r'));
        assert!(out1.canonical_text.contains("verification kernel small"));
        assert_eq!(out1.doc_hash, sha256_str(&out1.canonical_text));
        assert_eq!(out1.metadata.normalizer_id, NORMALIZER_ID);
        assert_eq!(out1.metadata.normalizer_version, NORMALIZER_VERSION);
        assert!(out1.metadata.quality_score.is_some());
        assert!(!out1.envelopes.is_empty());
        assert_eq!(out1.envelopes[0].kind, "document");
    }

    #[test]
    fn fails_closed_on_malformed_utf8_base64() {
        let req = NormalizerRequest {
            protocol_version: 1,
            normalizer_id: Some(NORMALIZER_ID.to_string()),
            media_type: "text/html".to_string(),
            raw_utf8: None,
            raw_bytes_base64: Some(BASE64_STANDARD.encode([0xff_u8, 0xfe, 0xfd])),
            config: None,
        };
        let err = normalize_request(&req).expect_err("malformed UTF-8 must fail");
        assert_eq!(err.code, "normalizer/invalid-utf8");
        assert!(!err.to_single_line_json().contains('\n'));
    }

    #[test]
    fn fails_closed_on_max_file_bytes_overflow() {
        let req = NormalizerRequest {
            protocol_version: 1,
            normalizer_id: Some(NORMALIZER_ID.to_string()),
            media_type: "text/html".to_string(),
            raw_utf8: Some(SAMPLE_HTML.to_string()),
            raw_bytes_base64: None,
            config: Some(NormalizerConfig {
                max_file_bytes: Some(32),
                ..Default::default()
            }),
        };
        let err = normalize_request(&req).expect_err("oversized input must fail");
        assert_eq!(err.code, "normalizer/file-too-large");
    }

    #[test]
    fn fails_closed_on_empty_extraction() {
        for empty_html in [
            "",
            "   \r\n  ",
            "<!doctype html><html><body><script>var x=1;</script><style>body{}</style><!-- comment --></body></html>",
        ] {
            let req = NormalizerRequest {
                protocol_version: 1,
                normalizer_id: Some(NORMALIZER_ID.to_string()),
                media_type: "text/html".to_string(),
                raw_utf8: Some(empty_html.to_string()),
                raw_bytes_base64: None,
                config: None,
            };
            let err = normalize_request(&req).expect_err("empty extraction must fail");
            assert!(
                err.code == "normalizer/empty-extraction"
                    || err.code == "normalizer/extraction-failed",
                "unexpected error code for {:?}: {}",
                empty_html,
                err.code
            );
        }
    }

    #[test]
    fn normalizes_nfd_to_nfc_and_preserves_emoji() {
        // "cafe\u{0301}" (NFD) should normalize to "caf\u{00e9}" (NFC), and emoji 🚀 stays intact.
        let html = "<!doctype html><html><head><title>Unicode</title></head><body><article><h1>Unicode Note</h1><p>This cafe\u{0301} specification preserves supplementary plane symbols like \u{1F680} and Japanese text \u{65E5}\u{672C}\u{8A9E} deterministically across hosts and normalizers without corruption.</p></article></body></html>";
        let req = NormalizerRequest {
            protocol_version: 1,
            normalizer_id: Some(NORMALIZER_ID.to_string()),
            media_type: "text/html".to_string(),
            raw_utf8: Some(html.to_string()),
            raw_bytes_base64: None,
            config: None,
        };
        let out = normalize_request(&req).expect("unicode extraction should succeed");
        assert!(out.canonical_text.contains("caf\u{00e9}"));
        assert!(!out.canonical_text.contains("cafe\u{0301}"));
        assert!(out.canonical_text.contains("\u{1F680}"));
        assert!(out.canonical_text.contains("\u{65E5}\u{672C}\u{8A9E}"));
    }

    #[test]
    fn validates_iso8601_strings() {
        assert!(is_iso8601("2026-04-01"));
        assert!(is_iso8601("2026-04-01T12:00:00Z"));
        assert!(is_iso8601("2026-04-01T12:00:00+00:00"));
        assert!(is_iso8601("2026-04-01T12:00:00.123456Z"));
        assert!(!is_iso8601("April 1, 2026"));
        assert!(!is_iso8601("2026-04-01 12:00:00"));
    }
}
