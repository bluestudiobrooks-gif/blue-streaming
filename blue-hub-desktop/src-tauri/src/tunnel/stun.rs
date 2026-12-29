//! STUN binding mínimo (RFC 5389) — lo JUSTO para dos cosas:
//!   1. Descubrir el candidato reflexivo (srflx): "¿con qué IP:puerto me ve el
//!      mundo?" enviando un Binding Request a un servidor STUN.
//!   2. El "punch": las pruebas de conectividad ICE son Binding Requests que
//!      cruzamos con el Nodo para abrir los mapeos NAT en ambos sentidos.
//!
//! No dependemos de ninguna lib WebRTC: STUN es un protocolo compacto y aquí
//! implementamos solo el sobre que necesitamos. La integridad de mensaje
//! (MESSAGE-INTEGRITY/short-term creds) queda marcada como endurecimiento — el
//! punch base funciona sin ella contra nuestro propio par.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

const MAGIC_COOKIE: u32 = 0x2112_A442;
pub const BINDING_REQUEST: u16 = 0x0001;
pub const BINDING_SUCCESS: u16 = 0x0101;
const ATTR_XOR_MAPPED_ADDRESS: u16 = 0x0020;
const HEADER_LEN: usize = 20;

/// Identificador de transacción de 96 bits, aleatorio criptográfico.
pub fn new_txn() -> [u8; 12] {
    let mut b = [0u8; 12];
    getrandom::getrandom(&mut b).expect("getrandom no disponible");
    b
}

/// ¿El datagrama parece STUN? Demultiplexado STUN-vs-media sobre el mismo socket:
/// los 2 bits altos en 0 y el magic cookie en su sitio. SRT no cumple esto, así
/// que distinguimos señalización de media sin ambigüedad.
pub fn looks_like_stun(buf: &[u8]) -> bool {
    buf.len() >= HEADER_LEN
        && (buf[0] & 0xC0) == 0
        && buf[4..8] == MAGIC_COOKIE.to_be_bytes()
}

/// Tipo de mensaje STUN (primeros 2 bytes).
pub fn message_type(buf: &[u8]) -> u16 {
    u16::from_be_bytes([buf[0], buf[1]])
}

/// Extrae el transaction id de un mensaje STUN.
pub fn txn_of(buf: &[u8]) -> [u8; 12] {
    let mut t = [0u8; 12];
    t.copy_from_slice(&buf[8..20]);
    t
}

/// Construye un Binding Request sin atributos (gather srflx y prueba de punch).
pub fn binding_request(txn: &[u8; 12]) -> Vec<u8> {
    let mut m = Vec::with_capacity(HEADER_LEN);
    m.extend_from_slice(&BINDING_REQUEST.to_be_bytes());
    m.extend_from_slice(&0u16.to_be_bytes()); // length = 0 (sin atributos)
    m.extend_from_slice(&MAGIC_COOKIE.to_be_bytes());
    m.extend_from_slice(txn);
    m
}

/// Construye un Binding Success que devuelve la dirección vista (XOR-MAPPED).
/// Lo usamos como RESPONDER: cuando el Nodo nos manda su prueba, le contestamos
/// para que SU comprobación de conectividad tenga éxito.
pub fn binding_success(txn: &[u8; 12], mapped: SocketAddr) -> Vec<u8> {
    let attr = encode_xor_mapped(txn, mapped);
    let mut m = Vec::with_capacity(HEADER_LEN + attr.len());
    m.extend_from_slice(&BINDING_SUCCESS.to_be_bytes());
    m.extend_from_slice(&(attr.len() as u16).to_be_bytes());
    m.extend_from_slice(&MAGIC_COOKIE.to_be_bytes());
    m.extend_from_slice(txn);
    m.extend_from_slice(&attr);
    m
}

/// Lee XOR-MAPPED-ADDRESS de una respuesta. Valida tipo, cookie y txn.
pub fn parse_mapped(buf: &[u8], txn: &[u8; 12]) -> Option<SocketAddr> {
    if !looks_like_stun(buf) || message_type(buf) != BINDING_SUCCESS {
        return None;
    }
    if &txn_of(buf) != txn {
        return None;
    }
    let mut i = HEADER_LEN;
    while i + 4 <= buf.len() {
        let attr_type = u16::from_be_bytes([buf[i], buf[i + 1]]);
        let attr_len = u16::from_be_bytes([buf[i + 2], buf[i + 3]]) as usize;
        let val_start = i + 4;
        let val_end = val_start + attr_len;
        if val_end > buf.len() {
            break;
        }
        if attr_type == ATTR_XOR_MAPPED_ADDRESS {
            return decode_xor_mapped(&buf[val_start..val_end], txn);
        }
        // Los atributos se alinean a 4 bytes.
        i = val_end + ((4 - (attr_len % 4)) % 4);
    }
    None
}

// ── Codificación XOR-MAPPED-ADDRESS ──────────────────────────────────────────

fn encode_xor_mapped(txn: &[u8; 12], addr: SocketAddr) -> Vec<u8> {
    let cookie = MAGIC_COOKIE.to_be_bytes();
    let xport = addr.port() ^ ((MAGIC_COOKIE >> 16) as u16);
    match addr.ip() {
        IpAddr::V4(v4) => {
            let mut v = Vec::with_capacity(8);
            v.push(0); // reservado
            v.push(0x01); // familia IPv4
            v.extend_from_slice(&xport.to_be_bytes());
            let octets = v4.octets();
            for k in 0..4 {
                v.push(octets[k] ^ cookie[k]);
            }
            v
        }
        IpAddr::V6(v6) => {
            let mut key = [0u8; 16];
            key[..4].copy_from_slice(&cookie);
            key[4..].copy_from_slice(txn);
            let mut v = Vec::with_capacity(20);
            v.push(0);
            v.push(0x02); // familia IPv6
            v.extend_from_slice(&xport.to_be_bytes());
            let octets = v6.octets();
            for k in 0..16 {
                v.push(octets[k] ^ key[k]);
            }
            v
        }
    }
}

fn decode_xor_mapped(val: &[u8], txn: &[u8; 12]) -> Option<SocketAddr> {
    if val.len() < 4 {
        return None;
    }
    let family = val[1];
    let xport = u16::from_be_bytes([val[2], val[3]]);
    let port = xport ^ ((MAGIC_COOKIE >> 16) as u16);
    let cookie = MAGIC_COOKIE.to_be_bytes();
    match family {
        0x01 if val.len() >= 8 => {
            let mut o = [0u8; 4];
            for k in 0..4 {
                o[k] = val[4 + k] ^ cookie[k];
            }
            Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::from(o)), port))
        }
        0x02 if val.len() >= 20 => {
            let mut key = [0u8; 16];
            key[..4].copy_from_slice(&cookie);
            key[4..].copy_from_slice(txn);
            let mut o = [0u8; 16];
            for k in 0..16 {
                o[k] = val[4 + k] ^ key[k];
            }
            Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(o)), port))
        }
        _ => None,
    }
}
