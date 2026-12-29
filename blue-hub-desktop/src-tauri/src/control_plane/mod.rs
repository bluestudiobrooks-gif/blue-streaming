//! Control plane embebido (Axum): authHook + WebSocket háptico + Autopiloto.
//! Vive dentro del core Rust de Tauri; sin runtime extra, bajo consumo.

mod auth_hook;
mod autopilot;
pub mod protocol;
pub mod restream;
mod store;
mod telemetry_ws;

use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, RwLock};

use anyhow::Result;
use axum::routing::{get, post};
use axum::Router;
use serde::Serialize;
use tokio::sync::mpsc;

use protocol::{Envelope, NodeMode};
use restream::{ProgramStatus, Restream, RestreamInput, RestreamTarget};
use store::KeyStore;

/// Salida RTMP local de MediaMTX (loopback). OBS publica el Master PGM aquí.
const RTMP_LOCAL_BASE: &str = "rtmp://127.0.0.1:1935";
/// Path reservado del Programa: la señal final que OBS devuelve para el Fan-Out.
pub(super) const PGM_PATH: &str = "pgm";

/// Un nodo móvil conectado por WebSocket.
struct NodeHandle {
    node_id: String,
    /// Tag Táctico declarado en el Hello: cámara propia vs Field Relay.
    mode: NodeMode,
    /// Firma del hardware tras el relay (p.ej. "dji_drone", "obsbot").
    device_signature: String,
    tx: mpsc::UnboundedSender<Envelope>,
}

/// Configuración granular que el operador impone a una fuente desde el panel.
#[derive(Debug, Clone, Serialize)]
pub struct SourceConfig {
    /// Si está en false, el Stream Manager toma el control manual total y el
    /// Autopiloto de Degradación NO toca esta sala.
    pub autopilot_enabled: bool,
    /// Tope de bitrate impuesto por el operador (kbps). None = sin tope manual.
    pub bitrate_cap_kbps: Option<u32>,
}

impl Default for SourceConfig {
    fn default() -> Self {
        Self { autopilot_enabled: true, bitrate_cap_kbps: None }
    }
}

pub struct ControlPlane {
    pub keys: KeyStore,
    /// Motor de Restream/Simulcast: orquesta el push a plataformas externas.
    pub restream: Restream,
    nodes: RwLock<HashMap<String, NodeHandle>>, // clave = room
    /// Config por sala impuesta desde el Stream Manager (perillas del operador).
    configs: RwLock<HashMap<String, SourceConfig>>,
    /// Salas-túnel (ICE+SRTLA) provisionadas: su autenticación es la posesión de
    /// la passphrase SRT-AES (handshake KM en MediaMTX), no una llave en el
    /// streamid. El authHook consulta este conjunto para aceptar su publish.
    tunnel_rooms: RwLock<HashSet<String>>,
    out_seq: AtomicU64,
    mediamtx_api: String,
}

impl ControlPlane {
    pub fn new(mediamtx_api: impl Into<String>) -> Self {
        let api: String = mediamtx_api.into();
        Self {
            keys: KeyStore::new(),
            restream: Restream::new(api.clone(), RTMP_LOCAL_BASE, PGM_PATH),
            nodes: RwLock::new(HashMap::new()),
            configs: RwLock::new(HashMap::new()),
            tunnel_rooms: RwLock::new(HashSet::new()),
            out_seq: AtomicU64::new(1),
            mediamtx_api: api,
        }
    }

    pub fn next_seq(&self) -> u64 {
        self.out_seq.fetch_add(1, Ordering::Relaxed)
    }

    pub fn mediamtx_api(&self) -> &str {
        &self.mediamtx_api
    }

    // ── Salas-túnel (ICE + SRTLA) ───────────────────────────────────────────
    //
    // El túnel soberano NO lleva llave efímera en el streamid: el Nodo publica con
    // `publish:room_xxxxxxxx` y la SEGURIDAD la da el cifrado SRT-AES extremo-a-
    // extremo. El terminador SRT real es MediaMTX, así que aquí, ANTES de que el
    // Nodo conecte, sembramos su path con la passphrase = PSK del QR. La posesión
    // de esa passphrase (validada por el handshake de Key Material de SRT) ES la
    // autenticación; el authHook solo necesita saber que la sala es de túnel.

