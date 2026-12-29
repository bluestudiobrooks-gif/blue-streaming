//! Descubre la dirección por la que las cámaras alcanzan a este Hub.

use std::net::{IpAddr, Ipv4Addr, UdpSocket};

/// Preferimos la red privada de Tailscale; si no existe, la IP de la LAN.
pub fn detect() -> Option<Ipv4Addr> {
    let tailnet = if_addrs::get_if_addrs().ok()?.into_iter().find_map(|i| match i.ip() {
        IpAddr::V4(ip) if is_tailnet(ip) => Some(ip),
        _ => None,
    });
    tailnet.or_else(default_route)
}

/// Rango 100.64.0.0/10, el que Tailscale asigna a sus nodos.
pub fn is_tailnet(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (o[1] & 0xc0) == 64
}

/// IP de la interfaz de salida. `connect` en UDP solo elige ruta: no envía nada.
fn default_route() -> Option<Ipv4Addr> {
    let s = UdpSocket::bind("0.0.0.0:0").ok()?;
    s.connect("1.1.1.1:53").ok()?;
    match s.local_addr().ok()?.ip() {
        IpAddr::V4(ip) if !ip.is_loopback() && !ip.is_unspecified() => Some(ip),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reconoce_el_rango_de_tailscale() {
        assert!(is_tailnet(Ipv4Addr::new(100, 64, 0, 1)));
        assert!(is_tailnet(Ipv4Addr::new(100, 127, 255, 254)));
        assert!(!is_tailnet(Ipv4Addr::new(100, 63, 0, 1)));
        assert!(!is_tailnet(Ipv4Addr::new(100, 128, 0, 1)));
        assert!(!is_tailnet(Ipv4Addr::new(192, 168, 1, 10)));
    }
}
