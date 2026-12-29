//! Máquina de estados de UNA sala: del descubrimiento al media en vivo.
//!
//! Hilo conductor (todo sobre UN único socket de media, demultiplexando STUN vs
//! SRT):
//!   1. GATHER     → candidatos host (NICs locales) + srflx (vía STUN).
//!   2. NEGOCIAR   → CreateRoom en el Rendezvous; al entrar el Nodo, intercambio
//!                   de candidatos por sobres opacos.
//!   3. PUNCH      → cruce de Binding Requests/Success para abrir los mapeos NAT
//!                   en ambos sentidos (somos a la vez probador y respondedor).
//!   4. HAND-OFF   → confirmado un par, empalmamos el socket de media con el
//!                   listener SRT local (MediaMTX en 127.0.0.1:8890): cada
//!                   datagrama que NO es STUN se reenvía a SRT y viceversa.
//!
//! El Rendezvous jamás ve media ni la PSK. La cripto SRT-AES la terminan el Nodo
//! y MediaMTX; aquí solo transportamos bytes (cifrados de punta a punta).

use std::collections::HashSet;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use tokio::net::UdpSocket;
use tokio::sync::mpsc;
use tokio::time::{interval, Instant};

use super::candidate::Candidate;
use super::demux::SrtlaDemux;
use super::signaling::{Incoming, Outgoing};
use super::stun;
use super::{TunnelManager, TunnelState};

/// Cadencia de reintento del punch: ráfagas cortas hasta confirmar un par.
const PUNCH_EVERY: Duration = Duration::from_millis(250);
/// Si en este tiempo no abrimos camino directo, marcamos Failed (sin TURN aún).
const PUNCH_DEADLINE: Duration = Duration::from_secs(20);
/// Cadencia con que empujamos la telemetría de enlaces bondeados al HUD (~1 Hz)
/// y podamos los enlaces muertos del mapa del demuxer.
const TELEMETRY_EVERY: Duration = Duration::from_millis(1000);
/// Sin un solo datagrama en este tiempo, el nodo se perdió y volvemos a escuchar.
const MEDIA_LOST_AFTER: Duration = Duration::from_secs(10);

/// Contexto que la sesión necesita para correr su bucle, ya con la sala abierta.
pub struct Driver {
    pub manager: Arc<TunnelManager>,
    pub media: Arc<UdpSocket>,
    pub local_candidates: Vec<Candidate>,
    pub srt_local_port: u16,
}

