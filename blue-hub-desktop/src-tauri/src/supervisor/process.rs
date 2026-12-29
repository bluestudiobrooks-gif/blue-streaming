//! Un hijo gestionado: spawn silencioso, pidfile, y apagado graceful → force.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use anyhow::{Context, Result};
use tokio::process::{Child, Command};

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct ManagedProcess {
    pub name: String,
    pub pid: u32,
    child: Child,
    pid_file: PathBuf,
}

impl ManagedProcess {
    pub async fn spawn(
        name: &str,
        program: &Path,
        args: &[String],
        envs: &[(&str, String)],
        run_dir: &Path,
    ) -> Result<Self> {
        // A un archivo, no a una tubería: nadie la leería y, al llenarse, el
        // sidecar se quedaría bloqueado escribiendo su propio log.
        let log = std::fs::File::create(run_dir.join(format!("{name}.log")))?;
        let mut cmd = Command::new(program);
        cmd.args(args)
            .envs(envs.iter().map(|(k, v)| (*k, v)))
            .stdin(Stdio::null())
            .stdout(log.try_clone()?)
            .stderr(log)
            // Red de seguridad de tokio: si el handle se dropea, mata el hijo.
            .kill_on_drop(true);

        // Sin ventana de consola parpadeante en Windows (operación invisible).
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let child = cmd
            .spawn()
            .with_context(|| format!("no se pudo lanzar el sidecar '{name}'"))?;

        let pid = child
            .id()
            .context("el hijo terminó antes de reportar PID")?;

        // Pidfile: permite reapear huérfanos si la app muere a la fuerza.
        let pid_file = run_dir.join(format!("{name}.pid"));
        let _ = tokio::fs::write(&pid_file, pid.to_string()).await;

        Ok(Self {
            name: name.to_string(),
            pid,
            child,
            pid_file,
        })
    }

    pub fn is_running(&mut self) -> bool {
        matches!(self.child.try_wait(), Ok(None))
    }

    /// Graceful (SIGTERM en Unix) con timeout; si sigue vivo, force kill.
    pub async fn shutdown(&mut self) -> Result<()> {
        #[cfg(unix)]
        unsafe {
            libc::kill(self.pid as i32, libc::SIGTERM);
        }

        let graceful = tokio::time::timeout(Duration::from_secs(3), self.child.wait()).await;
        if graceful.is_err() {
            // No se apagó a tiempo → lo forzamos.
            let _ = self.child.start_kill();
            let _ = self.child.wait().await;
        }

        let _ = tokio::fs::remove_file(&self.pid_file).await;
        Ok(())
    }
}

impl Drop for ManagedProcess {
    fn drop(&mut self) {
        // Último recurso: jamás filtrar un hijo, ni siquiera ante un panic.
        let _ = self.child.start_kill();
        let _ = std::fs::remove_file(&self.pid_file);
    }
}
