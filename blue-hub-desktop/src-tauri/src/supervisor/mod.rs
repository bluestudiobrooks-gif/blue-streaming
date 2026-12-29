//! Supervisor: arranca, vigila y mata los sidecars (MediaMTX, cloudflared).
//! Es el "cerebro" que vive dentro del core Rust de Tauri.

mod ingest;
pub mod paths;
mod mediamtx;
mod process;
mod resources;

use std::collections::HashMap;
use std::path::Path;
use std::path::PathBuf;
use std::net::Ipv4Addr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;

use anyhow::{bail, Context, Result};
use serde::Serialize;
use tauri::{AppHandle, Emitter};
use tokio::sync::Mutex;

use crate::control_plane::{self, ControlPlane};
use crate::rooms;

pub use process::ManagedProcess;
use resources::ResourceMonitor;

/// Donde escucha el control plane Axum (authHook + WS háptico).
const CONTROL_PLANE_ADDR: &str = "127.0.0.1:9090";
/// API de MediaMTX que el Autopiloto consulta.
const MEDIAMTX_API: &str = "http://127.0.0.1:9997";

/// authHook que MediaMTX consulta en cada publish/read.
const AUTH_URL: &str = "http://127.0.0.1:9090/auth";
/// Token opcional de un túnel de Cloudflare propio, para publicar el HLS.
const CLOUDFLARED_TOKEN_ENV: &str = "BLUE_CLOUDFLARED_TOKEN";
/// Margen para que MediaMTX abra sus puertos antes de darlo por fallido.
const ENGINE_TIMEOUT: Duration = Duration::from_secs(8);

/// Lo que el asistente muestra tras encender el motor.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EngineInfo {
    /// IP que viaja en el QR directo; None si el equipo no tiene red.
    pub ingest_host: Option<Ipv4Addr>,
    pub via_tailscale: bool,
}

/// Espejo de `HealthReport` en types.ts. Incluye la telemetría del Escudo del
/// Sistema. Los % son `u8` (no f32) a propósito: así el struct deriva `Eq` y el
/// latido solo re-emite cuando algo cambia de verdad. La carga del host varía
/// casi cada tick, de modo que en la práctica esto sí refresca el medidor en vivo.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HealthReport {
    pub mediamtx: bool,
    pub cloudflared: bool,
    /// El Hub tiene una IP de Tailscale y las cámaras entran por ella.
    pub tailscale: bool,
    /// Telemetría del host (0-100) medida con `sysinfo`.
    pub cpu_percent: u8,
    pub ram_percent: u8,
    /// Subida estimada del Fan-Out contra la capacidad aprovisionada.
    pub bandwidth_percent: u8,
    /// Resource Guardrail: true si algún recurso cruzó el umbral del 85 %.
    pub at_capacity: bool,
}

/// Evento empujado al WebView cuando cambia el estado de los procesos.
/// El frontend se suscribe con listen("health://update", …) en vez de hacer poll.
pub const EVENT_HEALTH: &str = "health://update";

pub struct Supervisor {
    app: AppHandle,
    run_dir: PathBuf,
    procs: Mutex<HashMap<String, ManagedProcess>>,
    control: Arc<ControlPlane>,
    /// Serializa el arranque: dos llamadas a la vez no duplican sidecars. El valor
    /// indica si el control plane ya está escuchando.
    control_started: Mutex<bool>,
    /// Garantiza un único latido de salud aunque el wizard se reejecute.
    heartbeat_started: AtomicBool,
    /// IP de ingesta detectada al encender el motor.
    ingest_host: RwLock<Option<Ipv4Addr>>,
    /// Escudo del Sistema: mide CPU/RAM del host en cada latido de salud.
    resources: ResourceMonitor,
}

