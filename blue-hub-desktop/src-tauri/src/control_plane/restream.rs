//! Motor de Fan-Out (Restream / Simulcast) — El Flujo Pro.
//!
//! ARQUITECTURA: "un pusher por destino". El Hub NO mezcla ni recodifica. OBS
//! produce el programa y lo devuelve al Hub por RTMP (path `pgm`). Por cada
//! destino habilitado, Rust supervisa UN proceso `ffmpeg -c copy` que lee `pgm`
//! y lo empuja (FLV) a la plataforma. Zero-transcoding → consumo casi nulo.
//!
//! AISLAMIENTO DE FALLOS (requisito duro): cada destino es un hijo independiente.
//! Si YouTube/Facebook rechaza la conexión, SOLO ese ffmpeg muere; el supervisor
//! lo reintenta con backoff exponencial. El path `pgm` jamás se toca, OBS sigue
//! publicando y el resto de destinos siguen al aire. El loop principal no muere.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::sync::Notify;

/// Plataformas conocidas: inferimos su endpoint de ingesta RTMP/RTMPS.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Platform {
    Youtube,
    Facebook,
    Twitch,
    Custom,
}

impl Platform {
    fn ingest(self) -> &'static str {
        match self {
            Platform::Youtube => "rtmp://a.rtmp.youtube.com/live2",
            // Facebook exige RTMPS; ffmpeg debe venir con TLS habilitado.
            Platform::Facebook => "rtmps://live-api-s.facebook.com:443/rtmp",
            Platform::Twitch => "rtmp://live.twitch.tv/app",
            Platform::Custom => "",
        }
    }

    fn label(self) -> &'static str {
        match self {
            Platform::Youtube => "YouTube Live",
            Platform::Facebook => "Facebook Live",
            Platform::Twitch => "Twitch",
            Platform::Custom => "RTMP personalizado",
        }
    }
}

/// Vista serializable de un destino para el WebView.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestreamTarget {
    pub id: String,
    pub platform: Platform,
    pub label: String,
    pub url: String,
    pub stream_key: String,
    pub enabled: bool,
    /// idle | connecting | pushing | retrying | error
    pub status: String,
}

/// Estado completo del Módulo Master PGM que consume el Orquestador Pro.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProgramStatus {
    pub pgm_path: String,
    /// Dónde debe publicar OBS su salida final (Master PGM).
    pub pgm_ingest_url: String,
    /// ¿OBS está enviando realmente el programa? (consulta a MediaMTX).
    pub pgm_connected: bool,
    /// Master arm: el Fan-Out está activado (GO LIVE).
    pub live: bool,
    pub targets: Vec<RestreamTarget>,
}

/// Alta de destino que llega del WebView.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RestreamInput {
    pub platform: Platform,
    pub stream_key: String,
    /// Solo para Custom; en plataformas conocidas se infiere.
    pub url: Option<String>,
}

/// Un destino vivo + su estado de supervisión.
struct Pusher {
    id: String,
    platform: Platform,
    label: String,
    url: String,
    key: String,
    enabled: AtomicBool,
    /// Marca permanente: la tarea de supervisión debe terminar y matar al hijo.
    removed: AtomicBool,
    status: RwLock<&'static str>,
}

impl Pusher {
    fn set_status(&self, s: &'static str) {
        *self.status.write().unwrap() = s;
    }

    fn snapshot(&self) -> RestreamTarget {
        RestreamTarget {
            id: self.id.clone(),
            platform: self.platform,
            label: self.label.clone(),
            url: self.url.clone(),
            stream_key: self.key.clone(),
            enabled: self.enabled.load(Ordering::Relaxed),
            status: self.status.read().unwrap().to_string(),
        }
    }
}

pub struct Restream {
    mediamtx_api: String,
    pgm_path: String,
    pgm_ingest_url: String, // rtmp://127.0.0.1:1935/pgm (lo publica OBS)
    /// Ruta al binario ffmpeg sidecar (se resuelve al arrancar el motor).
    ffmpeg: Arc<RwLock<Option<PathBuf>>>,
    /// Master arm del Fan-Out. Compartido con cada tarea de supervisión.
    live: Arc<AtomicBool>,
    /// Pulso global: despierta a TODAS las tareas cuando cambia live/enabled.
    pulse: Arc<Notify>,
    targets: RwLock<Vec<Arc<Pusher>>>,
    seq: AtomicU64,
}

impl Restream {
    pub fn new(mediamtx_api: impl Into<String>, rtmp_base: &str, pgm_path: &str) -> Self {
        Self {
            mediamtx_api: mediamtx_api.into(),
            pgm_path: pgm_path.to_string(),
            pgm_ingest_url: format!("{rtmp_base}/{pgm_path}"),
            ffmpeg: Arc::new(RwLock::new(None)),
            live: Arc::new(AtomicBool::new(false)),
            pulse: Arc::new(Notify::new()),
            targets: RwLock::new(Vec::new()),
            seq: AtomicU64::new(1),
        }
    }

