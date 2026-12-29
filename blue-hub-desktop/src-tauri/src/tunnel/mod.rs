//! Capa de túnel ICE del Hub — el subsistema "Establecer Puente".
//!
//! Es un MÓDULO PARALELO al `create_room` directo-SRT existente (que sigue
//! sirviendo el caso LAN/Tailscale con authHook). Aquí vive el camino soberano:
//! Rendezvous propio + hole punching + (futuro) TURN, sin abrir puertos ni pedir
//! al usuario que configure red. La GUI solo llama a `tunnel_create_room()` y
//! escucha `tunnel://state`; toda la complejidad ICE queda encapsulada.
//!
//! Submódulos:
//!   · stun       → sobre STUN mínimo (RFC 5389) para srflx y punch.
//!   · candidate  → auto-descubrimiento silencioso de candidatos (host+srflx).
//!   · signaling  → cliente WSS del Rendezvous (protocolo de salas).
//!   · session    → máquina de estados: gather → negociar → punch → hand-off SRT.

mod candidate;
mod demux;
mod session;
mod signaling;
mod stun;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::Serialize;
use tauri::{AppHandle, Emitter};
use tokio::net::UdpSocket;
use tokio::time::timeout;

use crate::control_plane::ControlPlane;
use candidate::gather;
use demux::LinkTelemetry;
use session::Driver;
use signaling::{Incoming, Outgoing, Signaling};

/// Puerto del listener SRT local (MediaMTX) al que empalmamos el media del Nodo.
const SRT_LOCAL_PORT: u16 = crate::rooms::SRT_INGEST_PORT;
/// Tiempo máximo esperando que el Rendezvous acuñe la sala.
const CREATE_TIMEOUT: Duration = Duration::from_secs(8);

/// Traduce lo que escribe el operador (`puente.ejemplo.com`, `wss://…/rtc`) a la
/// URL del Rendezvous y al host que viaja en el Deep Link.
fn parse_server(input: &str) -> Result<(String, String), String> {
    let input = input.trim();
    let (scheme, rest) = match input.split_once("://") {
        Some(("ws", r)) => ("ws", r),
        Some(("wss" | "https", r)) => ("wss", r),
        Some(_) => return Err("dirección no válida: usa wss://".into()),
        None => ("wss", input),
    };
    let host = rest.split('/').next().unwrap_or_default();
    let valid = |c: char| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | ':');
    if host.is_empty() || !host.chars().all(valid) {
        return Err("escribe la dirección de tu servidor de encuentro".into());
    }
    // Sin TLS solo para pruebas en esta misma máquina.
    let name = host.split(':').next().unwrap_or_default();
    if scheme == "ws" && !matches!(name, "localhost" | "127.0.0.1") {
        return Err("el servidor de encuentro debe usar wss://".into());
    }
    Ok((format!("{scheme}://{host}/rtc"), host.to_string()))
}

/// STUN para descubrir la dirección pública; `BLUE_STUN_URLS` lo sobreescribe.
fn stun_servers() -> Vec<String> {
    std::env::var("BLUE_STUN_URLS")
        .map(|s| s.split(',').map(|x| x.trim().to_string()).collect())
        .unwrap_or_else(|_| vec!["stun:stun.l.google.com:19302".to_string()])
}

/// Estados que la GUI pinta como el "semáforo del puente".
#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum TunnelState {
    Idle,
    Gathering,
    Listening,
    PeerJoined,
    Punching,
    Connected,
    Failed,
}

/// Foto del túnel que devolvemos a la GUI y emitimos por `tunnel://state`.
#[derive(Debug, Clone, Serialize)]
pub struct TunnelSnapshot {
    pub state: TunnelState,
    pub room: Option<String>,
    /// `bluehub://<host>/<ROOM>?psk=<hex>` — lo que codifica el QR.
    pub deep_link: Option<String>,
    pub qr_svg: Option<String>,
    /// Llave pre-compartida (32B hex) de la sesión; deriva la passphrase SRT-AES.
    pub psk: Option<String>,
    /// Texto de diagnóstico legible para el panel.
    pub detail: Option<String>,
}