impl Supervisor {
    pub fn new(app: AppHandle, run_dir: PathBuf) -> Self {
        Self {
            app,
            run_dir,
            procs: Mutex::new(HashMap::new()),
            control: Arc::new(ControlPlane::new(MEDIAMTX_API)),
            control_started: Mutex::new(false),
            heartbeat_started: AtomicBool::new(false),
            ingest_host: RwLock::new(None),
            resources: ResourceMonitor::new(),
        }
    }

    /// Arranca el latido de salud (idempotente). Lo llama el setup de Tauri.
    pub fn start_heartbeat(self: &Arc<Self>) {
        self.spawn_health_heartbeat();
    }

    /// Acceso al control plane (p.ej. para que el wizard dé de alta llaves).
    pub fn control(&self) -> Arc<ControlPlane> {
        self.control.clone()
    }

    fn engine_info(&self) -> EngineInfo {
        let ingest_host = *self.ingest_host.read().unwrap();
        EngineInfo {
            ingest_host,
            via_tailscale: ingest_host.is_some_and(ingest::is_tailnet),
        }
    }

    /// Crea una sala: genera credenciales, da de alta la llave efímera (TTL)
    /// en el control plane, y devuelve Deep Link + QR al frontend.
    pub fn create_room(&self, node_id: Option<String>) -> Result<rooms::RoomCredentials, String> {
        let host = self
            .engine_info()
            .ingest_host
            .ok_or_else(|| "el motor está apagado o este equipo no tiene red".to_string())?
            .to_string();
        let node = node_id.unwrap_or_else(|| format!("node_{}", rooms::random_token(3)));

        let generated = rooms::generate(&host, &node)?;
        self.control
            .keys
            .put(generated.creds.room.clone(), generated.key, rooms::KEY_TTL);

        eprintln!("[rooms] alta room={} node={}", generated.creds.room, node);
        Ok(generated.creds)
    }

    /// El Stream Manager mueve las perillas de una fuente: tope de bitrate y
    /// encendido/apagado del Autopiloto. Persiste la config y la empuja al nodo.
    pub fn update_source_config(
        &self,
        room: String,
        bitrate_cap_kbps: Option<u32>,
        autopilot_enabled: bool,
    ) {
        self.control.set_autopilot_enabled(&room, autopilot_enabled);
        let pushed = self.control.apply_bitrate_cap(&room, bitrate_cap_kbps);
        eprintln!(
            "[config] room={} autopilot={} cap={:?} pushed_to_node={}",
            room, autopilot_enabled, bitrate_cap_kbps, pushed
        );
    }

    /// Palanca de emergencia: expulsa una fuente que arruina la estabilidad.
    pub async fn kick_source(&self, room: String) -> Result<bool> {
        let kicked = self.control.kick(&room).await?;
        eprintln!("[config] KICK room={} mediamtx_cut={}", room, kicked);
        Ok(kicked)
    }

    /// Inyección de retorno: fuerza resolución + FPS en la cámara remota.
    pub fn set_source_format(&self, room: String, width: u32, height: u32, fps: u32) {
        let pushed = self.control.set_video_format(&room, width, height, fps);
        eprintln!(
            "[config] FORMAT room={} {}x{}@{} pushed_to_node={}",
            room, width, height, fps, pushed
        );
    }

    // ── Motor de Fan-Out (Restream / El Flujo Pro) ──────────────────────────

    /// Estado del Módulo Master PGM para el Orquestador Pro del frontend.
    pub async fn restream_status(&self) -> control_plane::restream::ProgramStatus {
        self.control.restream_status().await
    }

    /// Master GO LIVE / STOP del Fan-Out.
    pub fn restream_go_live(&self, live: bool) {
        self.control.restream_go_live(live);
        eprintln!("[restream] GO LIVE = {live}");
    }

    pub fn restream_add(
        &self,
        input: control_plane::restream::RestreamInput,
    ) -> control_plane::restream::RestreamTarget {
        self.control.restream_add(input)
    }

    pub fn restream_remove(&self, id: String) {
        self.control.restream_remove(&id);
    }

