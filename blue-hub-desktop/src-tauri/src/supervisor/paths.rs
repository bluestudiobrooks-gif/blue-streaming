//! Resolución de rutas: directorio de runtime efímero y binarios sidecar.

use std::path::PathBuf;

use anyhow::{Context, Result};
use tauri::{AppHandle, Manager};

/// Directorio efímero de runtime: configs generadas, logs y pidfiles.
pub fn run_dir(app: &AppHandle) -> Result<PathBuf> {
    let dir = app
        .path()
        .app_local_data_dir()
        .context("no se pudo resolver app_local_data_dir")?
        .join("runtime");
    std::fs::create_dir_all(&dir)?;
    Ok(dir)
}

/// Busca un binario sidecar. Tauri deja los `externalBin` JUNTO al ejecutable
/// (sin el sufijo de plataforma); en desarrollo aceptamos también el del PATH.
pub fn sidecar(name: &str) -> Result<PathBuf> {
    let file = format!("{name}{}", std::env::consts::EXE_SUFFIX);
    let bundled = std::env::current_exe()?.parent().map(|d| d.join(&file));
    let on_path = std::env::var_os("PATH")
        .map(|p| std::env::split_paths(&p).map(|d| d.join(&file)).collect::<Vec<_>>())
        .unwrap_or_default();
    bundled
        .into_iter()
        .chain(on_path)
        .find(|p| p.is_file())
        .with_context(|| format!("no se encontró el programa '{name}'"))
}
