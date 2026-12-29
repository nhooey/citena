use std::io::{self, BufRead, Write};
use std::process::ExitCode;

use base64::Engine;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use serde::{Deserialize, Serialize};

use crate::normalize::slugify_heading;
use crate::parser::{ContainerRecord, parse_document_with_plain};

#[derive(Deserialize)]
struct NdjsonLimits {
    max_file_bytes: Option<usize>,
    #[allow(dead_code)]
    max_ast_nodes: Option<usize>,
}

#[derive(Deserialize)]
struct NdjsonSelector {
    kind: Option<String>,
    heading_path: Option<Vec<String>>,
    index: Option<usize>,
    lang: Option<String>,
    occurrence: Option<usize>,
}

#[derive(Deserialize)]
struct NdjsonRequest {
    protocol_version: Option<u32>,
    id: serde_json::Value,
    op: String,
    format: Option<String>,
    payload_base64: Option<String>,
    selector: Option<NdjsonSelector>,
    limits: Option<NdjsonLimits>,
}

#[derive(Serialize)]
struct NdjsonError {
    code: String,
    message: String,
    path: Vec<String>,
}

#[derive(Serialize)]
struct WireAddress {
    kind: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    heading_path: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    index: Option<usize>,
    #[serde(skip_serializing_if = "Option::is_none")]
    lang: Option<String>,
}

#[derive(Serialize)]
struct WireContainer {
    kind: String,
    address: WireAddress,
    heading_path: Vec<String>,
    base_slug_path: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    slug: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    base_slug: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    heading_level: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    heading_text: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    index: Option<usize>,
    #[serde(skip_serializing_if = "Option::is_none")]
    lang: Option<String>,
    nested: bool,
    byte_start: usize,
    byte_end: usize,
    raw_bytes_base64: String,
    rendered_text: String,
    normalization_mode: &'static str,
}

fn to_wire_container(r: &ContainerRecord) -> WireContainer {
    let lang_opt = if r.lang.is_empty() {
        None
    } else {
        Some(r.lang.clone())
    };
    let address = WireAddress {
        kind: r.kind.to_string(),
        heading_path: Some(r.heading_path.clone()),
        index: r.index,
        lang: lang_opt.clone(),
    };
    let norm_mode = match r.kind {
        "fenced_code" | "table" => "verbatim",
        _ => "prose",
    };
    WireContainer {
        kind: r.kind.to_string(),
        address,
        heading_path: r.heading_path.clone(),
        base_slug_path: r.base_slug_path.clone(),
        slug: r.slug.clone(),
        base_slug: r.base_slug.clone(),
        heading_level: r.heading_level,
        heading_text: r.heading_text.clone(),
        index: r.index,
        lang: lang_opt,
        nested: r.nested,
        byte_start: r.byte_start,
        byte_end: r.byte_end,
        raw_bytes_base64: BASE64_STANDARD.encode(&r.raw_bytes),
        rendered_text: r.rendered_text.clone(),
        normalization_mode: norm_mode,
    }
}

fn is_supported_markdown_kind(kind: &str) -> bool {
    matches!(
        kind,
        "heading_section" | "paragraph" | "list_item" | "blockquote" | "fenced_code" | "table"
    )
}