    /// Siembra el path de una sala-túnel en MediaMTX con la passphrase SRT-AES = PSK
    /// y lo registra para que el authHook acepte su publish. DEBE invocarse ANTES de
    /// que el Nodo conecte: mutar un path con publisher vivo lo desconecta (caveat
    /// conocido de MediaMTX), y la latencia humana de escanear el QR nos da ese
    /// margen de sobra.
    pub async fn provision_tunnel_path(&self, room: &str, psk: &str) -> Result<()> {
        let url = format!("{}/v3/config/paths/add/{}", self.mediamtx_api, room);
        // `source: publisher` = el path acepta una publicación entrante; la
        // passphrase arma el descifrado AES al vuelo dentro del terminador SRT.
        let body = serde_json::json!({
            "source": "publisher",
            "srtPublishPassphrase": psk,
        });
        let client = reqwest::Client::new();
        let resp = client.post(&url).json(&body).send().await?;
        if !resp.status().is_success() {
            let code = resp.status();
            let detail = resp.text().await.unwrap_or_default();
            anyhow::bail!("MediaMTX rechazó add path {room}: {code} {detail}");
        }
        // Solo AHORA, con la passphrase armada, el authHook puede aceptarla sin llave.
        self.tunnel_rooms.write().unwrap().insert(room.to_string());
        eprintln!("[control_plane] sala-túnel provisionada path={room} (SRT-AES armado)");
        Ok(())
    }

    /// ¿Es `room` una sala-túnel provisionada? Lo consulta el authHook para dejar
    /// pasar el publish sin llave (la passphrase ya es la puerta).
    pub fn is_tunnel_room(&self, room: &str) -> bool {
        self.tunnel_rooms.read().unwrap().contains(room)
    }

    /// Libera una sala-túnel: la olvida y borra su path en MediaMTX (deja la tabla
    /// de paths limpia). Best-effort: si la red al API falla, el olvido local basta.
    pub async fn release_tunnel_room(&self, room: &str) {
        let known = self.tunnel_rooms.write().unwrap().remove(room);
        if !known {
            return;
        }
        let url = format!("{}/v3/config/paths/delete/{}", self.mediamtx_api, room);
        let client = reqwest::Client::new();
        let _ = client.delete(&url).send().await;
    }

    fn register_node(
        &self,
        room: String,
        node_id: String,
        mode: NodeMode,
        device_signature: String,
        tx: mpsc::UnboundedSender<Envelope>,
    ) {
        self.nodes.write().unwrap().insert(
            room,
            NodeHandle { node_id, mode, device_signature, tx },
        );
    }

    /// Tag Táctico de la sala: (modo, firma de hardware). Lo lee el panel para
    /// elegir iconografía y advertir si los controles de formato podrían no
    /// aplicar (un dron externo no obedece una inyección de resolución).
    pub fn node_tag(&self, room: &str) -> Option<(NodeMode, String)> {
        self.nodes
            .read()
            .unwrap()
            .get(room)
            .map(|h| (h.mode, h.device_signature.clone()))
    }

    fn unregister_node(&self, room: &str) {
        self.nodes.write().unwrap().remove(room);
    }

    fn node_id_for(&self, room: &str) -> Option<String> {
        self.nodes.read().unwrap().get(room).map(|h| h.node_id.clone())
    }

    /// Empuja un mensaje al nodo de una sala (lo usa el Autopiloto).
    fn send_to_room(&self, room: &str, env: Envelope) -> bool {
        self.nodes
            .read()
            .unwrap()
            .get(room)
            .map(|h| h.tx.send(env).is_ok())
            .unwrap_or(false)
    }

    // ── Control granular desde el Stream Manager ────────────────────────────

    /// Config efectiva de una sala (default = autopiloto on, sin tope manual).
    pub fn source_config(&self, room: &str) -> SourceConfig {
        self.configs.read().unwrap().get(room).cloned().unwrap_or_default()
    }

    /// El Autopiloto consulta esto para saber si debe ignorar una sala.
    pub fn autopilot_enabled(&self, room: &str) -> bool {
        self.configs
            .read()
            .unwrap()
            .get(room)
            .map(|c| c.autopilot_enabled)
            .unwrap_or(true)
    }

    /// El operador enciende/apaga el Autopiloto de esta cámara.
    pub fn set_autopilot_enabled(&self, room: &str, enabled: bool) {
        self.configs
            .write()
            .unwrap()
            .entry(room.to_string())
            .or_default()
            .autopilot_enabled = enabled;
    }

