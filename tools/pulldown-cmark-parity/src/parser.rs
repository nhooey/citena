use std::collections::BTreeMap;

use pulldown_cmark::{CodeBlockKind, Event, Options, Parser, Tag, TagEnd};

use crate::normalize::{
    Ancestor, AncestorKind, HeadingMeta, assign_unique_slugs, byte_range_to_line_range,
    compute_content_indent, normalize_whitespace, reconstruct_nested_bytes, sha256_bytes,
    sha256_str, split_lines, strip_blockquote_prefix, strip_leading_up_to_spaces,
    strip_list_marker_prefix, trim_container_bounds, trim_single_trailing_eol,
    trim_trailing_eols_idx,
};

#[derive(Clone, Debug)]
pub struct ContainerRecord {
    pub kind: &'static str,
    pub heading_path: Vec<String>,
    pub base_slug_path: Vec<String>,
    pub slug: Option<String>,
    pub base_slug: Option<String>,
    pub heading_level: Option<u8>,
    pub heading_text: Option<String>,
    pub index: Option<usize>,
    pub lang: String,
    pub nested: bool,
    pub byte_start: usize,
    pub byte_end: usize,
    pub raw_bytes: Vec<u8>,
    pub rendered_text: String,
    pub exact_sha256: String,
    pub norm_sha256: String,
    pub rendered_sha256: String,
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

type RawBlockEntry = (
    usize,
    usize,
    usize,
    &'static str,
    String,
    bool,
    Vec<Ancestor>,
    BlockNode,
);

fn flush_item_inline_run(
    frame: &mut OpenBlock,
    ancestors: &[Ancestor],
    raw_blocks: &mut Vec<RawBlockEntry>,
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

pub fn parse_document_with_plain(text: &str) -> (Vec<ContainerRecord>, String) {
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
    let mut raw_blocks: Vec<RawBlockEntry> = Vec::new();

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
                base_slug_path: Vec::new(),
            })
        })
        .collect();
    assign_unique_slugs(&mut headings);

    let mut h_stack: Vec<HeadingMeta> = Vec::new();
    for h in &mut headings {
        h_stack.retain(|prev| prev.level < h.level);
        h_stack.push(h.clone());
        h.heading_path = h_stack.iter().map(|x| x.slug.clone()).collect();
        h.base_slug_path = h_stack.iter().map(|x| x.base_slug.clone()).collect();
    }

    let doc_plain_text = top_nodes
        .iter()
        .map(|(_, _, _, _, node)| render_plain(node))
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join("\n\n");

    let mut records: Vec<ContainerRecord> = Vec::new();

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
                base_slug_path: h.base_slug_path.clone(),
                slug: Some(h.slug.clone()),
                base_slug: Some(h.base_slug.clone()),
                heading_level: Some(h.level),
                heading_text: Some(h.text.clone()),
                index: None,
                lang: String::new(),
                nested: false,
                byte_start: bs,
                byte_end: be,
                raw_bytes: slice.to_vec(),
                rendered_text: section_plain.clone(),
                exact_sha256: sha256_bytes(slice),
                norm_sha256: sha256_str(&normalize_whitespace("heading_section", slice_text)),
                rendered_sha256: sha256_str(&section_plain),
            });
        }
    }

    raw_blocks.sort_by_key(|b| b.0);

    let mut counters: BTreeMap<(&'static str, Vec<String>), usize> = BTreeMap::new();
    for (_seq, fl, ll, kind, lang, nested, anc_snap, node) in raw_blocks {
        let active_h = headings.iter().filter(|h| h.first_line <= fl).last();
        let h_path = active_h.map(|h| h.heading_path.clone()).unwrap_or_default();
        let b_path = active_h
            .map(|h| h.base_slug_path.clone())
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
            base_slug_path: b_path,
            slug: None,
            base_slug: None,
            heading_level: None,
            heading_text: None,
            index: Some(idx),
            lang,
            nested,
            byte_start: bs,
            byte_end: be,
            raw_bytes: sliced.clone(),
            rendered_text: rendered.clone(),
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
    (records, doc_plain_text)
}

pub fn parse_containers(input: &str) -> Vec<ContainerRecord> {
    parse_document_with_plain(input).0
}
