// SPDX-License-Identifier: AGPL-3.0-only

use std::fs;
use std::process::Command;

#[test]
fn native_server_uses_only_the_working_directory_and_prefers_process_variables() -> anyhow::Result<()> {
    let root = std::path::Path::new(env!("CARGO_TARGET_TMPDIR")).join(uuid::Uuid::new_v4().to_string());
    let backend = root.join("backend");
    fs::create_dir_all(&backend)?;
    fs::write(root.join(".env"), "LISTEN_ADDR=compose-only\n")?;

    // Missing database and signing key stop startup before any connection attempt.
    let mut server = Command::new(env!("CARGO_BIN_EXE_caimack"));
    server.current_dir(&backend).env_clear();
    let errors = |cmd: &mut Command| -> anyhow::Result<String> {
        let output = cmd.output()?;
        assert!(!output.status.success());
        Ok(String::from_utf8(output.stderr)?)
    };
    let missing = errors(&mut server)?;
    assert!(missing.contains("DATABASE_URL is required"));
    assert!(!missing.contains("compose-only"));

    fs::write(backend.join(".env"), "LISTEN_ADDR=native-only\n")?;
    assert!(errors(&mut server)?.contains("native-only"));
    assert!(errors(server.env("LISTEN_ADDR", "process-only"))?.contains("process-only"));
    fs::remove_dir_all(root)?;
    Ok(())
}
