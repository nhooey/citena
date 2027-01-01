mod envelopes;
mod normalize;

use std::io::{self, Read, Write};
use std::process::ExitCode;

use crate::normalize::{Diagnostic, process_request_bytes};

fn main() -> ExitCode {
    let mut stdin_buf = Vec::new();
    if let Err(err) = io::stdin().read_to_end(&mut stdin_buf) {
        let diag = Diagnostic::new(
            "normalizer/io-error",
            format!("Failed reading stdin: {}", err),
        );
        let _ = writeln!(io::stderr(), "{}", diag.to_single_line_json());
        return ExitCode::from(1);
    }

    match process_request_bytes(&stdin_buf) {
        Ok(json_out) => {
            let mut stdout = io::stdout().lock();
            if let Err(err) = stdout
                .write_all(json_out.as_bytes())
                .and_then(|_| stdout.write_all(b"\n"))
                .and_then(|_| stdout.flush())
            {
                let diag = Diagnostic::new(
                    "normalizer/io-error",
                    format!("Failed writing stdout: {}", err),
                );
                let _ = writeln!(io::stderr(), "{}", diag.to_single_line_json());
                return ExitCode::from(1);
            }
            ExitCode::SUCCESS
        }
        Err(diag) => {
            let _ = writeln!(io::stderr(), "{}", diag.to_single_line_json());
            ExitCode::from(1)
        }
    }
}