    pub fn restream_toggle(&self, id: String, enabled: bool) {
        self.control.restream_toggle(&id, enabled);
    }

    /// Enciende el motor: control plane, MediaMTX y, si hay token, cloudflared.
    /// Idempotente. Solo devuelve Ok cuando MediaMTX responde de verdad.
    pub async fn start_all(&self) -> Result<EngineInfo> {
        let mut control_started = self.control_started.lock().await;
        *self.ingest_host.write().unwrap() = ingest::detect();
        if self.health().await.mediamtx {
            return Ok(self.engine_info());
        }

        // El authHook debe escuchar ANTES de que MediaMTX acepte publicaciones.
        if !*control_started {
            let addr = CONTROL_PLANE_ADDR.parse().expect("CONTROL_PLANE_ADDR válido");
            control_plane::spawn(self.control.clone(), addr)
                .await
                .with_context(|| format!("el puerto {CONTROL_PLANE_ADDR} está ocupado"))?;
            *control_started = true;
        }

        // Limpia restos de un arranque anterior que haya caído.
        self.shutdown().await?;

        // Sin ffmpeg el motor arranca igual y cada restream reporta "error".
        if let Ok(ffmpeg) = paths::sidecar("ffmpeg") {
            self.control.restream.set_ffmpeg_path(ffmpeg);
        }

        let srt_address = format!(":{}", rooms::SRT_INGEST_PORT);
        let cfg = mediamtx::render_config(AUTH_URL, &srt_address, &self.run_dir)?;
        let mut mediamtx = ManagedProcess::spawn(
            "mediamtx",
            &paths::sidecar("mediamtx")?,
            &[cfg.to_string_lossy().into_owned()],
            &[],
            &self.run_dir,
        )
        .await?;
        if let Err(e) = self.wait_engine_ready(&mut mediamtx).await {
            let _ = mediamtx.shutdown().await;
            return Err(e);
        }
        self.procs.lock().await.insert("mediamtx".into(), mediamtx);

        if let Err(e) = self.start_cloudflared().await {
            eprintln!("[supervisor] cloudflared no arrancó (opcional): {e:#}");
        }
        self.emit_health().await;
        Ok(self.engine_info())
    }

    /// Espera a que la API responda con NUESTRO proceso vivo: si otro MediaMTX
    /// ocupa los puertos, el nuestro muere y no debemos fiarnos del ajeno.
    async fn wait_engine_ready(&self, proc: &mut ManagedProcess) -> Result<()> {
        let url = format!("{MEDIAMTX_API}/v3/config/global/get");
        let client = reqwest::Client::builder().timeout(Duration::from_secs(1)).build()?;
        let deadline = tokio::time::Instant::now() + ENGINE_TIMEOUT;
        while tokio::time::Instant::now() < deadline {
            let ready = client.get(&url).send().await.is_ok_and(|r| r.status().is_success());
            tokio::time::sleep(Duration::from_millis(250)).await;
            if !proc.is_running() {
                let log = std::fs::read_to_string(self.run_dir.join("mediamtx.log")).unwrap_or_default();
                bail!("MediaMTX se cerró al arrancar: {}", log.lines().last().unwrap_or("sin detalle"));
            }
            if ready {
                return Ok(());
            }
        }
        bail!("MediaMTX no respondió en {} s", ENGINE_TIMEOUT.as_secs())
    }

    async fn start_cloudflared(&self) -> Result<()> {
        let Ok(token) = std::env::var(CLOUDFLARED_TOKEN_ENV) else {
            return Ok(());
        };
        // El token va por entorno: en los argumentos lo vería cualquier usuario.
        let proc = ManagedProcess::spawn(
            "cloudflared",
            &paths::sidecar("cloudflared")?,
            &["tunnel".into(), "run".into()],
            &[("TUNNEL_TOKEN", token)],
            &self.run_dir,
        )
        .await?;
        self.procs.lock().await.insert("cloudflared".into(), proc);
        Ok(())
    }

