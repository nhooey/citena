use std::collections::{HashMap, HashSet};

use sha2::{Digest, Sha256};
use unicode_normalization::UnicodeNormalization;

#[derive(Clone, Debug)]
pub struct LineEntry<'a> {
    pub text: &'a str,
    pub eol: &'a str,
    pub byte_start: usize,
    pub byte_end: usize,
}

#[derive(Clone, Debug)]
pub struct Ancestor {
    pub kind: AncestorKind,
    pub first_line: usize,
    pub content_indent: usize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AncestorKind {
    BlockQuote,
    ListItem,
}

#[derive(Clone, Debug)]
pub struct HeadingMeta {
    pub level: u8,
    pub text: String,
    pub base_slug: String,
    pub slug: String,
    pub byte_start: usize,
    pub first_line: usize,
    pub heading_path: Vec<String>,
    pub base_slug_path: Vec<String>,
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

pub fn split_lines(text: &str) -> Vec<LineEntry<'_>> {
    let bytes = text.as_bytes();
    let n = bytes.len();
    let mut i = 0;
    let mut line_start = 0;
    let mut lines = Vec::new();
    while i < n {
        if bytes[i] == b'\r' {
            let crlf = i + 1 < n && bytes[i + 1] == b'\n';
            let eol_end = if crlf { i + 2 } else { i + 1 };
            lines.push(LineEntry {
                text: &text[line_start..i],
                eol: &text[i..eol_end],
                byte_start: line_start,
                byte_end: i,
            });
            i = eol_end;
            line_start = eol_end;
        } else if bytes[i] == b'\n' {
            lines.push(LineEntry {
                text: &text[line_start..i],
                eol: &text[i..i + 1],
                byte_start: line_start,
                byte_end: i,
            });
            i += 1;
            line_start = i;
        } else {
            i += 1;
        }
    }
    if lines.is_empty() || line_start < n {
        lines.push(LineEntry {
            text: &text[line_start..n],
            eol: "",
            byte_start: line_start,
            byte_end: n,
        });
    }
    lines
}

pub fn trim_container_bounds(raw: &[u8], start: usize, end: usize) -> (usize, usize) {
    let mut e = end;
    while e > start {
        let b = raw[e - 1];
        if b == b'\n' || b == b'\r' {
            e -= 1;
            continue;
        }
        let mut line_start = start;
        let mut i = e;
        while i > start {
            i -= 1;
            if raw[i] == b'\n' || raw[i] == b'\r' {
                line_start = i + 1;
                break;
            }
        }
        let all_blank = raw[line_start..e].iter().all(|&x| x == b' ' || x == b'\t');
        if all_blank && line_start > start {
            e = line_start;
        } else if all_blank {
            return (start, start);
        } else {
            return (start, e);
        }
    }
    (start, start)
}

pub fn byte_range_to_line_range(
    lines: &[LineEntry<'_>],
    start: usize,
    end: usize,
) -> (usize, usize) {
    let eff_end = if end > start { end - 1 } else { start };
    let first_line = lines
        .iter()
        .position(|l| {
            let line_raw_end = l.byte_end + l.eol.len();
            start >= l.byte_start
                && (start < line_raw_end || (start == l.byte_start && line_raw_end == l.byte_start))
        })
        .unwrap_or(0);
    let last_line = lines
        .iter()
        .rposition(|l| eff_end >= l.byte_start)
        .unwrap_or(first_line)
        .max(first_line);
    (first_line, last_line)
}

pub fn trim_trailing_eols_idx(raw: &[u8], start: usize, mut end: usize) -> usize {
    while end > start && (raw[end - 1] == b'\n' || raw[end - 1] == b'\r') {
        end -= 1;
    }
    end
}

pub fn strip_leading_up_to_spaces(s: &str, max_spaces: usize, start_col: usize) -> String {
    let target_col = start_col + max_spaces;
    let mut cols = start_col;
    let mut chars = s.char_indices();
    while let Some((idx, ch)) = chars.next() {
        if ch == ' ' && cols < target_col {
            cols += 1;
        } else if ch == '\t' && cols < target_col {
            let tab_step = 4 - (cols % 4);
            if cols + tab_step <= target_col {
                cols += tab_step;
            } else {
                let rem = cols + tab_step - target_col;
                let mut out = " ".repeat(rem);
                out.push_str(&s[idx + 1..]);
                return out;
            }
        } else {
            return s[idx..].to_string();
        }
    }
    String::new()
}

pub fn strip_blockquote_prefix(line: &str) -> String {
    let bytes = line.as_bytes();
    let len = bytes.len();
    let mut idx = 0;
    let mut spaces = 0;
    while idx < len && spaces < 3 && bytes[idx] == b' ' {
        idx += 1;
        spaces += 1;
    }
    if idx < len && bytes[idx] == b'>' {
        let after_gt = idx + 1;
        if after_gt < len && bytes[after_gt] == b' ' {
            line[after_gt + 1..].to_string()
        } else if after_gt < len && bytes[after_gt] == b'\t' {
            let rem = (4 - (after_gt % 4)) - 1;
            let mut out = " ".repeat(rem);
            out.push_str(&line[after_gt + 1..]);
            out
        } else {
            line[after_gt..].to_string()
        }
    } else {
        line.to_string()
    }
}

fn parse_list_marker_end(line: &str) -> Option<(usize, usize)> {
    let bytes = line.as_bytes();
    let len = bytes.len();
    let mut after_indent = 0;
    let mut cols = 0;
    while after_indent < len && cols < 3 && bytes[after_indent] == b' ' {
        after_indent += 1;
        cols += 1;
    }
    if after_indent >= len {
        return None;
    }
    let ch = bytes[after_indent];
    let after_marker = if ch == b'-' || ch == b'*' || ch == b'+' {
        after_indent + 1
    } else if ch.is_ascii_digit() {
        let mut j = after_indent;
        while j < len && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j < len && (bytes[j] == b'.' || bytes[j] == b')') {
            j + 1
        } else {
            return None;
        }
    } else {
        return None;
    };
    let mut cur_col = after_marker;
    let mut j = after_marker;
    while j < len {
        if bytes[j] == b' ' {
            cur_col += 1;
            j += 1;
        } else if bytes[j] == b'\t' {
            cur_col += 4 - (cur_col % 4);
            j += 1;
        } else {
            break;
        }
    }
    let pad = cur_col - after_marker;
    let eff_pad = if j == len || pad == 0 || pad > 4 {
        1
    } else {
        pad
    };
    Some((after_marker, after_marker + eff_pad))
}

pub fn compute_content_indent(line: &str) -> usize {
    parse_list_marker_end(line)
        .map(|(_, indent)| indent)
        .unwrap_or(2)
}

pub fn strip_list_marker_prefix(line: &str, content_indent: usize) -> String {
    if let Some((after_marker, _)) = parse_list_marker_end(line) {
        let target = content_indent.saturating_sub(after_marker).max(1);
        strip_leading_up_to_spaces(&line[after_marker..], target, after_marker)
    } else {
        line.to_string()
    }
}

fn strip_ancestor_prefixes(ancestors: &[Ancestor], line: &str, line_idx: usize) -> String {
    let mut s = line.to_string();
    for anc in ancestors {
        s = match anc.kind {
            AncestorKind::BlockQuote => strip_blockquote_prefix(&s),
            AncestorKind::ListItem => {
                if line_idx == anc.first_line {
                    strip_list_marker_prefix(&s, anc.content_indent)
                } else {
                    strip_leading_up_to_spaces(&s, anc.content_indent, 0)
                }
            }
        };
    }
    s
}

pub fn reconstruct_nested_bytes(
    lines: &[LineEntry<'_>],
    ancestors: &[Ancestor],
    first_line: usize,
    last_line: usize,
) -> Vec<u8> {
    let mut out = String::new();
    for line_idx in first_line..=last_line {
        let stripped = strip_ancestor_prefixes(ancestors, lines[line_idx].text, line_idx);
        out.push_str(&stripped);
        if line_idx < last_line {
            out.push_str(lines[line_idx].eol);
        }
    }
    let bytes = out.into_bytes();
    let (s, e) = trim_container_bounds(&bytes, 0, bytes.len());
    bytes[s..e].to_vec()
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

pub fn assign_unique_slugs(headings: &mut [HeadingMeta]) {
    let mut used: HashSet<String> = HashSet::new();
    let mut counts: HashMap<String, usize> = HashMap::new();
    for h in headings.iter_mut() {
        let base = slugify_heading(&h.text);
        let slug = if !used.contains(&base) {
            used.insert(base.clone());
            counts.insert(base.clone(), 0);
            base.clone()
        } else {
            let mut n = counts.get(&base).copied().unwrap_or(0) + 1;
            loop {
                let candidate = format!("{}-{}", base, n);
                if !used.contains(&candidate) {
                    used.insert(candidate.clone());
                    counts.insert(base.clone(), n);
                    break candidate;
                }
                n += 1;
            }
        };
        h.base_slug = base;
        h.slug = slug;
    }
}

fn normalize_eols_and_trailing_spaces(text: &str) -> String {
    let lf = text.replace("\r\n", "\n").replace('\r', "\n");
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

pub fn normalize_whitespace(kind: &str, text: &str) -> String {
    match kind {
        "heading_section" | "paragraph" | "list_item" | "blockquote" => normalize_prose(text),
        "fenced_code" | "table" => normalize_eols_and_trailing_spaces(text),
        _ => panic!("unsupported container kind: {}", kind),
    }
}

pub fn trim_single_trailing_eol(s: &str) -> &str {
    if let Some(stripped) = s.strip_suffix("\r\n") {
        stripped
    } else if let Some(stripped) = s.strip_suffix('\n') {
        stripped
    } else if let Some(stripped) = s.strip_suffix('\r') {
        stripped
    } else {
        s
    }
}
