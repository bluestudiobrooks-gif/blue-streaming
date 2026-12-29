//! srtla_rec — el Demuxer de Bonding del Hub.
//!
//! El Nodo (Android) rocía UN único flujo SRT sobre varias NIC físicas (5G +
//! Wi-Fi), cada una llegando por un camino ICE distinto y, por tanto, con un
//! `SocketAddr` de origen distinto y un DESFASE temporal propio (jitter masivo
//! entre redes). Este módulo es el espejo exacto del muxer del Nodo:
//!
//!   N enlaces (origen distinto) ──┐
//!   ▼  ingest()                   │  funde TODO a un único socket de loopback
//!   ┌──────────────┐   send()     ▼
//!   │  SrtlaDemux  │ ───────────▶ 127.0.0.1:8890  (listener SRT de MediaMTX)
//!   └──────────────┘ ◀───────────  retorno SRT (ACK/NAK)
//!        │  fresh_links()          ▲
//!        └── replica el retorno por TODOS los enlaces vivos
//!
//! Decisión de arquitecto (clave): NO reordenamos aquí. El Nodo preserva las
//! secuencias SRT al rociar; el reensamblado/des-jitter lo hace el BUFFER del
//! receptor SRT (TSBPD) DENTRO de MediaMTX, que es el verdadero extremo SRT. Si
//! añadiéramos un buffer de reordenado en Rust pelearíamos contra el ARQ de SRT
//! y sumaríamos latencia. Nuestro trabajo es UNO: fundir cada datagrama AL VUELO,
//! sin pérdida y sin demora, para que llegue dentro de la ventana de latencia de
//! SRT. El jitter que medimos aquí es PURA telemetría para el HUD del operador.
//!
//! La cripto SRT-AES la termina MediaMTX (configurado con la passphrase = PSK).
//! Entre el demuxer y MediaMTX el tráfico viaja por loopback del MISMO host de
//! confianza; ningún relay/TURN remoto ve un frame en claro.

use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;
use tokio::net::UdpSocket;

/// Un enlace se considera VIVO (apto para recibir el retorno SRT) si trajo
/// tráfico del Nodo dentro de esta ventana. Por encima, dejó de bondear.
const FRESH_WINDOW: Duration = Duration::from_millis(2000);
/// Pasada esta inactividad, el enlace se PODA del mapa (telemetría limpia).
const PRUNE_AFTER: Duration = Duration::from_millis(10_000);
/// Suavizado de la EMA de jitter (mayor = más estable, menos reactiva).
const JITTER_EMA_DEN: f64 = 16.0;

/// Estado por enlace bondeado. Un enlace = un `SocketAddr` de origen distinto
/// (cada NIC del Nodo aterra en un mapeo NAT propio).
struct LinkStat {
    first_seen: Instant,
    last_rx: Instant,
    /// Para el cálculo de jitter inter-arribo.
    last_arrival: Instant,
    last_interval_ms: Option<f64>,
    /// EMA del jitter inter-arribo (ms). Proxy de la inestabilidad del enlace.
    jitter_ms: f64,
    packets: u64,
    bytes: u64,
}

impl LinkStat {
    fn new(now: Instant) -> Self {
        LinkStat {
            first_seen: now,
            last_rx: now,
            last_arrival: now,
            last_interval_ms: None,
            jitter_ms: 0.0,
            packets: 0,
            bytes: 0,
        }
    }

    /// Registra un arribo: refresca salud y actualiza el jitter EMA.
    fn record(&mut self, now: Instant, len: usize) {
        let interval_ms = now.saturating_duration_since(self.last_arrival).as_secs_f64() * 1000.0;
        if let Some(prev) = self.last_interval_ms {
            // Variación del espaciado entre llegadas: el latido del jitter.
            let d = (interval_ms - prev).abs();
            self.jitter_ms += (d - self.jitter_ms) / JITTER_EMA_DEN;
        }
        self.last_interval_ms = Some(interval_ms);
        self.last_arrival = now;
        self.last_rx = now;
        self.packets += 1;
        self.bytes += len as u64;
    }
}

/// Foto de un enlace para el HUD (serializa a JS por `tunnel://links`).
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LinkTelemetry {
    /// "ip:port" del mapeo NAT del enlace (solo para mostrar).
    pub addr: String,
    pub packets: u64,
    pub bytes: u64,
    /// Jitter inter-arribo suavizado (ms).
    pub jitter_ms: f64,
    /// Vivo si bondeó dentro de la ventana de frescura.
    pub alive: bool,
    /// Milisegundos desde el último datagrama (envejecimiento).
    pub idle_ms: u64,
    /// Milisegundos desde que el enlace se sumó al bonding (antigüedad).
    pub uptime_ms: u64,
}