impl Driver {
    /// Bucle único: multiplexa señalización, media-socket y temporizadores. Vive
    /// hasta que el control muere o vencemos el deadline sin camino.
    pub async fn run(
        self,
        mut events: mpsc::Receiver<Incoming>,
        out: mpsc::Sender<Outgoing>,
    ) {
        let media = self.media.clone();
        let mut mbuf = [0u8; 2048];
        let mut sbuf = [0u8; 2048];

        // Identidad de la sala (para liberar su path en MediaMTX si nunca hay media).
        let room = self.manager.snapshot().room.unwrap_or_default();

        // Estado de la negociación/punch.
        let mut peer_id: Option<String> = None;
        let mut remote_cands: Vec<SocketAddr> = Vec::new();
        let mut sent_txns: HashSet<[u8; 12]> = HashSet::new();
        // Demuxer de bonding SRTLA: funde N enlaces (5G + Wi-Fi) → listener SRT
        // local. Se crea perezosamente al confirmar el primer camino o al recibir
        // el primer datagrama de media (lo que ocurra antes).
        let mut demux: Option<SrtlaDemux> = None;

        let mut punch = interval(PUNCH_EVERY);
        let mut telemetry = interval(TELEMETRY_EVERY);
        telemetry.tick().await; // primer tick inmediato: lo descartamos.
        // El plazo del punch corre desde que ENTRA el nodo, no desde que se abre la
        // sala: entre medias el operador puede tardar minutos en escanear el QR.
        let mut punching_since: Option<Instant> = None;
        let mut last_media: Option<Instant> = None;
        // Un canal cerrado devuelve None sin parar: dejamos de sondearlo.
        let mut control_open = true;

        loop {
            tokio::select! {
                // ── Señalización: peer entra / candidatos remotos / cierre ──
                ev = events.recv(), if control_open => {
                    match ev {
                        Some(Incoming::PeerJoined { peer }) => {
                            peer_id = Some(peer.clone());
                            punching_since = Some(Instant::now());
                            self.manager.set_state(
                                TunnelState::PeerJoined,
                                Some(format!("nodo {peer} en la sala")),
                            );
                            // Le mandamos NUESTROS candidatos para que pruebe.
                            self.offer_candidates(&out, Some(peer)).await;
                        }
                        Some(Incoming::Signal { from, data }) => {
                            let news = parse_remote_candidates(&data);
                            if !news.is_empty() {
                                for a in news {
                                    if !remote_cands.contains(&a) {
                                        remote_cands.push(a);
                                    }
                                }
                                if peer_id.is_none() {
                                    peer_id = Some(from);
                                    punching_since = Some(Instant::now());
                                }
                                if demux.is_none() {
                                    self.manager.set_state(
                                        TunnelState::Punching,
                                        Some(format!("{} candidatos remotos", remote_cands.len())),
                                    );
                                }
                            }
                        }
                        Some(Incoming::PeerLeft { .. }) => {
                            // El Nodo se fue: si no había media, volvemos a escuchar.
                            if demux.is_none() {
                                remote_cands.clear();
                                peer_id = None;
                                punching_since = None;
                                self.manager.set_state(
                                    TunnelState::Listening,
                                    Some("el nodo salió; esperando reconexión".into()),
                                );
                            }
                        }
                        Some(Incoming::Error { code, message }) => {
                            self.manager.set_state(
                                TunnelState::Failed,
                                Some(format!("rendezvous {code}: {message}")),
                            );
                            break;
                        }
                        Some(Incoming::Closed) | None => {
                            control_open = false;
                            // Sin control y sin media confirmada: no hay sala viable.
                            if demux.is_none() {
                                self.manager.set_state(
                                    TunnelState::Failed,
                                    Some("se cayó el canal de señalización".into()),
                                );
                                break;
                            }
                            // Si ya hay media directa, seguimos: el WSS ya no hace falta.
                        }
                        _ => {}
                    }
                }

                // ── Media socket: punch entrante/saliente o datagrama SRT ──
                r = media.recv_from(&mut mbuf) => {
                    if let Ok((n, from)) = r {
                        let pkt = &mbuf[..n];
                        if stun::looks_like_stun(pkt) {
                            // Una respuesta tardía del servidor STUN no es el nodo.
                            if !self.handle_stun(pkt, from, &media, &sent_txns).await {
                                continue;
                            }
                            // Recibir STUN válido de `from` ya prueba el camino:
                            // levantamos el demuxer en cuanto hay UN par confirmado.
                            ensure_demux(
                                &mut demux,
                                self.srt_local_port,
                                &self.manager,
                                format!("camino directo con {from}"),
                            )
                            .await;
                        } else {
                            // Media (SRT) del Nodo. Puede llegar por CUALQUIER NIC
                            // bondeada (origen distinto por enlace); el demuxer lo
                            // funde al listener SRT local sin reordenar ni demorar.
                            ensure_demux(
                                &mut demux,
                                self.srt_local_port,
                                &self.manager,
                                format!("media en vivo desde {from}"),
                            )
                            .await;
                            last_media = Some(Instant::now());
                            if let Some(ref d) = demux {
                                d.ingest(pkt, from).await;
                            }
                        }
                    }
                }

                // ── Listener SRT local → Nodo (retorno SRT replicado) ──
                // El control (ACK/NAK) sale por TODOS los enlaces frescos: si una NIC
                // quedó asimétrica, otra carga el ACK y SRT no se atasca. Los ACK
                // duplicados son idempotentes para SRT.
                r = recv_return_opt(&demux, &mut sbuf) => {
                    if let (Ok(n), Some(d)) = (r, demux.as_ref()) {
                        for dst in d.fresh_links() {
                            let _ = media.send_to(&sbuf[..n], dst).await;
                        }
                    }
                }

                // ── Telemetría del bonding al HUD + poda de enlaces muertos ──
                _ = telemetry.tick() => {
                    if let Some(ref d) = demux {
                        d.prune();
                        self.manager.emit_links(d.telemetry());
                    }
                    if demux.is_none() && punching_since.is_some_and(|t| t.elapsed() > PUNCH_DEADLINE) {
                        self.manager.set_state(
                            TunnelState::Failed,
                            Some("sin camino directo en 20 s (relevo TURN pendiente)".into()),
                        );
                        break;
                    }
                    if last_media.is_some_and(|t| t.elapsed() > MEDIA_LOST_AFTER) {
                        demux = None;
                        last_media = None;
                        punching_since = None;
                        if !control_open {
                            self.manager.set_state(
                                TunnelState::Failed,
                                Some("se perdió la señal del nodo".into()),
                            );
                            break;
                        }
                        self.manager.set_state(
                            TunnelState::Listening,
                            Some("se perdió la señal; esperando al nodo".into()),
                        );
                    }
                }

                // ── Ráfaga de punch hacia cada candidato remoto ──
                _ = punch.tick() => {
                    if demux.is_none() && !remote_cands.is_empty() {
                        for dst in &remote_cands {
                            let txn = stun::new_txn();
                            sent_txns.insert(txn);
                            let req = stun::binding_request(&txn);
                            let _ = media.send_to(&req, dst).await;
                        }
                        // Acotamos la memoria de txns; basta con las últimas.
                        if sent_txns.len() > 256 {
                            sent_txns.clear();
                        }
                    }
                }

            }
        }

        // Salimos del bucle sin que jamás llegara media: liberamos el path-túnel
        // que sembramos en MediaMTX para no dejar paths huérfanos en la tabla.
        if demux.is_none() && !room.is_empty() {
            self.manager.release_room(&room).await;
        }
    }

