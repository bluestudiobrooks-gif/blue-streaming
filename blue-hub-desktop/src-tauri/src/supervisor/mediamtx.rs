//! Inyección dinámica de mediamtx.yml.
//! El usuario NUNCA ve ni edita este archivo: se regenera en cada arranque
//! a partir de una plantilla, con permisos 0600.

use std::path::{Path, PathBuf};

use anyhow::{Context, Result};

const TEMPLATE: &str = include_str!("../../templates/mediamtx.yml.tpl");

pub fn render_config(auth_url: &str, srt_address: &str, run_dir: &Path) -> Result<PathBuf> {
    let rendered = TEMPLATE
        .replace("${AUTH_HTTP_ADDRESS}", auth_url)
        .replace("${SRT_ADDRESS}", srt_address);

    let path = run_dir.join("mediamtx.yml");
    std::fs::write(&path, rendered).context("no se pudo escribir mediamtx.yml")?;

    // Solo el dueño puede leerlo (contiene direcciones internas del authHook).
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600))?;
    }

    Ok(path)
}