/// El demuxer de bonding: funde N enlaces a UN listener SRT local.
pub struct SrtlaDemux {
    /// Socket "puente" hacia el listener SRT de MediaMTX (connect a loopback:
    /// a partir de ahí `send`/`recv` hablan solo con SRT, sin redirigir destino).
    srt: Arc<UdpSocket>,
    /// Enlaces vivos indexados por su origen NAT. `std::sync::Mutex`: las secciones
    /// críticas son cortas y NUNCA cruzan un `.await` (convención del repo).
    links: Mutex<HashMap<SocketAddr, LinkStat>>,
}

impl SrtlaDemux {
    /// Abre el puente hacia el listener SRT local (MediaMTX en 127.0.0.1:port).
    pub async fn connect(srt_local_port: u16) -> std::io::Result<SrtlaDemux> {
        let sock = UdpSocket::bind(("0.0.0.0", 0)).await?;
        let dst: SocketAddr = ([127, 0, 0, 1], srt_local_port).into();
        sock.connect(dst).await?;
        Ok(SrtlaDemux {
            srt: Arc::new(sock),
            links: Mutex::new(HashMap::new()),
        })
    }

    /// Plano de datos NODO→HUB: registra el enlace y funde el datagrama al
    /// listener SRT. El forward va FUERA del lock (las estadísticas se actualizan
    /// en una sección crítica corta y sin await).
    pub async fn ingest(&self, pkt: &[u8], from: SocketAddr) {
        let now = Instant::now();
        let first = {
            let mut links = self.links.lock().unwrap();
            match links.get_mut(&from) {
                Some(l) => {
                    l.record(now, pkt.len());
                    false
                }
                None => {
                    let mut l = LinkStat::new(now);
                    l.record(now, pkt.len());
                    links.insert(from, l);
                    true
                }
            }
        };
        if first {
            eprintln!("[srtla_rec] enlace BONDEADO {from} (total={})", self.link_count());
        }
        // Fundido transparente: cero copia de payload, cero reordenado.
        let _ = self.srt.send(pkt).await;
    }

    /// Plano de retorno HUB→NODO: lee un datagrama SRT (ACK/NAK) que MediaMTX
    /// devolvió por el loopback. La replicación al/los enlace(s) la hace el
    /// llamante con `fresh_links()` sobre el socket de media.
    pub async fn recv_return(&self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.srt.recv(buf).await
    }

    /// Enlaces VIVOS para replicar el retorno SRT. Replicamos el control (ligero:
    /// ACK/NAK) por TODOS los enlaces frescos: si una NIC quedó asimétrica (sube
    /// pero su retorno está roto), otra carga el ACK y SRT no se atasca. El Nodo
    /// acepta el retorno por cualquier enlace (su IngressLoop), y los duplicados
    /// de ACK son idempotentes para SRT.
    pub fn fresh_links(&self) -> Vec<SocketAddr> {
        let now = Instant::now();
        let links = self.links.lock().unwrap();
        links
            .iter()
            .filter(|(_, l)| now.saturating_duration_since(l.last_rx) <= FRESH_WINDOW)
            .map(|(addr, _)| *addr)
            .collect()
    }

    /// Poda enlaces inactivos hace mucho (mantiene el mapa y el HUD limpios).
    pub fn prune(&self) {
        let now = Instant::now();
        self.links
            .lock()
            .unwrap()
            .retain(|_, l| now.saturating_duration_since(l.last_rx) <= PRUNE_AFTER);
    }

    /// Foto de todos los enlaces para el HUD del operador.
    pub fn telemetry(&self) -> Vec<LinkTelemetry> {
        let now = Instant::now();
        let links = self.links.lock().unwrap();
        let mut out: Vec<LinkTelemetry> = links
            .iter()
            .map(|(addr, l)| {
                let idle = now.saturating_duration_since(l.last_rx);
                LinkTelemetry {
                    addr: addr.to_string(),
                    packets: l.packets,
                    bytes: l.bytes,
                    jitter_ms: (l.jitter_ms * 100.0).round() / 100.0,
                    alive: idle <= FRESH_WINDOW,
                    idle_ms: idle.as_millis() as u64,
                    uptime_ms: now.saturating_duration_since(l.first_seen).as_millis() as u64,
                }
            })
            .collect();
        drop(links); // soltamos el lock antes de ordenar (sección crítica mínima)
        // Orden estable por dirección: el HUD no "salta" de fila entre ticks.
        out.sort_by(|a, b| a.addr.cmp(&b.addr));
        out
    }

    fn link_count(&self) -> usize {
        self.links.lock().unwrap().len()
    }
}