    pub async fn health(&self) -> HealthReport {
        // El ancho de banda del Escudo se deriva de cuántos destinos empuja el
        // Fan-Out ahora mismo (cada pusher ≈ un caudal de subida del PGM).
        let active_pushers = self.control.restream.active_push_count();
        let sample = self.resources.sample(active_pushers);

        let mut procs = self.procs.lock().await;
        HealthReport {
            mediamtx: procs.get_mut("mediamtx").is_some_and(|p| p.is_running()),
            cloudflared: procs.get_mut("cloudflared").is_some_and(|p| p.is_running()),
            tailscale: self.engine_info().via_tailscale,
            cpu_percent: sample.cpu,
            ram_percent: sample.ram,
            bandwidth_percent: sample.bandwidth,
            at_capacity: sample.at_capacity,
        }
    }

    /// Empuja el estado actual al WebView (evento `health://update`).
    /// Se llama tras cada cambio relevante (arranque, parada)
    /// y desde el latido periódico, para que el Semáforo reaccione sin poll.
    pub async fn emit_health(&self) {
        let report = self.health().await;
        let _ = self.app.emit(EVENT_HEALTH, report);
    }

    /// Latido que vigila los sidecars y empuja `health://update` cada 1.5 s,
    /// pero SOLO cuando el estado cambia (evita ruido en el canal de eventos).
    fn spawn_health_heartbeat(self: &Arc<Self>) {
        if self.heartbeat_started.swap(true, Ordering::SeqCst) {
            return;
        }
        let this = self.clone();
        tauri::async_runtime::spawn(async move {
            let mut last: Option<HealthReport> = None;
            loop {
                let report = this.health().await;
                if last.as_ref() != Some(&report) {
                    let _ = this.app.emit(EVENT_HEALTH, report.clone());
                    last = Some(report);
                }
                tokio::time::sleep(std::time::Duration::from_millis(1500)).await;
            }
        });
    }

    /// Baja TODOS los sidecars (graceful → force) y borra sus pidfiles.
    pub async fn shutdown(&self) -> Result<()> {
        {
            let mut procs = self.procs.lock().await;
            for (_name, mut proc) in procs.drain() {
                let _ = proc.shutdown().await;
            }
        }
        self.emit_health().await;
        Ok(())
    }
}

/// Reapea PIDs huérfanos de una sesión previa que murió a la fuerza.
pub fn reap_stale_processes(run_dir: &Path) {
    let Ok(entries) = std::fs::read_dir(run_dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().is_some_and(|e| e == "pid") {
            if let Ok(pid_str) = std::fs::read_to_string(&path) {
                if let Ok(pid) = pid_str.trim().parse::<i32>() {
                    // El SO reutiliza PIDs: confirmamos que sigue siendo el sidecar.
                    if is_process(pid, path.file_stem()) {
                        kill_pid(pid);
                    }
                }
            }
            let _ = std::fs::remove_file(&path);
        }
    }
}

fn is_process(pid: i32, name: Option<&std::ffi::OsStr>) -> bool {
    use sysinfo::{Pid, ProcessesToUpdate, System};
    let (Ok(pid), Some(name)) = (u32::try_from(pid), name.and_then(|n| n.to_str())) else {
        return false;
    };
    let pid = Pid::from_u32(pid);
    let mut sys = System::new();
    sys.refresh_processes(ProcessesToUpdate::Some(&[pid]), true);
    sys.process(pid)
        .is_some_and(|p| p.name().to_string_lossy().starts_with(name))
}

#[cfg(unix)]
fn kill_pid(pid: i32) {
    unsafe {
        libc::kill(pid, libc::SIGKILL);
    }
}

#[cfg(windows)]
fn kill_pid(pid: i32) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let _ = std::process::Command::new("taskkill")
        .args(["/PID", &pid.to_string(), "/F", "/T"])
        .creation_flags(CREATE_NO_WINDOW)
        .status();
}