impl Default for TunnelSnapshot {
    fn default() -> Self {
        TunnelSnapshot {
            state: TunnelState::Idle,
            room: None,
            deep_link: None,
            qr_svg: None,
            psk: None,
            detail: None,
        }
    }
}

/// Identidad de una sala recién abierta.
struct RoomTicket {
    room: String,
    deep_link: String,
    qr_svg: String,
    psk: String,
}

/// Coordinador del túnel: estado compartido + emisión de eventos a la GUI.
pub struct TunnelManager {
    app: AppHandle,
    /// Tarea del puente vivo. Solo hay uno: abrir otro cierra el anterior.
    session: tokio::sync::Mutex<Option<tauri::async_runtime::JoinHandle<()>>>,
    snapshot: Mutex<TunnelSnapshot>,
    /// Control plane embebido: lo usamos para sembrar el path de la sala-túnel en
    /// MediaMTX con la passphrase SRT-AES = PSK (descifrado nativo al vuelo).
    control: Arc<ControlPlane>,
}

impl TunnelManager {
    pub fn new(app: AppHandle, control: Arc<ControlPlane>) -> TunnelManager {
        TunnelManager {
            app,
            session: tokio::sync::Mutex::new(None),
            snapshot: Mutex::new(TunnelSnapshot::default()),
            control,
        }
    }

    /// Foto actual del túnel (comando `tunnel_status`).
    pub fn snapshot(&self) -> TunnelSnapshot {
        self.snapshot.lock().unwrap().clone()
    }

    /// Muta el estado y lo empuja a la GUI por `tunnel://state`. Único punto de
    /// verdad: la sesión llama aquí en cada transición.
    pub fn set_state(&self, state: TunnelState, detail: Option<String>) {
        let snap = {
            let mut s = self.snapshot.lock().unwrap();
            s.state = state;
            s.detail = detail;
            s.clone()
        };
        let _ = self.app.emit("tunnel://state", snap);
    }

    /// Empuja la telemetría de enlaces bondeados al HUD por `tunnel://links`. La
    /// sesión la llama ~1 Hz con la foto del demuxer (jitter/paquetes por NIC).
    pub fn emit_links(&self, links: Vec<LinkTelemetry>) {
        let _ = self.app.emit("tunnel://links", links);
    }

    /// Libera la sala-túnel en MediaMTX (borra su path). La sesión la invoca al
    /// terminar sin media para no dejar paths huérfanos en la tabla.
    pub async fn release_room(&self, room: &str) {
        self.control.release_tunnel_room(room).await;
    }

    /// Fija los campos de identidad de la sala (al crearla) sin tocar el estado.
    fn set_room(&self, ticket: &RoomTicket) {
        let mut s = self.snapshot.lock().unwrap();
        s.room = Some(ticket.room.clone());
        s.deep_link = Some(ticket.deep_link.clone());
        s.qr_svg = Some(ticket.qr_svg.clone());
        s.psk = Some(ticket.psk.clone());
    }

    /// Cierra el puente vivo, libera su path en MediaMTX y vuelve a `Idle`.
    pub async fn close(&self) {
        let mut session = self.session.lock().await;
        self.stop(&mut session).await;
        self.set_state(TunnelState::Idle, None);
    }

    async fn stop(&self, session: &mut Option<tauri::async_runtime::JoinHandle<()>>) {
        if let Some(task) = session.take() {
            task.abort();
            let _ = task.await;
        }
        let old = std::mem::take(&mut *self.snapshot.lock().unwrap());
        if let Some(room) = old.room {
            self.release_room(&room).await;
        }
    }

    /// "Establecer Puente": abre la sala y queda a la escucha. El QR, el punch y el
    /// hand-off SRT se reportan por `tunnel://state`; un fallo también deja `Failed`.
    pub async fn create_room(self: &Arc<Self>, server: &str) -> Result<(), String> {
        let (ws_url, public_host) = parse_server(server)?;
        let mut session = self.session.lock().await;
        self.stop(&mut session).await;
        match self.open(&ws_url, &public_host).await {
            Ok(task) => {
                *session = Some(task);
                Ok(())
            }
            Err(e) => {
                self.set_state(TunnelState::Failed, Some(e.clone()));
                Err(e)
            }
        }
    }