    /// Aplica un tope de bitrate manual: lo persiste y lo empuja al nodo ya.
    /// Devuelve true si el nodo estaba conectado y recibió la orden.
    pub fn apply_bitrate_cap(&self, room: &str, cap_kbps: Option<u32>) -> bool {
        self.configs
            .write()
            .unwrap()
            .entry(room.to_string())
            .or_default()
            .bitrate_cap_kbps = cap_kbps;

        match cap_kbps {
            Some(cap) => {
                let node = self.node_id_for(room).unwrap_or_default();
                let env = Envelope::set_bitrate(room, &node, self.next_seq(), cap, true);
                self.send_to_room(room, env)
            }
            None => false, // quitar el tope no requiere empujar nada al nodo
        }
    }

    /// Inyección de retorno: fuerza resolución + FPS en la cámara remota.
    /// Empuja un command:set_format (qos:1) al nodo si está conectado.
    pub fn set_video_format(&self, room: &str, width: u32, height: u32, fps: u32) -> bool {
        let node = self.node_id_for(room).unwrap_or_default();
        let env = Envelope::set_video_format(room, &node, self.next_seq(), width, height, fps);
        self.send_to_room(room, env)
    }

    // ── Motor de Fan-Out (Restream / El Flujo Pro) ──────────────────────────

    /// Estado del Módulo Master PGM (incluye sondeo de OBS→`pgm` en MediaMTX).
    pub async fn restream_status(&self) -> ProgramStatus {
        self.restream.status().await
    }

    /// Master GO LIVE / STOP del Fan-Out completo.
    pub fn restream_go_live(&self, live: bool) {
        self.restream.go_live(live);
    }

    pub fn restream_add(&self, input: RestreamInput) -> RestreamTarget {
        self.restream.add(input)
    }

    pub fn restream_remove(&self, id: &str) {
        self.restream.remove(id);
    }

    pub fn restream_toggle(&self, id: &str, enabled: bool) {
        self.restream.toggle(id, enabled);
    }

    /// Expulsa una fuente: revoca su llave, ordena al nodo parar y corta la
    /// conexión SRT viva en MediaMTX. Es la palanca de emergencia del operador.
    pub async fn kick(&self, room: &str) -> Result<bool> {
        // 1. Revoca la llave: aunque la cámara reintente, el authHook la frena.
        self.keys.revoke(room);

        // 2. Ordena al nodo detener la publicación (si sigue en línea por WS).
        if let Some(node) = self.node_id_for(room) {
            let env = Envelope::stop_publish(room, &node, self.next_seq(), "operator_kick");
            self.send_to_room(room, env);
        }

        // 3. Corta la conexión SRT viva: busca su id por path y la patea.
        let client = reqwest::Client::new();
        let list_url = format!("{}/v3/srtconns/list", self.mediamtx_api);
        let mut kicked = false;
        if let Ok(resp) = client.get(&list_url).send().await {
            if let Ok(json) = resp.json::<serde_json::Value>().await {
                if let Some(items) = json.get("items").and_then(|v| v.as_array()) {
                    for it in items {
                        if it.get("path").and_then(|p| p.as_str()) == Some(room) {
                            if let Some(id) = it.get("id").and_then(|i| i.as_str()) {
                                let kick_url =
                                    format!("{}/v3/srtconns/kick/{}", self.mediamtx_api, id);
                                let _ = client.post(&kick_url).send().await;
                                kicked = true;
                            }
                        }
                    }
                }
            }
        }

        // 4. Olvida el nodo y su config: la sala queda limpia.
        self.unregister_node(room);
        self.configs.write().unwrap().remove(room);
        // 5. Si era sala-túnel, borra también su path provisionado en MediaMTX.
        self.release_tunnel_room(room).await;
        Ok(kicked)
    }
}

fn router(cp: Arc<ControlPlane>) -> Router {
    Router::new()
        .route("/auth", post(auth_hook::handle)) // authHook de MediaMTX
        .route("/internal/event", post(auth_hook::handle_event))
        .route("/ws", get(telemetry_ws::handle)) // WebSocket háptico
        .with_state(cp)
}

/// Abre el servidor HTTP/WS y lanza el Autopiloto. Falla si el puerto está ocupado.
pub async fn spawn(cp: Arc<ControlPlane>, addr: SocketAddr) -> Result<()> {
    let listener = tokio::net::TcpListener::bind(addr).await?;
    let app = router(cp.clone());
    tauri::async_runtime::spawn(async move {
        if let Err(e) = axum::serve(listener, app).await {
            eprintln!("[control_plane] error del servidor: {e}");
        }
    });
    tauri::async_runtime::spawn(autopilot::run(cp));
    Ok(())
}
