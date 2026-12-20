use std::collections::{BTreeMap, HashMap, HashSet};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use pulldown_cmark::{CodeBlockKind, Event, Options, Parser, Tag, TagEnd};
use sha2::{Digest, Sha256};
use unicode_normalization::UnicodeNormalization;

#[derive(Clone, Debug)]
struct LineEntry<'a> {
    text: &'a str,
    eol: &'a str,
    byte_start: usize,
    byte_end: usize,
}

#[derive(Clone, Debug)]
struct Ancestor {
    kind: AncestorKind,
    first_line: usize,
    content_indent: usize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum AncestorKind {
    BlockQuote,
    ListItem,
}

#[derive(Clone, Debug)]
struct HeadingMeta {
    level: u8,
    text: String,
    base_slug: String,
    slug: String,
    byte_start: usize,
    first_line: usize,
    heading_path: Vec<String>,
}

#[derive(Clone, Debug)]
struct ContainerRecord {
    kind: &'static str,
    heading_path: Vec<String>,
    index: Option<usize>,
    lang: String,
    nested: bool,
    byte_start: usize,
    byte_end: usize,
    exact_sha256: String,
    norm_sha256: String,
    rendered_sha256: String,
}

#[derive(Clone, Debug)]
enum BlockNode {
    Heading { children: Vec<BlockNode> },
    Paragraph(Vec<BlockNode>),
    BlockQuote(Vec<BlockNode>),
    List(Vec<BlockNode>),
    Item(Vec<BlockNode>),
    Table(Vec<BlockNode>),
    TableHead(Vec<BlockNode>),
    TableRow(Vec<BlockNode>),
    TableCell(Vec<BlockNode>),
    CodeBlock(String),
    Inline(Vec<BlockNode>),
    Text(String),
    Code(String),
    SoftBreak,
    HardBreak,
    Empty,
}

fn sha256_bytes(bytes: &[u8]) -> String {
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

fn sha256_str(s: &str) -> String {
    sha256_bytes(s.as_bytes())
}

fn split_lines(text: &str) -> Vec<LineEntry<'_>> {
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

fn trim_container_bounds(raw: &[u8], start: usize, end: usize) -> (usize, usize) {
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

fn byte_range_to_line_range(lines: &[LineEntry<'_>], start: usize, end: usize) -> (usize, usize) {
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

fn trim_trailing_eols_idx(raw: &[u8], start: usize, mut end: usize) -> usize {
    while end > start && (raw[end - 1] == b'\n' || raw[end - 1] == b'\r') {
        end -= 1;
    }
    end
}

fn strip_leading_up_to_spaces(s: &str, max_spaces: usize, start_col: usize) -> String {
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

fn strip_blockquote_prefix(line: &str) -> String {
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

fn compute_content_indent(line: &str) -> usize {
    parse_list_marker_end(line)
        .map(|(_, indent)| indent)
        .unwrap_or(2)
}

fn strip_list_marker_prefix(line: &str, content_indent: usize) -> String {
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

fn reconstruct_nested_bytes(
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

fn slugify_heading(text: &str) -> String {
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

fn assign_unique_slugs(headings: &mut [HeadingMeta]) {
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

fn normalize_whitespace(kind: &str, text: &str) -> String {
    match kind {
        "heading_section" | "paragraph" | "list_item" | "blockquote" => normalize_prose(text),
        "fenced_code" | "table" => normalize_eols_and_trailing_spaces(text),
        _ => panic!("unsupported container kind: {}", kind),
    }
}

fn trim_single_trailing_eol(s: &str) -> &str {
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

fn render_plain(node: &BlockNode) -> String {
    match node {
        BlockNode::Text(s) | BlockNode::Code(s) => s.clone(),
        BlockNode::SoftBreak => " ".to_string(),
        BlockNode::HardBreak => "\n".to_string(),
        BlockNode::CodeBlock(s) => trim_single_trailing_eol(s).to_string(),
        BlockNode::Empty => String::new(),
        BlockNode::Heading { children }
        | BlockNode::Paragraph(children)
        | BlockNode::TableCell(children)
        | BlockNode::Inline(children) => children.iter().map(render_plain).collect(),
        BlockNode::TableRow(children) | BlockNode::TableHead(children) => children
            .iter()
            .map(render_plain)
            .collect::<Vec<_>>()
            .join(" | "),
        BlockNode::Table(children) | BlockNode::List(children) => children
            .iter()
            .map(render_plain)
            .filter(|s| !s.trim().is_empty())
            .collect::<Vec<_>>()
            .join("\n"),
        BlockNode::BlockQuote(children) | BlockNode::Item(children) => children
            .iter()
            .map(render_plain)
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("\n\n"),
    }
}

struct OpenBlock {
    seq_id: usize,
    tag_kind: String,
    first_line: usize,
    last_line: usize,
    nested: bool,
    ancestors_at_start: Vec<Ancestor>,
    lang: String,
    heading_level: u8,
    children: Vec<BlockNode>,
    is_top_level: bool,
    node_kind: &'static str,
    // Tracks contiguous inline runs directly inside tight `list_item` blocks so
    // pulldown-cmark emits the same logical `paragraph` containers as commonmark-java.
    inline_run_active: bool,
    inline_run_seq: usize,
    inline_run_fl: usize,
    inline_run_ll: usize,
    inline_run_nodes: Vec<BlockNode>,
}

fn flush_item_inline_run(
    frame: &mut OpenBlock,
    ancestors: &[Ancestor],
    raw_blocks: &mut Vec<(
        usize,
        usize,
        usize,
        &'static str,
        String,
        bool,
        Vec<Ancestor>,
        BlockNode,
    )>,
) {
    if frame.inline_run_active {
        let nodes = std::mem::take(&mut frame.inline_run_nodes);
        raw_blocks.push((
            frame.inline_run_seq,
            frame.inline_run_fl,
            frame.inline_run_ll,
            "paragraph",
            String::new(),
            true,
            ancestors.to_vec(),
            BlockNode::Paragraph(nodes),
        ));
        frame.inline_run_active = false;
    }
}

fn push_inline_into_parent(
    stack: &mut [OpenBlock],
    node: BlockNode,
    fl: usize,
    ll: usize,
    seq_counter: &mut usize,
) {
    if let Some(parent) = stack.last_mut() {
        if parent.tag_kind == "list_item" {
            if !parent.inline_run_active {
                parent.inline_run_active = true;
                parent.inline_run_seq = *seq_counter;
                *seq_counter += 1;
                parent.inline_run_fl = fl;
                parent.inline_run_ll = ll;
            } else {
                parent.inline_run_fl = parent.inline_run_fl.min(fl);
                parent.inline_run_ll = parent.inline_run_ll.max(ll);
            }
            parent.inline_run_nodes.push(node.clone());
        }
        parent.children.push(node);
    }
}

fn is_inline_node(node: &BlockNode) -> bool {
    matches!(
        node,
        BlockNode::Inline(_)
            | BlockNode::Text(_)
            | BlockNode::Code(_)
            | BlockNode::SoftBreak
            | BlockNode::HardBreak
    )
}

fn group_item_inlines(children: Vec<BlockNode>) -> Vec<BlockNode> {
    let mut out = Vec::new();
    let mut inline_buf = Vec::new();
    for ch in children {
        if is_inline_node(&ch) {
            inline_buf.push(ch);
        } else {
            if !inline_buf.is_empty() {
                out.push(BlockNode::Paragraph(std::mem::take(&mut inline_buf)));
            }
            out.push(ch);
        }
    }
    if !inline_buf.is_empty() {
        out.push(BlockNode::Paragraph(inline_buf));
    }
    out
}

fn build_node_from_frame(frame: OpenBlock) -> BlockNode {
    match frame.node_kind {
        "heading" => BlockNode::Heading {
            children: frame.children,
        },
        "paragraph" => BlockNode::Paragraph(frame.children),
        "blockquote" => BlockNode::BlockQuote(frame.children),
        "list" => BlockNode::List(frame.children),
        "list_item" => BlockNode::Item(group_item_inlines(frame.children)),
        "table" => BlockNode::Table(frame.children),
        "table_head" => BlockNode::TableHead(frame.children),
        "table_row" => BlockNode::TableRow(frame.children),
        "table_cell" => BlockNode::TableCell(frame.children),
        "code_block" => {
            let txt: String = frame.children.iter().map(render_plain).collect();
            BlockNode::CodeBlock(txt)
        }
        _ => BlockNode::Inline(frame.children),
    }
}

fn parse_containers(text: &str) -> Vec<ContainerRecord> {
    let raw = text.as_bytes();
    let lines = split_lines(text);
    let mut opts = Options::empty();
    opts.insert(Options::ENABLE_TABLES);
    opts.insert(Options::ENABLE_STRIKETHROUGH);

    let parser = Parser::new_ext(text, opts).into_offset_iter();

    let mut stack: Vec<OpenBlock> = Vec::new();
    let mut ancestors: Vec<Ancestor> = Vec::new();
    let mut seq_counter: usize = 0;
    let mut top_nodes: Vec<(usize, Option<u8>, String, usize, BlockNode)> = Vec::new();
    let mut raw_blocks: Vec<(
        usize,
        usize,
        usize,
        &'static str,
        String,
        bool,
        Vec<Ancestor>,
        BlockNode,
    )> = Vec::new();

    for (ev, range) in parser {
        match ev {
            Event::Start(tag) => {
                let eff_end = trim_trailing_eols_idx(raw, range.start, range.end);
                let (fl, ll) = byte_range_to_line_range(&lines, range.start, eff_end);
                let nested = !ancestors.is_empty();
                let is_top_level = stack.is_empty();
                let anc_snapshot = ancestors.clone();
                let (tag_kind, node_kind, lang, heading_level) = match &tag {
                    Tag::Heading { level, .. } => {
                        ("heading", "heading", String::new(), *level as u8)
                    }
                    Tag::Paragraph => ("paragraph", "paragraph", String::new(), 0),
                    Tag::BlockQuote(_) => ("blockquote", "blockquote", String::new(), 0),
                    Tag::List(_) => ("list", "list", String::new(), 0),
                    Tag::Item => ("list_item", "list_item", String::new(), 0),
                    Tag::Table(_) => ("table", "table", String::new(), 0),
                    Tag::TableHead => ("table_head", "table_head", String::new(), 0),
                    Tag::TableRow => ("table_row", "table_row", String::new(), 0),
                    Tag::TableCell => ("table_cell", "table_cell", String::new(), 0),
                    Tag::CodeBlock(CodeBlockKind::Fenced(info)) => {
                        let first_tok = info.trim().split_whitespace().next().unwrap_or("");
                        ("fenced_code", "code_block", first_tok.to_string(), 0)
                    }
                    Tag::CodeBlock(CodeBlockKind::Indented) => {
                        ("indented_code", "code_block", String::new(), 0)
                    }
                    _ => ("inline", "inline", String::new(), 0),
                };

                if matches!(
                    tag_kind,
                    "heading"
                        | "paragraph"
                        | "blockquote"
                        | "list"
                        | "list_item"
                        | "table"
                        | "fenced_code"
                        | "indented_code"
                ) {
                    if let Some(parent) = stack.last_mut() {
                        if parent.tag_kind == "list_item" {
                            flush_item_inline_run(parent, &ancestors, &mut raw_blocks);
                        }
                    }
                }

                if tag_kind == "blockquote" {
                    ancestors.push(Ancestor {
                        kind: AncestorKind::BlockQuote,
                        first_line: fl,
                        content_indent: 0,
                    });
                } else if tag_kind == "list_item" {
                    let mut line_for_marker = lines[fl].text.to_string();
                    for a in &anc_snapshot {
                        line_for_marker = match a.kind {
                            AncestorKind::BlockQuote => strip_blockquote_prefix(&line_for_marker),
                            AncestorKind::ListItem => {
                                if fl == a.first_line {
                                    strip_list_marker_prefix(&line_for_marker, a.content_indent)
                                } else {
                                    strip_leading_up_to_spaces(
                                        &line_for_marker,
                                        a.content_indent,
                                        0,
                                    )
                                }
                            }
                        };
                    }
                    let indent = compute_content_indent(&line_for_marker);
                    ancestors.push(Ancestor {
                        kind: AncestorKind::ListItem,
                        first_line: fl,
                        content_indent: indent,
                    });
                }

                let seq_id = seq_counter;
                seq_counter += 1;
                stack.push(OpenBlock {
                    seq_id,
                    tag_kind: tag_kind.to_string(),
                    first_line: fl,
                    last_line: ll,
                    nested,
                    ancestors_at_start: anc_snapshot,
                    lang,
                    heading_level,
                    children: Vec::new(),
                    is_top_level,
                    node_kind,
                    inline_run_active: false,
                    inline_run_seq: 0,
                    inline_run_fl: 0,
                    inline_run_ll: 0,
                    inline_run_nodes: Vec::new(),
                });
            }
            Event::End(tag_end) => {
                if let Some(mut frame) = stack.pop() {
                    if frame.tag_kind == "list_item" {
                        flush_item_inline_run(&mut frame, &ancestors, &mut raw_blocks);
                    }
                    if matches!(tag_end, TagEnd::BlockQuote(_) | TagEnd::Item) {
                        ancestors.pop();
                    }
                    let tag_kind = frame.tag_kind.clone();
                    let seq_id = frame.seq_id;
                    let fl = frame.first_line;
                    let ll = frame.last_line;
                    let nested = frame.nested;
                    let anc_snap = frame.ancestors_at_start.clone();
                    let lang = frame.lang.clone();
                    let h_level = frame.heading_level;
                    let is_top = frame.is_top_level;
                    let node = build_node_from_frame(frame);

                    if matches!(
                        tag_kind.as_str(),
                        "paragraph" | "list_item" | "blockquote" | "fenced_code" | "table"
                    ) {
                        let static_kind = match tag_kind.as_str() {
                            "paragraph" => "paragraph",
                            "list_item" => "list_item",
                            "blockquote" => "blockquote",
                            "fenced_code" => "fenced_code",
                            "table" => "table",
                            _ => unreachable!(),
                        };
                        raw_blocks.push((
                            seq_id,
                            fl,
                            ll,
                            static_kind,
                            lang,
                            nested,
                            anc_snap,
                            node.clone(),
                        ));
                    }

                    if is_top {
                        let level_opt = if tag_kind == "heading" {
                            Some(h_level)
                        } else {
                            None
                        };
                        let (bs, _) =
                            trim_container_bounds(raw, lines[fl].byte_start, lines[ll].byte_end);
                        let h_text = if tag_kind == "heading" {
                            render_plain(&node)
                        } else {
                            String::new()
                        };
                        top_nodes.push((bs, level_opt, h_text, fl, node));
                    } else if tag_kind == "inline" {
                        push_inline_into_parent(&mut stack, node, fl, ll, &mut seq_counter);
                    } else if let Some(parent) = stack.last_mut() {
                        parent.children.push(node);
                    }
                }
            }
            Event::Text(s) => {
                let eff_end = trim_trailing_eols_idx(raw, range.start, range.end);
                let (fl, ll) = byte_range_to_line_range(&lines, range.start, eff_end);
                let n = BlockNode::Text(s.to_string());
                if !stack.is_empty() {
                    push_inline_into_parent(&mut stack, n, fl, ll, &mut seq_counter);
                } else {
                    top_nodes.push((range.start, None, String::new(), 0, n));
                }
            }
            Event::Code(s) => {
                let eff_end = trim_trailing_eols_idx(raw, range.start, range.end);
                let (fl, ll) = byte_range_to_line_range(&lines, range.start, eff_end);
                push_inline_into_parent(
                    &mut stack,
                    BlockNode::Code(s.to_string()),
                    fl,
                    ll,
                    &mut seq_counter,
                );
            }
            Event::SoftBreak => {
                if let Some(parent) = stack.last_mut() {
                    if parent.tag_kind == "list_item" && parent.inline_run_active {
                        parent.inline_run_nodes.push(BlockNode::SoftBreak);
                    }
                    parent.children.push(BlockNode::SoftBreak);
                }
            }
            Event::HardBreak => {
                if let Some(parent) = stack.last_mut() {
                    if parent.tag_kind == "list_item" && parent.inline_run_active {
                        parent.inline_run_nodes.push(BlockNode::HardBreak);
                    }
                    parent.children.push(BlockNode::HardBreak);
                }
            }
            Event::Html(_) | Event::InlineHtml(_) | Event::Rule => {
                if let Some(parent) = stack.last_mut() {
                    if parent.tag_kind == "list_item" {
                        flush_item_inline_run(parent, &ancestors, &mut raw_blocks);
                    }
                    parent.children.push(BlockNode::Empty);
                }
            }
            _ => {}
        }
    }

    // Build top-level heading metadata and heading sections.
    let mut headings: Vec<HeadingMeta> = top_nodes
        .iter()
        .filter_map(|(bs, lvl_opt, h_text, fl, _)| {
            lvl_opt.map(|lvl| HeadingMeta {
                level: lvl,
                text: h_text.clone(),
                base_slug: String::new(),
                slug: String::new(),
                byte_start: *bs,
                first_line: *fl,
                heading_path: Vec::new(),
            })
        })
        .collect();
    assign_unique_slugs(&mut headings);

    let mut h_stack: Vec<HeadingMeta> = Vec::new();
    for h in &mut headings {
        h_stack.retain(|prev| prev.level < h.level);
        h_stack.push(h.clone());
        h.heading_path = h_stack.iter().map(|x| x.slug.clone()).collect();
    }

    let mut records: Vec<ContainerRecord> = Vec::new();

    // Compute heading sections matching top_nodes.
    let mut h_cursor = 0;
    for idx in 0..top_nodes.len() {
        if let Some(lvl) = top_nodes[idx].1 {
            let h = &headings[h_cursor];
            h_cursor += 1;
            let mut end_idx = idx + 1;
            while end_idx < top_nodes.len() {
                if let Some(sh_lvl) = top_nodes[end_idx].1 {
                    if sh_lvl <= lvl {
                        break;
                    }
                }
                end_idx += 1;
            }
            let raw_start = h.byte_start;
            let raw_end = if end_idx < top_nodes.len() {
                top_nodes[end_idx].0
            } else {
                raw.len()
            };
            let (bs, be) = trim_container_bounds(raw, raw_start, raw_end);
            let slice = &raw[bs..be];
            let slice_text = std::str::from_utf8(slice).unwrap();
            let section_plain = top_nodes[idx..end_idx]
                .iter()
                .map(|(_, _, _, _, node)| render_plain(node))
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>()
                .join("\n\n");
            records.push(ContainerRecord {
                kind: "heading_section",
                heading_path: h.heading_path.clone(),
                index: None,
                lang: String::new(),
                nested: false,
                byte_start: bs,
                byte_end: be,
                exact_sha256: sha256_bytes(slice),
                norm_sha256: sha256_str(&normalize_whitespace("heading_section", slice_text)),
                rendered_sha256: sha256_str(&section_plain),
            });
        }
    }

    // Sort raw_blocks in AST preorder matching commonmark-java child walk order.
    raw_blocks.sort_by_key(|b| b.0);

    let mut counters: BTreeMap<(&'static str, Vec<String>), usize> = BTreeMap::new();
    for (_seq, fl, ll, kind, lang, nested, anc_snap, node) in raw_blocks {
        let h_path = headings
            .iter()
            .filter(|h| h.first_line <= fl)
            .last()
            .map(|h| h.heading_path.clone())
            .unwrap_or_default();
        let c_key = (kind, h_path.clone());
        let idx = *counters.get(&c_key).unwrap_or(&0);
        counters.insert(c_key, idx + 1);

        let (bs, be) = trim_container_bounds(raw, lines[fl].byte_start, lines[ll].byte_end);
        let sliced = if nested {
            reconstruct_nested_bytes(&lines, &anc_snap, fl, ll)
        } else {
            raw[bs..be].to_vec()
        };
        let slice_text = std::str::from_utf8(&sliced).unwrap();
        let rendered = render_plain(&node);
        records.push(ContainerRecord {
            kind,
            heading_path: h_path,
            index: Some(idx),
            lang,
            nested,
            byte_start: bs,
            byte_end: be,
            exact_sha256: sha256_bytes(&sliced),
            norm_sha256: sha256_str(&normalize_whitespace(kind, slice_text)),
            rendered_sha256: sha256_str(&rendered),
        });
    }

    records.sort_by_key(|c| {
        (
            c.byte_start,
            if c.kind == "heading_section" {
                0u8
            } else {
                1u8
            },
            c.nested as u8,
            c.byte_end,
        )
    });
    records
}

fn format_record_tsv(r: &ContainerRecord) -> String {
    let idx_s = r.index.map(|i| i.to_string()).unwrap_or_default();
    format!(
        "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}",
        r.kind,
        r.heading_path.join("/"),
        idx_s,
        r.lang,
        r.byte_start,
        r.byte_end,
        r.exact_sha256,
        r.norm_sha256,
        r.rendered_sha256
    )
}

fn collect_markdown_fixtures(fixtures_dir: &Path) -> Vec<PathBuf> {
    let md_dir = fixtures_dir.join("markdown");
    let mut dirs = Vec::new();
    if let Ok(entries) = fs::read_dir(&md_dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_dir()
                && p.join("source.md").is_file()
                && p.join("containers.expected.tsv").is_file()
            {
                dirs.push(p);
            }
        }
    }
    dirs.sort();
    dirs
}

fn materialize_line_endings(src: &str, crlf: bool) -> String {
    if crlf {
        src.replace("\r\n", "\n")
            .replace('\r', "\n")
            .replace('\n', "\r\n")
    } else {
        src.to_string()
    }
}

fn fixture_uses_crlf(dir: &Path) -> bool {
    let case_path = dir.join("case.yaml");
    let Ok(case_yaml) = fs::read_to_string(case_path) else {
        return false;
    };
    case_yaml.lines().any(|line| {
        let trimmed = line.trim();
        if trimmed.starts_with('#') {
            return false;
        }
        if let Some((key, val)) = trimmed.split_once(':') {
            let val = val
                .split('#')
                .next()
                .unwrap_or("")
                .trim()
                .trim_matches(|c| c == '"' || c == '\'');
            key.trim() == "line_endings" && val == "crlf"
        } else {
            false
        }
    })
}

fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.len() == 2 && args[0] == "--dump" {
        let content = fs::read_to_string(&args[1]).expect("failed to read markdown file");
        for r in parse_containers(&content) {
            println!("{}", format_record_tsv(&r));
        }
        return ExitCode::SUCCESS;
    }
    if args.len() == 3 && args[0] == "--dump" && args[1] == "--crlf" {
        let raw_content = fs::read_to_string(&args[2]).expect("failed to read markdown file");
        let content = materialize_line_endings(&raw_content, true);
        for r in parse_containers(&content) {
            println!("{}", format_record_tsv(&r));
        }
        return ExitCode::SUCCESS;
    }

    let fixtures_dir = if args.len() == 2 && args[0] == "--fixtures" {
        PathBuf::from(&args[1])
    } else if args.is_empty() {
        PathBuf::from("spec/fixtures")
    } else {
        eprintln!(
            "Usage: verify-pulldown-cmark-parity [--fixtures <dir> | --dump [--crlf] <file.md>]"
        );
        return ExitCode::from(2);
    };

    let dirs = collect_markdown_fixtures(&fixtures_dir);
    if dirs.is_empty() {
        eprintln!(
            "No markdown parity fixtures found under {}",
            fixtures_dir.display()
        );
        return ExitCode::from(2);
    }

    let mut failed = false;
    for dir in &dirs {
        let raw_src = fs::read_to_string(dir.join("source.md")).expect("failed to read source.md");
        let src = materialize_line_endings(&raw_src, fixture_uses_crlf(dir));
        let expected_raw = fs::read_to_string(dir.join("containers.expected.tsv"))
            .expect("failed to read containers.expected.tsv");
        let expected_lines: Vec<&str> = expected_raw
            .lines()
            .filter(|l| !l.trim().is_empty())
            .collect();
        let actual_lines: Vec<String> = parse_containers(&src)
            .iter()
            .map(format_record_tsv)
            .collect();
        if expected_lines != actual_lines.iter().map(|s| s.as_str()).collect::<Vec<_>>() {
            failed = true;
            eprintln!("PARITY MISMATCH in {}:", dir.display());
            let max_len = expected_lines.len().max(actual_lines.len());
            for i in 0..max_len {
                let exp = expected_lines.get(i).copied().unwrap_or("<missing>");
                let act = actual_lines
                    .get(i)
                    .map(|s| s.as_str())
                    .unwrap_or("<missing>");
                if exp != act {
                    eprintln!("  row {}:\n    expected: {}\n    actual:   {}", i, exp, act);
                }
            }
        }
    }

    if failed {
        ExitCode::from(1)
    } else {
        println!("pulldown-cmark parity OK ({} fixtures)", dirs.len());
        ExitCode::SUCCESS
    }
}
