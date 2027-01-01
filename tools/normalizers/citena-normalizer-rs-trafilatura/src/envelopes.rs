use std::collections::{HashMap, HashSet};

use serde::Serialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use unicode_normalization::UnicodeNormalization;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct NormalizerEnvelope {
    pub kind: String,
    pub selector: Value,
    pub text: String,
    pub exact_sha256: String,
    pub norm_sha256: String,
    pub byte_start: usize,
    pub byte_end: usize,
}

#[derive(Debug, Clone)]
struct LineSpan<'a> {
    text: &'a str,
    byte_start: usize,
    byte_end: usize,
}

#[derive(Debug, Clone)]
struct HeadingEntry {
    level: u8,
    line_idx: usize,
    byte_start: usize,
    slug: String,
    heading_path: Vec<String>,
}

pub fn sha256_bytes(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let digest = hasher.finalize();
    let mut out = String::with_capacity(7 + 64);
    out.push_str("sha256:");
    for b in digest {
        out.push_str(&format!("{:02x}", b));
    }
    out
}

pub fn sha256_str(s: &str) -> String {
    sha256_bytes(s.as_bytes())
}

pub fn normalize_line_endings(text: &str) -> String {
    text.replace("\r\n", "\n").replace('\r', "\n")
}

fn normalize_eols_and_trailing_spaces(text: &str) -> String {
    let lf = normalize_line_endings(text);
    lf.split('\n')
        .map(|line| line.trim_end_matches(|c| c == ' ' || c == '\t'))
        .collect::<Vec<_>>()
        .join("\n")
}

fn collapse_inline_ws(s: &str) -> String {
    let mut out = String::new();
    let mut in_ws = false;
    for ch in s.chars() {
        if ch == ' ' || ch == '\t' {
            in_ws = !out.is_empty();
        } else {
            if in_ws {
                out.push(' ');
                in_ws = false;
            }
            out.push(ch);
        }
    }
    out.trim().to_string()
}

fn normalize_prose(text: &str) -> String {
    let base = normalize_eols_and_trailing_spaces(text);
    let mut paras = Vec::new();
    let mut cur = String::new();
    let mut nl_run = 0;
    for ch in base.chars() {
        if ch == '\n' {
            nl_run += 1;
            if nl_run == 2 {
                let folded = collapse_inline_ws(&cur);
                if !folded.is_empty() {
                    paras.push(folded);
                }
                cur.clear();
            }
        } else {
            if nl_run == 1 {
                cur.push(' ');
            }
            nl_run = 0;
            cur.push(ch);
        }
    }
    let folded = collapse_inline_ws(&cur);
    if !folded.is_empty() {
        paras.push(folded);
    }
    paras.join("\n\n")
}

pub fn norm_sha256_for_kind(kind: &str, text: &str) -> String {
    match kind {
        "heading_section" | "paragraph" | "list_item" | "blockquote" | "css" => {
            sha256_str(&normalize_prose(text))
        }
        "fenced_code" | "table" | "json_pointer" => {
            sha256_str(&normalize_eols_and_trailing_spaces(text))
        }
        _ => sha256_str(&normalize_line_endings(text)),
    }
}

pub fn slugify_heading(text: &str) -> String {
    let normalized: String = text.nfkc().collect::<String>().to_lowercase();
    let mut out = String::new();
    let mut pending_dash = false;
    for ch in normalized.chars() {
        if ch.is_alphanumeric() {
            if pending_dash && !out.is_empty() {
                out.push('-');
            }
            out.push(ch);
            pending_dash = false;
        } else {
            pending_dash = !out.is_empty();
        }
    }
    if out.is_empty() {
        "section".to_string()
    } else {
        out
    }
}

fn split_lf_lines(text: &str) -> Vec<LineSpan<'_>> {
    let mut lines = Vec::new();
    let mut start = 0;
    for (idx, b) in text.bytes().enumerate() {
        if b == b'\n' {
            lines.push(LineSpan {
                text: &text[start..idx],
                byte_start: start,
                byte_end: idx,
            });
            start = idx + 1;
        }
    }
    if start < text.len() || lines.is_empty() {
        lines.push(LineSpan {
            text: &text[start..],
            byte_start: start,
            byte_end: text.len(),
        });
    }
    lines
}