    /// Envía nuestros candidatos locales como un sobre opaco para el Nodo.
    async fn offer_candidates(&self, out: &mpsc::Sender<Outgoing>, to: Option<String>) {
        let wires: Vec<String> = self.local_candidates.iter().map(|c| c.wire()).collect();
        let data = serde_json::json!({ "kind": "candidates", "list": wires });
        let _ = out.send(Outgoing::Signal { to, data }).await;
    }

    /// Respuesta de STUN: si es Request, contestamos Success (que el Nodo cierre
    /// su prueba); si es Success con un txn nuestro, el camino quedó verificado.
    /// Devuelve si el paquete demuestra un camino con el Nodo.
    async fn handle_stun(
        &self,
        pkt: &[u8],
        from: SocketAddr,
        media: &UdpSocket,
        sent_txns: &HashSet<[u8; 12]>,
    ) -> bool {
        match stun::message_type(pkt) {
            stun::BINDING_REQUEST => {
                let txn = stun::txn_of(pkt);
                let resp = stun::binding_success(&txn, from);
                let _ = media.send_to(&resp, from).await;
                true
            }
            stun::BINDING_SUCCESS => {
                let txn = stun::txn_of(pkt);
                // Validamos que sea respuesta a UNA de nuestras pruebas.
                sent_txns.contains(&txn)
            }
            _ => false,
        }
    }
}

/// Levanta el demuxer de bonding (puente al listener SRT local) la PRIMERA vez que
/// hay un par confirmado o llega media. Idempotente: si ya existe, no hace nada.
/// Al crearlo, transiciona el túnel a `Connected`.
async fn ensure_demux(
    demux: &mut Option<SrtlaDemux>,
    srt_local_port: u16,
    manager: &TunnelManager,
    detail: String,
) {
    if demux.is_some() {
        return;
    }
    match SrtlaDemux::connect(srt_local_port).await {
        Ok(d) => {
            *demux = Some(d);
            manager.set_state(TunnelState::Connected, Some(detail));
        }
        Err(e) => {
            eprintln!("[srtla_rec] no se pudo abrir el puente SRT local: {e}");
        }
    }
}

/// `recv` del retorno SRT opcional: si aún no hay demuxer, esta rama del select
/// nunca resuelve (se queda `pending`), de modo que no compite por el `await`.
async fn recv_return_opt(demux: &Option<SrtlaDemux>, buf: &mut [u8]) -> std::io::Result<usize> {
    match demux {
        Some(d) => d.recv_return(buf).await,
        None => std::future::pending().await,
    }
}

/// Extrae candidatos del sobre `{ "kind":"candidates", "list":[ "ip:port|kind" ] }`.
fn parse_remote_candidates(data: &serde_json::Value) -> Vec<SocketAddr> {
    let mut out = Vec::new();
    if data.get("kind").and_then(|k| k.as_str()) != Some("candidates") {
        return out;
    }
    if let Some(list) = data.get("list").and_then(|l| l.as_array()) {
        for item in list {
            if let Some(w) = item.as_str() {
                if let Some(c) = Candidate::parse_wire(w) {
                    out.push(c.addr);
                }
            }
        }
    }
    out
}
