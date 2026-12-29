mod ndjson;
mod normalize;
mod parser;

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use crate::ndjson::serve_ndjson;
use crate::parser::{ContainerRecord, parse_containers};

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
    if args.len() == 1 && args[0] == "--serve-ndjson" {
        return serve_ndjson();
    }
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