fn parse_atx_heading(line: &str) -> Option<(u8, String)> {
    let trimmed = line.trim_start_matches(' ');
    let leading_spaces = line.len() - trimmed.len();
    if leading_spaces > 3 {
        return None;
    }
    let hashes = trimmed.bytes().take_while(|&b| b == b'#').count();
    if !(1..=6).contains(&hashes) {
        return None;
    }
    let rest = &trimmed[hashes..];
    if !rest.is_empty() && !rest.starts_with(' ') && !rest.starts_with('\t') {
        return None;
    }
    let title = rest.trim().trim_end_matches('#').trim();
    Some((hashes as u8, title.to_string()))
}

fn parse_fence_open(line: &str) -> Option<(char, usize, String)> {
    let trimmed = line.trim_start_matches(' ');
    if line.len() - trimmed.len() > 3 {
        return None;
    }
    let first = trimmed.chars().next()?;
    if first != '`' && first != '~' {
        return None;
    }
    let count = trimmed.chars().take_while(|&c| c == first).count();
    if count < 3 {
        return None;
    }
    let info = trimmed[count..].trim();
    if first == '`' && info.contains('`') {
        return None;
    }
    let lang = info.split_whitespace().next().unwrap_or("").to_string();
    Some((first, count, lang))
}

fn is_fence_close(line: &str, marker: char, min_count: usize) -> bool {
    let trimmed = line.trim_start_matches(' ');
    if line.len() - trimmed.len() > 3 {
        return false;
    }
    let count = trimmed.chars().take_while(|&c| c == marker).count();
    count >= min_count && trimmed[count..].trim().is_empty()
}

fn is_table_delimiter_row(line: &str) -> bool {
    let trimmed = line.trim();
    if !trimmed.contains('-') {
        return false;
    }
    let stripped = trimmed.trim_matches('|');
    let cells: Vec<&str> = stripped.split('|').collect();
    if cells.is_empty() {
        return false;
    }
    cells.iter().all(|cell| {
        let c = cell.trim();
        let inner = c.trim_start_matches(':').trim_end_matches(':');
        !inner.is_empty() && inner.chars().all(|ch| ch == '-')
    })
}

