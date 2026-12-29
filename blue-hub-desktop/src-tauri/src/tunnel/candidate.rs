//! Auto-descubrimiento de candidatos ICE — silencioso y sin intervención.
//!
//! El usuario NO elige adaptadores: recolectamos solos.
//!   · HOST  → cada IP local no-loopback, emparejada con el puerto del socket de
//!             media. Cubre el caso LAN (el móvil en el mismo Wi-Fi que el Master).
//!   · SRFLX → lo que el mundo ve de nosotros, preguntándole a un servidor STUN.
//!             Cubre el caso remoto cuando el NAT es de cono.
//!
//! El candidato relay (TURN) NO se recolecta aquí: lo aportará el cliente TURN en
//! el siguiente incremento, usando las credenciales efímeras que ya acuña el
//! Rendezvous. La estructura ya lo contempla (variante Relay).

use std::net::SocketAddr;
use std::time::Duration;

use serde::Serialize;
use tokio::net::UdpSocket;
use tokio::time::timeout;

use super::stun;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum CandidateKind {
    Host,
    Srflx,
    Relay,
}

#[derive(Debug, Clone, Serialize)]
pub struct Candidate {
    pub kind: CandidateKind,
    pub addr: SocketAddr,
}

impl Candidate {
    /// Prioridad estilo ICE (RFC 8445 simplificado): host > srflx > relay. Sirve
    /// para ordenar las pruebas de conectividad (probamos lo más barato primero).
    pub fn priority(&self) -> u32 {
        let type_pref: u32 = match self.kind {
            CandidateKind::Host => 126,
            CandidateKind::Srflx => 100,
            CandidateKind::Relay => 0,
        };
        (type_pref << 24) | 0x00FF_FFFF
    }

    /// Forma de cable "ip:puerto:tipo" — compacta para el sobre de señalización.
    pub fn wire(&self) -> String {
        let k = match self.kind {
            CandidateKind::Host => "host",
            CandidateKind::Srflx => "srflx",
            CandidateKind::Relay => "relay",
        };
        format!("{}|{}", self.addr, k)
    }

    /// Parsea la forma de cable de vuelta a un Candidate (candidatos del Nodo).
    pub fn parse_wire(s: &str) -> Option<Candidate> {
        let (addr_s, kind_s) = s.split_once('|')?;
        let addr: SocketAddr = addr_s.parse().ok()?;
        let kind = match kind_s {
            "host" => CandidateKind::Host,
            "srflx" => CandidateKind::Srflx,
            "relay" => CandidateKind::Relay,
            _ => return None,
        };
        Some(Candidate { kind, addr })
    }
}

/// Recolecta todos los candidatos para un socket de media ya bound.
pub async fn gather(media: &UdpSocket, stun_servers: &[String]) -> Vec<Candidate> {
    let mut out = Vec::new();
    let local_port = match media.local_addr() {
        Ok(a) => a.port(),
        Err(_) => return out,
    };

    // ── HOST: cada IP local real (sin loopback ni link-local) con nuestro puerto.
    if let Ok(ifaces) = if_addrs::get_if_addrs() {
        for iface in ifaces {
            let ip = iface.ip();
            if iface.is_loopback() || ip.is_unspecified() {
                continue;
            }
            // Saltamos link-local IPv6 (fe80::) que no sirven para cruzar NAT.
            if let std::net::IpAddr::V6(v6) = ip {
                if (v6.segments()[0] & 0xffc0) == 0xfe80 {
                    continue;
                }
            }
            out.push(Candidate {
                kind: CandidateKind::Host,
                addr: SocketAddr::new(ip, local_port),
            });
        }
    }

    // ── SRFLX: preguntamos a cada STUN por nuestra dirección pública mapeada.
    for server in stun_servers {
        if let Some(addr) = query_srflx(media, server).await {
            // Evita duplicar si la srflx coincide con una host (no hay NAT).
            if !out.iter().any(|c| c.addr == addr) {
                out.push(Candidate {
                    kind: CandidateKind::Srflx,
                    addr,
                });
            }
        }
    }

    out
}

/// Un único Binding Request al STUN; espera la respuesta y extrae XOR-MAPPED.
async fn query_srflx(media: &UdpSocket, stun_server: &str) -> Option<SocketAddr> {
    let server: SocketAddr = resolve_first(stun_server).await?;
    let txn = stun::new_txn();
    let req = stun::binding_request(&txn);
    media.send_to(&req, server).await.ok()?;

    let mut buf = [0u8; 512];
    // 800 ms es de sobra en LAN/WAN; si el STUN no responde, seguimos sin srflx.
    let recv = timeout(Duration::from_millis(800), media.recv_from(&mut buf)).await;
    let (n, from) = recv.ok()?.ok()?;
    // Solo aceptamos la respuesta del servidor STUN que consultamos.
    if from != server {
        return None;
    }
    stun::parse_mapped(&buf[..n], &txn)
}

/// Resuelve "host:puerto" (acepta esquema `stun:`) a un SocketAddr.
async fn resolve_first(s: &str) -> Option<SocketAddr> {
    let hostport = s.strip_prefix("stun:").unwrap_or(s);
    // tokio::net::lookup_host hace la resolución sin bloquear el runtime.
    tokio::net::lookup_host(hostport).await.ok()?.next()
}