    /// El supervisor inyecta la ruta del ffmpeg sidecar al arrancar el motor.
    pub fn set_ffmpeg_path(&self, path: PathBuf) {
        *self.ffmpeg.write().unwrap() = Some(path);
    }

    pub fn pgm_ingest_url(&self) -> &str {
        &self.pgm_ingest_url
    }

    pub fn is_live(&self) -> bool {
        self.live.load(Ordering::Relaxed)
    }

    fn list(&self) -> Vec<RestreamTarget> {
        self.targets.read().unwrap().iter().map(|p| p.snapshot()).collect()
    }

    /// Nº de destinos empujando AHORA (live && enabled). Lo consume el Escudo de
    /// Recursos para estimar el ancho de banda de subida consumido por el Fan-Out.
    /// Es sync y barato (sin I/O): seguro de llamar desde el latido de salud.
    pub fn active_push_count(&self) -> usize {
        if !self.is_live() {
            return 0;
        }
        self.targets
            .read()
            .unwrap()
            .iter()
            .filter(|p| p.enabled.load(Ordering::Relaxed))
            .count()
    }

    /// Master GO LIVE / STOP: arma o desarma TODO el Fan-Out de una vez. No crea
    /// ni destruye destinos; solo decide si los pushers deben empujar.
    pub fn go_live(&self, live: bool) {
        self.live.store(live, Ordering::Relaxed);
        self.pulse.notify_waiters(); // despierta a todas las tareas
    }

    /// Estado completo del Master PGM (incluye sondeo real de OBS→`pgm`).
    pub async fn status(&self) -> ProgramStatus {
        ProgramStatus {
            pgm_path: self.pgm_path.clone(),
            pgm_ingest_url: self.pgm_ingest_url.clone(),
            pgm_connected: self.pgm_connected().await,
            live: self.is_live(),
            targets: self.list(),
        }
    }

    /// ¿Hay un publisher en el path `pgm`? Consulta la API de MediaMTX.
    async fn pgm_connected(&self) -> bool {
        let url = format!("{}/v3/paths/get/{}", self.mediamtx_api, self.pgm_path);
        let client = reqwest::Client::new();
        match client.get(&url).send().await {
            Ok(resp) => resp
                .json::<serde_json::Value>()
                .await
                .ok()
                .and_then(|j| j.get("ready").and_then(|r| r.as_bool()))
                .unwrap_or(false),
            Err(_) => false,
        }
    }

    /// Añade un destino EN VIVO: lo registra y lanza su tarea de supervisión.
    /// Si el Fan-Out ya está al aire, empieza a empujar de inmediato sin tocar
    /// el PGM ni a los demás destinos.
    pub fn add(&self, input: RestreamInput) -> RestreamTarget {
        let id = format!("rt_{}", self.seq.fetch_add(1, Ordering::Relaxed));
        let url = match input.platform {
            Platform::Custom => input.url.unwrap_or_default(),
            p => p.ingest().to_string(),
        };
        let pusher = Arc::new(Pusher {
            id,
            platform: input.platform,
            label: input.platform.label().to_string(),
            url,
            key: input.stream_key,
            enabled: AtomicBool::new(true),
            removed: AtomicBool::new(false),
            status: RwLock::new("idle"),
        });
        self.targets.write().unwrap().push(pusher.clone());

        // Tarea de supervisión dedicada (vive lo que viva el destino).
        let live = self.live.clone();
        let pulse = self.pulse.clone();
        let ffmpeg = self.ffmpeg.clone();
        let input_url = self.pgm_ingest_url.clone();
        tauri::async_runtime::spawn(supervise(pusher.clone(), live, pulse, ffmpeg, input_url));

        let snap = pusher.snapshot();
        self.pulse.notify_waiters();
        snap
    }

    /// Quita un destino EN VIVO: marca su tarea para terminar (mata su ffmpeg)
    /// y lo saca de la lista. Cero impacto en el resto.
    pub fn remove(&self, id: &str) {
        if let Some(p) = self.targets.read().unwrap().iter().find(|p| p.id == id) {
            p.removed.store(true, Ordering::Relaxed);
        }
        self.targets.write().unwrap().retain(|p| p.id != id);
        self.pulse.notify_waiters();
    }

    /// Enciende/apaga el push a un destino sin borrarlo (su ffmpeg cae/levanta).
    pub fn toggle(&self, id: &str, enabled: bool) {
        if let Some(p) = self.targets.read().unwrap().iter().find(|p| p.id == id) {
            p.enabled.store(enabled, Ordering::Relaxed);
        }
        self.pulse.notify_waiters();
    }
}

/// Tiempo al aire a partir del cual una conexión se considera sana.
const STABLE_AFTER: Duration = Duration::from_secs(10);