fn is_table_header_pair(lines: &[LineSpan<'_>], idx: usize) -> bool {
    if idx + 1 >= lines.len() {
        return false;
    }
    let head = lines[idx].text.trim();
    let delim = lines[idx + 1].text.trim();
    head.contains('|') && is_table_delimiter_row(delim)
}

fn is_blockquote_line(line: &str) -> bool {
    let trimmed = line.trim_start_matches(' ');
    line.len() - trimmed.len() <= 3 && trimmed.starts_with('>')
}

fn is_list_item_start(line: &str) -> bool {
    let trimmed = line.trim_start_matches(' ');
    let bytes = trimmed.as_bytes();
    if bytes.len() >= 2
        && (bytes[0] == b'-' || bytes[0] == b'*' || bytes[0] == b'+')
        && (bytes[1] == b' ' || bytes[1] == b'\t')
    {
        return true;
    }
    let digits = bytes.iter().take_while(|b| b.is_ascii_digit()).count();
    if digits > 0
        && digits <= 9
        && digits + 1 < bytes.len()
        && (bytes[digits] == b'.' || bytes[digits] == b')')
        && (bytes[digits + 1] == b' ' || bytes[digits + 1] == b'\t')
    {
        return true;
    }
    false
}

fn build_envelope(
    kind: &str,
    selector: Value,
    canonical_text: &str,
    byte_start: usize,
    byte_end: usize,
) -> NormalizerEnvelope {
    let text = canonical_text[byte_start..byte_end].to_string();
    let exact_sha256 = sha256_str(&text);
    let norm_sha256 = norm_sha256_for_kind(kind, &text);
    NormalizerEnvelope {
        kind: kind.to_string(),
        selector,
        text,
        exact_sha256,
        norm_sha256,
        byte_start,
        byte_end,
    }
}

fn trim_end_blank_lines(lines: &[LineSpan<'_>], start_line: usize, mut end_line: usize) -> usize {
    while end_line > start_line && lines[end_line].text.trim().is_empty() {
        end_line -= 1;
    }
    end_line
}

fn block_selector(index: usize, heading_path: &[String], lang: Option<&str>) -> Value {
    let mut map = serde_json::Map::new();
    map.insert("index".to_string(), json!(index));
    if !heading_path.is_empty() {
        map.insert("heading_path".to_string(), json!(heading_path));
    }
    if let Some(l) = lang {
        if !l.is_empty() {
            map.insert("lang".to_string(), json!(l));
        }
    }
    Value::Object(map)
}

/// Extracts deterministic structural `NormalizerEnvelope` records from
/// LF-normalized `canonical_text` (document root, heading sections, fenced code
/// blocks, tables, blockquotes, list items, and paragraphs).
pub fn extract_envelopes(canonical_text: &str) -> Vec<NormalizerEnvelope> {
    if canonical_text.trim().is_empty() {
        return Vec::new();
    }

    let lines = split_lf_lines(canonical_text);
    let mut envelopes = Vec::new();

    envelopes.push(build_envelope(
        "document",
        json!({ "type": "Document" }),
        canonical_text,
        0,
        canonical_text.len(),
    ));

    // Pass 1: collect ATX headings outside fenced code blocks so heading sections
    // get unique slugs and exact section bounds.
    let mut raw_headings: Vec<(u8, usize, usize, String)> = Vec::new();
    let mut in_fence: Option<(char, usize)> = None;
    for (idx, line) in lines.iter().enumerate() {
        if let Some((marker, count)) = in_fence {
            if is_fence_close(line.text, marker, count) {
                in_fence = None;
            }
            continue;
        }
        if let Some((marker, count, _)) = parse_fence_open(line.text) {
            in_fence = Some((marker, count));
            continue;
        }
        if let Some((level, title)) = parse_atx_heading(line.text) {
            raw_headings.push((level, idx, line.byte_start, title));
        }
    }

    let mut used_slugs: HashSet<String> = HashSet::new();
    let mut slug_counts: HashMap<String, usize> = HashMap::new();
    let mut stack: Vec<(u8, String)> = Vec::new();
    let mut headings: Vec<HeadingEntry> = Vec::with_capacity(raw_headings.len());

    for (level, line_idx, byte_start, title) in raw_headings {
        let base = slugify_heading(&title);
        let slug = if !used_slugs.contains(&base) {
            used_slugs.insert(base.clone());
            slug_counts.insert(base.clone(), 0);
            base
        } else {
            let mut n = slug_counts.get(&base).copied().unwrap_or(0) + 1;
            loop {
                let candidate = format!("{}-{}", base, n);
                if !used_slugs.contains(&candidate) {
                    used_slugs.insert(candidate.clone());
                    slug_counts.insert(base.clone(), n);
                    break candidate;
                }
                n += 1;
            }
        };
        while let Some((top_level, _)) = stack.last() {
            if *top_level >= level {
                stack.pop();
            } else {
                break;
            }
        }
        stack.push((level, slug.clone()));
        let heading_path = stack.iter().map(|(_, s)| s.clone()).collect();
        headings.push(HeadingEntry {
            level,
            line_idx,
            byte_start,
            slug,
            heading_path,
        });
    }

    let mut heading_by_line: HashMap<usize, usize> = HashMap::new();
    for (h_idx, h) in headings.iter().enumerate() {
        heading_by_line.insert(h.line_idx, h_idx);
        let end_line_excl = headings[h_idx + 1..]
            .iter()
            .find(|next| next.level <= h.level)
            .map(|next| next.line_idx)
            .unwrap_or(lines.len());
        let last_line = trim_end_blank_lines(&lines, h.line_idx, end_line_excl.saturating_sub(1));
        let byte_end = lines[last_line].byte_end;
        let _ = &h.slug;
        envelopes.push(build_envelope(
            "heading_section",
            json!({ "heading_path": h.heading_path }),
            canonical_text,
            h.byte_start,
            byte_end,
        ));
    }

    // Pass 2: scan top-level blocks in document order, tracking active heading path
    // and per-(heading_path, kind) 0-based indices.
    let mut current_heading_path: Vec<String> = Vec::new();
    let mut counters: HashMap<(Vec<String>, &'static str), usize> = HashMap::new();
    let mut next_index = |path: &[String], kind: &'static str| -> usize {
        let key = (path.to_vec(), kind);
        let entry = counters.entry(key).or_insert(0);
        let idx = *entry;
        *entry += 1;
        idx
    };

    let mut i = 0;
    while i < lines.len() {
        let line = &lines[i];
        if line.text.trim().is_empty() {
            i += 1;
            continue;
        }
        if let Some(&h_idx) = heading_by_line.get(&i) {
            current_heading_path = headings[h_idx].heading_path.clone();
            i += 1;
            continue;
        }
        if let Some((marker, count, lang)) = parse_fence_open(line.text) {
            let start = line.byte_start;
            let mut j = i + 1;
            while j < lines.len() {
                if is_fence_close(lines[j].text, marker, count) {
                    j += 1;
                    break;
                }
                j += 1;
            }
            let end = lines[j - 1].byte_end;
            let idx = next_index(&current_heading_path, "fenced_code");
            envelopes.push(build_envelope(
                "fenced_code",
                block_selector(idx, &current_heading_path, Some(&lang)),
                canonical_text,
                start,
                end,
            ));
            i = j;
            continue;
        }
        if is_table_header_pair(&lines, i) {
            let start = line.byte_start;
            let mut j = i + 2;
            while j < lines.len() && !lines[j].text.trim().is_empty() && lines[j].text.contains('|')
            {
                j += 1;
            }
            let end = lines[j - 1].byte_end;
            let idx = next_index(&current_heading_path, "table");
            envelopes.push(build_envelope(
                "table",
                block_selector(idx, &current_heading_path, None),
                canonical_text,
                start,
                end,
            ));
            i = j;
            continue;
        }
        if is_blockquote_line(line.text) {
            let start = line.byte_start;
            let mut j = i + 1;
            while j < lines.len() && is_blockquote_line(lines[j].text) {
                j += 1;
            }
            let end = lines[j - 1].byte_end;
            let idx = next_index(&current_heading_path, "blockquote");
            envelopes.push(build_envelope(
                "blockquote",
                block_selector(idx, &current_heading_path, None),
                canonical_text,
                start,
                end,
            ));
            i = j;
            continue;
        }
        if is_list_item_start(line.text) {
            let start = line.byte_start;
            let mut j = i + 1;
            while j < lines.len()
                && !lines[j].text.trim().is_empty()
                && !is_list_item_start(lines[j].text)
                && !heading_by_line.contains_key(&j)
                && parse_fence_open(lines[j].text).is_none()
                && !is_blockquote_line(lines[j].text)
                && !is_table_header_pair(&lines, j)
            {
                j += 1;
            }
            let end = lines[j - 1].byte_end;
            let idx = next_index(&current_heading_path, "list_item");
            envelopes.push(build_envelope(
                "list_item",
                block_selector(idx, &current_heading_path, None),
                canonical_text,
                start,
                end,
            ));
            i = j;
            continue;
        }

        // Paragraph block
        let start = line.byte_start;
        let mut j = i + 1;
        while j < lines.len()
            && !lines[j].text.trim().is_empty()
            && !heading_by_line.contains_key(&j)
            && parse_fence_open(lines[j].text).is_none()
            && !is_table_header_pair(&lines, j)
            && !is_blockquote_line(lines[j].text)
            && !is_list_item_start(lines[j].text)
        {
            j += 1;
        }
        let end = lines[j - 1].byte_end;
        let idx = next_index(&current_heading_path, "paragraph");
        envelopes.push(build_envelope(
            "paragraph",
            block_selector(idx, &current_heading_path, None),
            canonical_text,
            start,
            end,
        ));
        i = j;
    }

    envelopes
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_document_headings_code_table_and_paragraphs() {
        let md = "# Overview\n\nFirst paragraph line.\n\n## Details\n\n```rust\nfn main() {}\n```\n\n| ColA | ColB |\n| --- | --- |\n| 1 | 2 |\n\n- Alpha\n- Beta\n";
        let envs = extract_envelopes(md);
        let kinds: Vec<&str> = envs.iter().map(|e| e.kind.as_str()).collect();
        assert_eq!(
            kinds,
            vec![
                "document",
                "heading_section",
                "heading_section",
                "paragraph",
                "fenced_code",
                "table",
                "list_item",
                "list_item",
            ]
        );
        for env in &envs {
            assert!(env.byte_start <= env.byte_end);
            assert_eq!(env.text, &md[env.byte_start..env.byte_end]);
            assert_eq!(env.exact_sha256, sha256_str(&env.text));
            assert_eq!(env.norm_sha256, norm_sha256_for_kind(&env.kind, &env.text));
        }
        assert_eq!(envs[1].selector, json!({"heading_path": ["overview"]}));
        assert_eq!(
            envs[2].selector,
            json!({"heading_path": ["overview", "details"]})
        );
        assert_eq!(
            envs[4].selector,
            json!({"index": 0, "heading_path": ["overview", "details"], "lang": "rust"})
        );
    }

    #[test]
    fn prose_normalization_folds_soft_breaks() {
        let a = "Hello   world\nsecond line\r\n\r\nNext para";
        let b = "Hello world second line\n\nNext para";
        assert_eq!(
            norm_sha256_for_kind("paragraph", a),
            norm_sha256_for_kind("paragraph", b)
        );
    }

    #[test]
    fn line_sensitive_normalization_preserves_indentation() {
        let a = "  indented line  \r\n    more  ";
        let b = "  indented line\n    more";
        assert_eq!(
            norm_sha256_for_kind("fenced_code", a),
            norm_sha256_for_kind("fenced_code", b)
        );
    }
}