fn locate_markdown_container<'a>(
    containers: &'a [ContainerRecord],
    sel: &NdjsonSelector,
) -> Result<&'a ContainerRecord, NdjsonError> {
    let kind = sel.kind.as_deref().unwrap_or("");
    if !is_supported_markdown_kind(kind) {
        return Err(NdjsonError {
            code: "anchor/unsupported-container".to_string(),
            message: format!("Unsupported container kind: {}", kind),
            path: vec!["container".to_string(), "kind".to_string()],
        });
    }
    if kind == "heading_section" && sel.heading_path.as_ref().map_or(true, |p| p.is_empty()) {
        return Err(NdjsonError {
            code: "anchor/invalid-container".to_string(),
            message: "heading_section container requires a non-empty heading_path".to_string(),
            path: vec!["container".to_string(), "heading_path".to_string()],
        });
    }
    let query_path: Option<Vec<String>> = sel
        .heading_path
        .as_ref()
        .map(|hp| hp.iter().map(|s| slugify_heading(s)).collect());

    let candidates: Vec<&ContainerRecord> = if kind == "heading_section" {
        let qp = query_path.as_ref().unwrap();
        containers
            .iter()
            .filter(|c| {
                c.kind == "heading_section"
                    && if sel.occurrence.is_some() {
                        &c.base_slug_path == qp
                    } else {
                        &c.heading_path == qp
                    }
            })
            .collect()
    } else {
        let of_kind: Vec<&ContainerRecord> = containers.iter().filter(|c| c.kind == kind).collect();
        let by_heading: Vec<&ContainerRecord> = match &query_path {
            None => of_kind,
            Some(qp) if qp.is_empty() => of_kind
                .into_iter()
                .filter(|c| c.heading_path.is_empty())
                .collect(),
            Some(qp) => of_kind
                .into_iter()
                .filter(|c| {
                    &c.heading_path == qp || (sel.occurrence.is_some() && &c.base_slug_path == qp)
                })
                .collect(),
        };
        let by_lang: Vec<&ContainerRecord> = if kind == "fenced_code" {
            if let Some(ref lang) = sel.lang {
                by_heading.into_iter().filter(|c| &c.lang == lang).collect()
            } else {
                by_heading
            }
        } else {
            by_heading
        };
        if let Some(index) = sel.index {
            if query_path.is_none() {
                if index < by_lang.len() {
                    vec![by_lang[index]]
                } else {
                    vec![]
                }
            } else {
                by_lang
                    .into_iter()
                    .filter(|c| c.index == Some(index))
                    .collect()
            }
        } else {
            by_lang
        }
    };

    if candidates.is_empty() {
        return Err(NdjsonError {
            code: "anchor/missing-container".to_string(),
            message: format!("No container matched selector kind={}", kind),
            path: vec!["container".to_string()],
        });
    }
    if let Some(occ) = sel.occurrence {
        if occ >= 1 && occ <= candidates.len() {
            Ok(candidates[occ - 1])
        } else {
            Err(NdjsonError {
                code: "anchor/missing-container".to_string(),
                message: format!(
                    "Container occurrence {} out of range (found {})",
                    occ,
                    candidates.len()
                ),
                path: vec!["container".to_string(), "occurrence".to_string()],
            })
        }
    } else if candidates.len() > 1 {
        Err(NdjsonError {
            code: "anchor/ambiguous-container".to_string(),
            message: format!(
                "Container selector matched {} containers without occurrence index",
                candidates.len()
            ),
            path: vec!["container".to_string()],
        })
    } else {
        Ok(candidates[0])
    }
}

fn decode_payload(req: &NdjsonRequest) -> Result<String, NdjsonError> {
    if let Some(ref fmt) = req.format {
        if fmt != "markdown" {
            return Err(NdjsonError {
                code: "parser/unsupported-format".to_string(),
                message: format!("Unsupported format for pulldown-cmark worker: {}", fmt),
                path: vec!["format".to_string()],
            });
        }
    }
    let b64 = req.payload_base64.as_deref().ok_or_else(|| NdjsonError {
        code: "markdown/invalid-input".to_string(),
        message: "Missing payload_base64 field".to_string(),
        path: vec![],
    })?;
    let raw = BASE64_STANDARD.decode(b64).map_err(|e| NdjsonError {
        code: "markdown/invalid-input".to_string(),
        message: format!("Invalid base64 payload: {}", e),
        path: vec![],
    })?;
    if let Some(max_bytes) = req.limits.as_ref().and_then(|l| l.max_file_bytes) {
        if raw.len() > max_bytes {
            return Err(NdjsonError {
                code: "markdown/file-too-large".to_string(),
                message: format!("Input exceeds max_file_bytes limit of {}", max_bytes),
                path: vec![],
            });
        }
    }
    String::from_utf8(raw).map_err(|e| NdjsonError {
        code: "markdown/invalid-utf8".to_string(),
        message: format!("Input is not valid UTF-8: {}", e),
        path: vec![],
    })
}

fn write_json_line(out: &mut impl Write, val: &serde_json::Value) -> io::Result<()> {
    serde_json::to_writer(&mut *out, val).map_err(|e| io::Error::new(io::ErrorKind::Other, e))?;
    out.write_all(b"\n")?;
    out.flush()
}

fn error_envelope(id: &serde_json::Value, err: NdjsonError) -> serde_json::Value {
    serde_json::json!({
        "protocol_version": 1,
        "id": id,
        "ok": false,
        "error": err
    })
}

