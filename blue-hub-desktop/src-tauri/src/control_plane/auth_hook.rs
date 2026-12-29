//! authHook: MediaMTX consulta esta ruta en cada publish/read.
//! 2xx = permitir · 401 = rechazar. Valida la llave efímera contra el store.

use std::sync::Arc;

use axum::extract::State;
use axum::http::StatusCode;
use axum::Json;
use serde::Deserialize;

use super::{ControlPlane, PGM_PATH};

#[derive(Debug, Deserialize)]
pub struct AuthRequest {
    #[serde(default)]
    pub action: String, // publish | read | playback | api | metrics
    #[serde(default)]
    pub path: String, // = room (room_xxxxxxxx)
    #[serde(default)]
    pub user: Option<String>,
    #[serde(default)]
    pub password: Option<String>, // en SRT viaja en el streamid
    #[serde(default)]
    pub protocol: Option<String>,
    #[serde(default)]
    pub ip: Option<String>,
}

pub async fn handle(
    State(cp): State<Arc<ControlPlane>>,
    Json(req): Json<AuthRequest>,
) -> StatusCode {
    // Leer (OBS, monitor HLS, cloudflared) solo desde esta máquina: el puerto SRT
    // está abierto a la red y el código de sala no es un secreto.
    if req.action != "publish" {
        return if is_loopback(&req) { StatusCode::OK } else { StatusCode::UNAUTHORIZED };
    }

    // Sala-túnel (ICE + SRTLA): su streamid no porta llave efímera. La puerta es el
    // cifrado SRT-AES — el handshake de Key Material en MediaMTX ya rechazó a quien
    // no posee la passphrase = PSK del QR. Si la sala fue provisionada como túnel,
    // el publish está autenticado por construcción.
    if cp.is_tunnel_room(&req.path) {
        return StatusCode::OK;
    }

    // Master PGM: OBS publica el programa sin llave, pero SOLO por RTMP y desde
    // esta misma máquina. SRT queda fuera: su puerto sí puede recibir a terceros.
    if req.path == PGM_PATH && is_loopback(&req) && req.protocol.as_deref() == Some("rtmp") {
        return StatusCode::OK;
    }

    let key = req.password.unwrap_or_default();
    if cp.keys.validate(&req.path, &key) {
        StatusCode::OK
    } else {
        eprintln!(
            "[authHook] DENY publish path={} ip={}",
            req.path,
            req.ip.unwrap_or_default()
        );
        StatusCode::UNAUTHORIZED
    }
}

fn is_loopback(req: &AuthRequest) -> bool {
    req.ip
        .as_deref()
        .and_then(|ip| ip.parse::<std::net::IpAddr>().ok())
        .is_some_and(|ip| ip.is_loopback())
}

#[derive(Debug, Deserialize)]
pub struct MtxEvent {
    #[serde(default)]
    pub event: String, // ready | notReady
    #[serde(default)]
    pub path: String,
}

/// Recibe runOnReady / runOnNotReady de MediaMTX (fuente conectada/perdida).
pub async fn handle_event(
    State(_cp): State<Arc<ControlPlane>>,
    Json(ev): Json<MtxEvent>,
) -> StatusCode {
    eprintln!("[mediamtx] event={} path={}", ev.event, ev.path);
    // Aquí el panel mueve el Semáforo de Salud a verde/rojo.
    StatusCode::OK
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    async fn publish(cp: &Arc<ControlPlane>, path: &str, key: &str, proto: &str, ip: &str) -> StatusCode {
        let req = AuthRequest {
            action: "publish".into(),
            path: path.into(),
            user: None,
            password: Some(key.into()),
            protocol: Some(proto.into()),
            ip: Some(ip.into()),
        };
        handle(State(cp.clone()), Json(req)).await
    }

    #[tokio::test]
    async fn sala_exige_llave_vigente() {
        let cp = Arc::new(ControlPlane::new("http://127.0.0.1:1"));
        cp.keys.put("room_a", "buena", Duration::from_secs(60));
        cp.keys.put("room_b", "buena", Duration::ZERO);
        assert_eq!(publish(&cp, "room_a", "buena", "srt", "10.0.0.2").await, StatusCode::OK);
        assert_eq!(publish(&cp, "room_a", "mala", "srt", "10.0.0.2").await, StatusCode::UNAUTHORIZED);
        assert_eq!(publish(&cp, "room_b", "buena", "srt", "10.0.0.2").await, StatusCode::UNAUTHORIZED);
        cp.keys.revoke("room_a");
        assert_eq!(publish(&cp, "room_a", "buena", "srt", "10.0.0.2").await, StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn pgm_solo_por_rtmp_local() {
        let cp = Arc::new(ControlPlane::new("http://127.0.0.1:1"));
        assert_eq!(publish(&cp, "pgm", "", "rtmp", "127.0.0.1").await, StatusCode::OK);
        assert_eq!(publish(&cp, "pgm", "", "rtmp", "10.0.0.2").await, StatusCode::UNAUTHORIZED);
        assert_eq!(publish(&cp, "pgm", "", "srt", "127.0.0.1").await, StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn leer_solo_desde_esta_maquina() {
        let cp = Arc::new(ControlPlane::new("http://127.0.0.1:1"));
        for (ip, want) in [("127.0.0.1", StatusCode::OK), ("::1", StatusCode::OK), ("10.0.0.2", StatusCode::UNAUTHORIZED)] {
            let body = serde_json::json!({ "action": "read", "path": "room_a", "protocol": "srt", "ip": ip });
            let req = serde_json::from_value(body).unwrap();
            assert_eq!(handle(State(cp.clone()), Json(req)).await, want, "{ip}");
        }
    }
}
