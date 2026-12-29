//! Protocolo de Salas — los mensajes que cruzan el WebSocket seguro (WSS).
//!
//! El Rendezvous NUNCA toca el contenido del media ni conoce la passphrase SRT.
//! Solo enruta sobres de señalización (ICE/SDP) entre el Master (host) y los
//! Nodos (peers) de una misma sala, y entrega la config ICE (STUN/TURN) para
//! que cada lado descubra su camino. Es un casamentero ciego: presenta y se va.

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Rol del extremo dentro de una sala. El Master abre la sala; los dispositivos
/// (móvil, drone, PTZ) se unen como peers. Una sala admite varios peers: el
/// Stream Manager puede tener varias cámaras en la misma sesión.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Role {
    Host,
    Peer,
}

/// Mensajes que el CLIENTE envía al Rendezvous. `#[serde(tag = "t")]` los hace
/// auto-descriptivos en el cable: `{"t":"join","room":"AB12CD"}`.
#[derive(Debug, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum ClientMsg {
    /// El Master pide abrir una sala. El servidor acuña el código y la config ICE.
    CreateRoom,

    /// Un Nodo se une a una sala existente usando el código del QR.
    JoinRoom { room: String },

    /// Sobre de señalización opaco (OFFER/ANSWER/candidato ICE). El servidor lo
    /// reenvía al otro lado SIN leerlo. `to` es el id de peer destino; si va
    /// vacío desde un peer, se asume el host.
    Signal {
        #[serde(default)]
        to: Option<String>,
        data: Value,
    },

    /// Latido para mantener viva la sesión de control tras vacíos de red móvil.
    Ping,

    /// Salida limpia: libera la sala/peer de inmediato.
    Bye,
}

/// Mensajes que el SERVIDOR envía al cliente.
#[derive(Debug, Serialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum ServerMsg {
    /// Sala creada: el Master codifica esto en el QR junto con la PSK local.
    RoomCreated {
        room: String,
        self_id: String,
        ice: IceConfig,
    },

    /// Confirmación de unión para el Nodo, con su propia config ICE efímera.
    Joined {
        room: String,
        self_id: String,
        ice: IceConfig,
    },

    /// Aviso al host: un dispositivo entró. Trae su id para dirigirle señales.
    PeerJoined { peer: String },

    /// Aviso de que un extremo se desconectó (cae el WSS o manda `Bye`).
    PeerLeft { peer: String },

    /// Reenvío de un sobre de señalización del otro lado. `from` identifica origen.
    Signal { from: String, data: Value },

    /// Respuesta al `Ping`.
    Pong,

    /// Error tipado para depurar sin adivinar.
    Error { code: u16, message: String },
}

/// Config ICE que el servidor entrega a cada extremo: por dónde intentar el
/// hole punching (STUN) y el relevo soberano de respaldo (TURN) con credenciales
/// EFÍMERAS (caducan en `ttl` segundos; nadie guarda secretos de larga vida).
#[derive(Debug, Clone, Serialize)]
pub struct IceConfig {
    /// URLs STUN para descubrir la dirección reflexiva (srflx) y punzar NAT.
    pub stun: Vec<String>,
    /// Servidores TURN con credenciales temporales firmadas por HMAC.
    pub turn: Vec<TurnServer>,
    /// Vida útil de las credenciales TURN en segundos.
    pub ttl: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct TurnServer {
    /// p.ej. ["turn:turn.midominio:3478?transport=udp", "turns:...:5349"]
    pub urls: Vec<String>,
    pub username: String,
    pub credential: String,
}
