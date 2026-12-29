//! Generación de credenciales de sala: room id, llave efímera, Deep Link SRT
//! y código QR. El QR se renderiza en Rust como SVG vectorial para que el
//! WebView no cargue ninguna librería JS ni un raster en memoria.

use std::time::Duration;

use qrcode::render::svg;
use qrcode::QrCode;
use serde::Serialize;

/// Puerto de ingesta SRT (coincide con srtAddress de mediamtx.yml).
pub const SRT_INGEST_PORT: u16 = 8890;
/// Puertos de salida LOCAL que MediaMTX expone en loopback para el productor.
pub const RTMP_LOCAL_PORT: u16 = 1935;
pub const HLS_LOCAL_PORT: u16 = 8888;
/// TTL de la llave efímera de publicación.
pub const KEY_TTL: Duration = Duration::from_secs(2 * 60 * 60); // 2 h

/// Lo que devolvemos al frontend. La llave solo viaja embebida en `srt_url`/QR.
#[derive(Debug, Clone, Serialize)]
pub struct RoomCredentials {
    pub room: String,
    pub node_id: String,
    pub srt_url: String,
    pub qr_svg: String,
    pub expires_in_secs: u64,
    /// Enrutamiento de salida LOCAL: el Hub re-publica la ingesta del nodo en
    /// loopback para que OBS/vMix la tomen sin saltar a la nube.
    pub rtmp_local: String,
    pub srt_local: String,
    pub hls_local: String,
}

/// Resultado interno: credenciales + la llave cruda (para darla de alta).
pub struct GeneratedRoom {
    pub creds: RoomCredentials,
    pub key: String,
}

/// Token hex aleatorio criptográfico (getrandom → SecRandom/CNG del SO).
pub fn random_token(n_bytes: usize) -> String {
    let mut buf = vec![0u8; n_bytes];
    getrandom::getrandom(&mut buf).expect("getrandom no disponible");
    hex(&buf)
}

fn hex(bytes: &[u8]) -> String {
    const H: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push(H[(b >> 4) as usize] as char);
        s.push(H[(b & 0x0f) as usize] as char);
    }
    s
}

/// Debe casar el regex de mediamtx.yml: ^room_[a-z0-9]{8}$
fn new_room_id() -> String {
    format!("room_{}", random_token(4)) // 4 bytes → 8 chars hex
}

fn build_srt_url(host: &str, room: &str, node_id: &str, key: &str) -> String {
    // streamid SRT que el authHook valida: publish:<room>:<node>:<key>
    format!("srt://{host}:{SRT_INGEST_PORT}?streamid=publish:{room}:{node_id}:{key}")
}

/// QR como SVG vectorial (mínimo consumo en el cliente).
fn qr_svg(data: &str) -> Result<String, String> {
    let code = QrCode::new(data.as_bytes()).map_err(|e| e.to_string())?;
    Ok(code
        .render::<svg::Color>()
        .min_dimensions(220, 220)
        .quiet_zone(true)
        .dark_color(svg::Color("#0b1320"))
        .light_color(svg::Color("#ffffff"))
        .build())
}

pub fn generate(host: &str, node_id: &str) -> Result<GeneratedRoom, String> {
    let room = new_room_id();
    let key = random_token(16); // 128-bit
    let srt_url = build_srt_url(host, &room, node_id, &key);
    let qr_svg = qr_svg(&srt_url)?;

    // Salida local en loopback (lo que consume el mezclador del productor).
    let rtmp_local = format!("rtmp://127.0.0.1:{RTMP_LOCAL_PORT}/{room}");
    let srt_local = format!("srt://127.0.0.1:{SRT_INGEST_PORT}?streamid=read:{room}");
    let hls_local = format!("http://127.0.0.1:{HLS_LOCAL_PORT}/{room}/index.m3u8");

    Ok(GeneratedRoom {
        creds: RoomCredentials {
            room,
            node_id: node_id.to_string(),
            srt_url,
            qr_svg,
            expires_in_secs: KEY_TTL.as_secs(),
            rtmp_local,
            srt_local,
            hls_local,
        },
        key,
    })
}