pub fn serve_ndjson() -> ExitCode {
    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut reader = io::BufReader::new(stdin.lock());
    let mut writer = io::BufWriter::new(stdout.lock());
    let mut line = String::new();

    loop {
        line.clear();
        let n = match reader.read_line(&mut line) {
            Ok(n) => n,
            Err(_) => return ExitCode::from(1),
        };
        if n == 0 {
            break;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let req: NdjsonRequest = match serde_json::from_str(trimmed) {
            Ok(r) => r,
            Err(e) => {
                let resp = error_envelope(
                    &serde_json::Value::Null,
                    NdjsonError {
                        code: "parser/invalid-request".to_string(),
                        message: format!("Malformed NDJSON request: {}", e),
                        path: vec![],
                    },
                );
                let _ = write_json_line(&mut writer, &resp);
                continue;
            }
        };

        if let Some(v) = req.protocol_version {
            if v != 1 {
                let resp = error_envelope(
                    &req.id,
                    NdjsonError {
                        code: "parser/unsupported-protocol".to_string(),
                        message: format!("Unsupported protocol_version: {}", v),
                        path: vec![],
                    },
                );
                if write_json_line(&mut writer, &resp).is_err() {
                    return ExitCode::from(1);
                }
                continue;
            }
        }

        let (resp, should_exit) = match req.op.as_str() {
            "hello" => (
                serde_json::json!({
                    "protocol_version": 1,
                    "id": req.id,
                    "ok": true,
                    "formats": ["markdown"],
                    "worker": "verify-pulldown-cmark-parity"
                }),
                false,
            ),
            "shutdown" => (
                serde_json::json!({
                    "protocol_version": 1,
                    "id": req.id,
                    "ok": true
                }),
                true,
            ),
            "list_containers" => match decode_payload(&req) {
                Ok(text) => {
                    let (containers, _) = parse_document_with_plain(&text);
                    let wire: Vec<WireContainer> =
                        containers.iter().map(to_wire_container).collect();
                    (
                        serde_json::json!({
                            "protocol_version": 1,
                            "id": req.id,
                            "ok": true,
                            "containers": wire
                        }),
                        false,
                    )
                }
                Err(e) => (error_envelope(&req.id, e), false),
            },
            "extract_container" => match decode_payload(&req) {
                Ok(text) => match req.selector.as_ref() {
                    Some(sel) => {
                        let (containers, _) = parse_document_with_plain(&text);
                        match locate_markdown_container(&containers, sel) {
                            Ok(found) => (
                                serde_json::json!({
                                    "protocol_version": 1,
                                    "id": req.id,
                                    "ok": true,
                                    "container": to_wire_container(found)
                                }),
                                false,
                            ),
                            Err(e) => (error_envelope(&req.id, e), false),
                        }
                    }
                    None => (
                        error_envelope(
                            &req.id,
                            NdjsonError {
                                code: "anchor/invalid-container".to_string(),
                                message: "extract_container requires a selector".to_string(),
                                path: vec!["container".to_string()],
                            },
                        ),
                        false,
                    ),
                },
                Err(e) => (error_envelope(&req.id, e), false),
            },
            "render_plain_text" => match decode_payload(&req) {
                Ok(text) => {
                    let (containers, doc_plain) = parse_document_with_plain(&text);
                    match req.selector.as_ref() {
                        Some(sel) => match locate_markdown_container(&containers, sel) {
                            Ok(found) => (
                                serde_json::json!({
                                    "protocol_version": 1,
                                    "id": req.id,
                                    "ok": true,
                                    "rendered_text": found.rendered_text
                                }),
                                false,
                            ),
                            Err(e) => (error_envelope(&req.id, e), false),
                        },
                        None => (
                            serde_json::json!({
                                "protocol_version": 1,
                                "id": req.id,
                                "ok": true,
                                "rendered_text": doc_plain
                            }),
                            false,
                        ),
                    }
                }
                Err(e) => (error_envelope(&req.id, e), false),
            },
            other => (
                error_envelope(
                    &req.id,
                    NdjsonError {
                        code: "parser/unsupported-op".to_string(),
                        message: format!("Unsupported worker op: {}", other),
                        path: vec![],
                    },
                ),
                false,
            ),
        };

        if write_json_line(&mut writer, &resp).is_err() {
            return ExitCode::from(1);
        }
        if should_exit {
            break;
        }
    }
    ExitCode::SUCCESS
}