/// Bucle de supervisión de UN destino. Es el guardián que garantiza el
/// aislamiento de fallos: respawnea ffmpeg con backoff si el destino cae, sin
/// que nada de esto escale al PGM ni a los demás pushers.
async fn supervise(
    p: Arc<Pusher>,
    live: Arc<AtomicBool>,
    pulse: Arc<Notify>,
    ffmpeg: Arc<RwLock<Option<PathBuf>>>,
    input_url: String,
) {
    let mut backoff = 1u64;
    let should_push = || {
        !p.removed.load(Ordering::Relaxed)
            && live.load(Ordering::Relaxed)
            && p.enabled.load(Ordering::Relaxed)
    };

    while !p.removed.load(Ordering::Relaxed) {
        // Nos apuntamos al pulso ANTES de leer el estado: si no, un GO LIVE que
        // caiga entre la lectura y la espera se perdería y el destino no arrancaría.
        let changed = pulse.notified();
        tokio::pin!(changed);
        changed.as_mut().enable();
        if !should_push() {
            p.set_status("idle");
            changed.await;
            continue;
        }

        let ff = ffmpeg.read().unwrap().clone();
        let Some(ff) = ff else {
            p.set_status("error"); // ffmpeg aún no resuelto (motor sin arrancar)
            wait_or_pulse(&pulse, Duration::from_secs(2)).await;
            continue;
        };

        let dest = format!("{}/{}", p.url, p.key);
        p.set_status("connecting");

        // -c copy: remux puro, sin recodificar. rw_timeout corta lecturas
        // colgadas del PGM. kill_on_drop garantiza que no queden ffmpeg zombies.
        let mut cmd = tokio::process::Command::new(&ff);
        cmd.args([
            "-nostdin",
            "-hide_banner",
            "-loglevel",
            "error",
            "-rw_timeout",
            "5000000",
            "-i",
            &input_url,
            "-c",
            "copy",
            "-f",
            "flv",
            &dest,
        ]);
        cmd.kill_on_drop(true);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }

        match cmd.spawn() {
            Ok(mut child) => {
                p.set_status("pushing");
                let started = std::time::Instant::now();
                loop {
                    // El pulso es global: solo matamos a ESTE hijo si el cambio
                    // le afecta. Tocar otro destino no debe cortar su directo.
                    let changed = pulse.notified();
                    tokio::pin!(changed);
                    changed.as_mut().enable();
                    if !should_push() {
                        let _ = child.kill().await;
                        break;
                    }
                    tokio::select! {
                        _ = child.wait() => {
                            // ffmpeg salió SOLO → el destino cayó (FB rechazó, red…).
                            // Aislado: ni el PGM ni los demás destinos se enteran.
                            p.set_status("retrying");
                            break;
                        }
                        _ = &mut changed => {}
                    }
                }
                if !should_push() {
                    continue;
                }
                // Solo una conexión que aguantó reinicia el backoff; un rechazo
                // inmediato debe seguir espaciando los reintentos.
                if started.elapsed() >= STABLE_AFTER {
                    backoff = 1;
                }
            }
            Err(_) => p.set_status("error"),
        }

        // Backoff exponencial (máx 15 s) antes de reintentar el destino caído.
        wait_or_pulse(&pulse, Duration::from_secs(backoff)).await;
        backoff = (backoff * 2).min(15);
    }

    p.set_status("idle");
}

/// Espera `dur` o hasta el próximo pulso, lo que ocurra antes (reacción rápida).
async fn wait_or_pulse(pulse: &Notify, dur: Duration) {
    tokio::select! {
        _ = tokio::time::sleep(dur) => {}
        _ = pulse.notified() => {}
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    fn custom(key: &str) -> RestreamInput {
        RestreamInput {
            platform: Platform::Custom,
            stream_key: key.into(),
            url: Some("rtmp://destino".into()),
        }
    }

    /// Un ffmpeg falso anota cada arranque: así contamos reinicios reales.
    #[tokio::test]
    async fn tocar_un_destino_no_reinicia_los_demas() {
        let dir = std::env::temp_dir().join(format!("blue-restream-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let log = dir.join("log");
        let bin = dir.join("ffmpeg");
        std::fs::write(&bin, format!("#!/bin/sh\nfor a; do :; done\necho \"$a\" >> '{}'\nexec sleep 30\n", log.display())).unwrap();
        std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o755)).unwrap();
        let starts = |k: &str| {
            std::fs::read_to_string(&log).unwrap_or_default().lines().filter(|l| l.ends_with(k)).count()
        };
        let pause = || tokio::time::sleep(Duration::from_millis(700));

        let r = Restream::new("http://127.0.0.1:1", "rtmp://127.0.0.1:1935", "pgm");
        r.set_ffmpeg_path(bin);
        r.add(custom("uno"));
        pause().await;
        assert_eq!(starts("uno"), 0, "no empuja antes de GO LIVE");
        r.go_live(true);
        pause().await;
        assert_eq!(starts("uno"), 1);

        let dos = r.add(custom("dos"));
        pause().await;
        r.toggle(&dos.id, false);
        pause().await;
        assert_eq!(starts("dos"), 1);
        assert_eq!(starts("uno"), 1, "el primer destino siguió al aire sin cortes");
        assert_eq!(r.list()[0].status, "pushing");
        assert_eq!(r.list()[1].status, "idle");

        r.go_live(false);
        pause().await;
        assert_eq!(r.list()[0].status, "idle");
        let _ = std::fs::remove_dir_all(&dir);
    }
}
