//! Envoltura del protocolo de telemetría háptica (Nivel 3).
//! Mensajes diminutos (<200 B) para sobrevivir a la congestión del enlace.

use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Naturaleza del nodo que se da de alta. Define cómo el Hub pinta la fuente y
/// qué controles habilita: una cámara propia ACEPTA inyección de bitrate/formato;
/// un relay (dumb-pipe) solo retransmite hardware externo que quizá NO obedezca.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum NodeMode {
    Camera, // lente del propio teléfono → encoder local, controlable en vivo
    Relay,  // Field Relay: puente zero-copy para hardware externo (dron/OBSBOT)
}

impl Default for NodeMode {
    fn default() -> Self {
        NodeMode::Camera
    }
}

/// Payload del mensaje `Hello`: el "Tag Táctico" con el que el nodo se identifica.
/// `device_signature` queda como texto libre (p.ej. "dji_drone", "obsbot",
/// "internal_lens") para no encerrar el catálogo de hardware en el protocolo:
/// el Hub lo usa solo para elegir iconografía y advertencias de control.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelloPayload {
    #[serde(default)]
    pub mode: NodeMode,
    #[serde(default, rename = "deviceSignature")]
    pub device_signature: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum MsgType {
    Hello,   // alta de sesión (trae room+node y último seq recibido)
    Button,  // botón hardware: ready | fail | panic
    Health,  // telemetría de salud (qos:0, alta frecuencia)
    Haptic,  // patrón de vibración (Hub → nodo)
    Command, // orden operativa, p.ej. degrade (Hub → nodo)
    Ack,     // confirmación de un mensaje qos:1
    Ping,    // keepalive (mata el timeout de NAT celular)
    Pong,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Envelope {
    pub v: u8,
    pub id: String,
    pub ts: u64,
    pub seq: u64,
    #[serde(default)]
    pub room: String,
    #[serde(default)]
    pub node: String,
    #[serde(rename = "type")]
    pub kind: MsgType,
    #[serde(default)]
    pub qos: u8,
    #[serde(default)]
    pub payload: Value,
}

impl Envelope {
    pub fn now_ms() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_default()
    }

    pub fn from_json(s: &str) -> Result<Self, serde_json::Error> {
        serde_json::from_str(s)
    }

    fn base(seq: u64, kind: MsgType) -> Self {
        Self {
            v: 1,
            id: format!("s{seq}"),
            ts: Self::now_ms(),
            seq,
            room: String::new(),
            node: String::new(),
            kind,
            qos: 0,
            payload: Value::Null,
        }
    }

    /// Alta de sesión que el nodo envía al conectar: trae el Tag Táctico.
    pub fn hello(room: &str, node: &str, seq: u64, mode: NodeMode, device_signature: &str) -> Self {
        let mut e = Self::base(seq, MsgType::Hello);
        e.room = room.to_string();
        e.node = node.to_string();
        e.payload = serde_json::json!({
            "mode": mode,
            "deviceSignature": device_signature
        });
        e
    }

    /// Lee el Tag Táctico de un `Hello`. Tolerante: un nodo legado sin payload
    /// se interpreta como cámara propia sin firma.
    pub fn hello_payload(&self) -> HelloPayload {
        serde_json::from_value(self.payload.clone()).unwrap_or_else(|_| HelloPayload {
            mode: NodeMode::default(),
            device_signature: String::new(),
        })
    }

    /// Ack de un mensaje qos:1 entrante (correlaciona por id).
    pub fn ack_for(orig: &Envelope, seq: u64) -> Self {
        let mut e = Self::base(seq, MsgType::Ack);
        e.room = orig.room.clone();
        e.node = orig.node.clone();
        e.payload = serde_json::json!({ "ackId": orig.id });
        e
    }

    pub fn server_ping(seq: u64) -> Self {
        Self::base(seq, MsgType::Ping)
    }

    /// Háptica: waveform = [delayMs, onMs, offMs, ...] (API Vibrator de Android).
    pub fn haptic(room: &str, node: &str, seq: u64, pattern: &str, waveform: Vec<u32>) -> Self {
        let mut e = Self::base(seq, MsgType::Haptic);
        e.room = room.to_string();
        e.node = node.to_string();
        e.qos = 1;
        e.payload = serde_json::json!({ "pattern": pattern, "waveform": waveform, "repeat": -1 });
        e
    }

    /// Orden del Autopiloto: baja el bitrate agregado de las cámaras.
    pub fn degrade(room: &str, node: &str, seq: u64, target_kbps: u32, reason: &str) -> Self {
        let mut e = Self::base(seq, MsgType::Command);
        e.room = room.to_string();
        e.node = node.to_string();
        e.qos = 1; // crítico: entrega garantizada con ack+retransmit
        e.payload = serde_json::json!({
            "op": "degrade",
            "targetKbps": target_kbps,
            "reason": reason
        });
        e
    }

    /// Tope de bitrate IMPUESTO por el operador desde el Stream Manager.
    /// `manual` distingue una orden humana de una degradación del autopiloto:
    /// el nodo debe respetar este techo aunque la red mejore.
    pub fn set_bitrate(room: &str, node: &str, seq: u64, cap_kbps: u32, manual: bool) -> Self {
        let mut e = Self::base(seq, MsgType::Command);
        e.room = room.to_string();
        e.node = node.to_string();
        e.qos = 1;
        e.payload = serde_json::json!({
            "op": "set_bitrate",
            "targetKbps": cap_kbps,
            "manual": manual
        });
        e
    }

    /// Inyección de formato: el operador FUERZA resolución + FPS en la cámara
    /// remota (p.ej. 1080p60 → 720p30). El nodo re-negocia su encoder en vivo.
    pub fn set_video_format(room: &str, node: &str, seq: u64, width: u32, height: u32, fps: u32) -> Self {
        let mut e = Self::base(seq, MsgType::Command);
        e.room = room.to_string();
        e.node = node.to_string();
        e.qos = 1; // crítico: el cambio de encoder no puede perderse
        e.payload = serde_json::json!({
            "op": "set_format",
            "width": width,
            "height": height,
            "fps": fps
        });
        e
    }

    /// Orden de expulsión: el operador corta la fuente que arruina la estabilidad.
    /// El nodo debe dejar de publicar de inmediato (además del kick en MediaMTX).
    pub fn stop_publish(room: &str, node: &str, seq: u64, reason: &str) -> Self {
        let mut e = Self::base(seq, MsgType::Command);
        e.room = room.to_string();
        e.node = node.to_string();
        e.qos = 1;
        e.payload = serde_json::json!({
            "op": "stop",
            "reason": reason
        });
        e
    }
}