    async fn open(
        self: &Arc<Self>,
        ws_url: &str,
        public_host: &str,
    ) -> Result<tauri::async_runtime::JoinHandle<()>, String> {
        self.set_state(TunnelState::Gathering, Some("buscando rutas de red".into()));

        // ── 1. Socket de media único + candidatos ──
        let media = UdpSocket::bind(("0.0.0.0", 0))
            .await
            .map_err(|e| format!("no se pudo abrir el socket de media: {e}"))?;
        let media = Arc::new(media);
        let local_candidates = gather(&media, &stun_servers()).await;
        if local_candidates.is_empty() {
            return Err("este equipo no tiene red".into());
        }

        // ── 2. Conectar al Rendezvous y abrir la sala ──
        let signaling = timeout(CREATE_TIMEOUT, Signaling::connect(ws_url))
            .await
            .map_err(|_| "el servidor de encuentro no responde".to_string())?
            .map_err(|e| e.to_string())?;
        signaling
            .send(Outgoing::CreateRoom)
            .await
            .map_err(|e| e.to_string())?;
        // Clonamos el envío ANTES de mover `events`: la sesión manda candidatos.
        let out = signaling.sender();
        let mut events = signaling.events;
        let room = timeout(CREATE_TIMEOUT, wait_room_created(&mut events))
            .await
            .ok()
            .flatten()
            .ok_or("el servidor de encuentro no creó la sala")?;

        // ── 3. PSK efímera, path cifrado en MediaMTX, Deep Link y QR ──
        // El path va ANTES del QR: sin su passphrase nadie podría publicar.
        let psk = crate::rooms::random_token(32); // 32 bytes → 64 hex
        self.control
            .provision_tunnel_path(&room, &psk)
            .await
            .map_err(|e| format!("el motor de video no está encendido: {e}"))?;
        let deep_link = format!("bluehub://{public_host}/{room}?psk={psk}");
        self.set_room(&RoomTicket {
            qr_svg: qr_svg(&deep_link)?,
            room,
            deep_link,
            psk,
        });
        self.set_state(TunnelState::Listening, Some("escanea el QR con el Nodo".into()));

        // ── 4. Máquina de estados en segundo plano ──
        let driver = Driver {
            manager: self.clone(),
            media,
            local_candidates,
            srt_local_port: SRT_LOCAL_PORT,
        };
        Ok(tauri::async_runtime::spawn(driver.run(events, out)))
    }
}

/// Espera el sobre `RoomCreated` ignorando ruido previo (Pong, etc.).
async fn wait_room_created(events: &mut tokio::sync::mpsc::Receiver<Incoming>) -> Option<String> {
    while let Some(ev) = events.recv().await {
        match ev {
            Incoming::RoomCreated { room, .. } => return Some(room),
            Incoming::Error { .. } | Incoming::Closed => return None,
            _ => continue,
        }
    }
    None
}

/// QR como SVG vectorial (mismo estilo que rooms.rs; cero deps JS en el cliente).
fn qr_svg(data: &str) -> Result<String, String> {
    use qrcode::render::svg;
    use qrcode::QrCode;
    let code = QrCode::new(data.as_bytes()).map_err(|e| e.to_string())?;
    Ok(code
        .render::<svg::Color>()
        .min_dimensions(220, 220)
        .quiet_zone(true)
        .dark_color(svg::Color("#0b1320"))
        .light_color(svg::Color("#ffffff"))
        .build())
}

#[cfg(test)]
mod tests {
    use super::parse_server;

    #[test]
    fn direccion_del_servidor() {
        let ok = |s: &str| parse_server(s).unwrap();
        let want = ("wss://p.ejemplo.com/rtc".to_string(), "p.ejemplo.com".to_string());
        assert_eq!(ok(" p.ejemplo.com "), want);
        assert_eq!(ok("https://p.ejemplo.com/"), want);
        assert_eq!(ok("wss://p.ejemplo.com/rtc"), want);
        assert_eq!(ok("ws://127.0.0.1:8080").0, "ws://127.0.0.1:8080/rtc");
        for bad in ["", "ws://p.ejemplo.com", "ftp://x", "a b", "u@host"] {
            assert!(parse_server(bad).is_err(), "{bad}");
        }
    }
}
