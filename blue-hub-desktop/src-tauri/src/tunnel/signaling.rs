//! Cliente de señalización: WebSocket seguro contra el Rendezvous soberano.
//!
//! El Hub marca SIEMPRE hacia AFUERA (no abre puertos): se conecta por WSS al
//! Rendezvous, abre la sala y enruta sobres ICE opacos con el Nodo. Este módulo
//! NO entiende de ICE; solo transporta JSON tipado y lo expone por canales para
//! que la máquina de estados de la sesión decida.
//!
//! Espejo del protocolo de `blue-rendezvous/src/protocol.rs`. No compartimos
//! crate con el servidor, así que replicamos los sobres con `#[serde(tag="t")]`
//! para que el cable case byte a byte.

use anyhow::{anyhow, Result};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::sync::mpsc;
use tokio_tungstenite::{connect_async, tungstenite::Message};

/// Sobres que el Hub (host) ENVÍA al Rendezvous. Igual etiquetado que el server.
#[derive(Debug, Serialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Outgoing {
    /// Pide abrir una sala nueva; el server acuña el código y la config ICE.
    CreateRoom,
    /// Sobre opaco (candidato ICE) hacia un peer concreto (o el host si va vacío).
    Signal {
        #[serde(skip_serializing_if = "Option::is_none")]
        to: Option<String>,
        data: Value,
    },
    /// Latido para sobrevivir a los vacíos de la red móvil del Nodo.
    Ping,
    /// Cierre limpio: libera la sala de inmediato.
    Bye,
}

/// Sobres que el Hub RECIBE del Rendezvous.
#[derive(Debug, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Incoming {
    /// Sala creada: traemos el código (→ QR) y la config ICE efímera.
    RoomCreated {
        room: String,
        self_id: String,
        ice: IceConfig,
    },
    /// Un dispositivo entró a la sala; `peer` es su id para dirigirle señales.
    PeerJoined { peer: String },
    /// Un extremo se fue (cae el WSS o manda Bye).
    PeerLeft { peer: String },
    /// Reenvío de un sobre del otro lado; `from` identifica el origen.
    Signal { from: String, data: Value },
    /// Respuesta al Ping.
    Pong,
    /// Error tipado del servidor.
    Error { code: u16, message: String },
    /// SOLO interno: el transporte WSS se cerró. Nunca llega por el cable.
    #[serde(skip)]
    Closed,
}

/// Config ICE entregada por el servidor: por dónde punzar (STUN) y el relevo
/// soberano de respaldo (TURN) con credenciales efímeras firmadas por HMAC.
#[derive(Debug, Clone, Deserialize)]
pub struct IceConfig {
    #[serde(default)]
    pub stun: Vec<String>,
    #[serde(default)]
    pub turn: Vec<TurnServer>,
    #[serde(default)]
    pub ttl: u64,
}

#[derive(Debug, Clone, Deserialize)]
pub struct TurnServer {
    pub urls: Vec<String>,
    pub username: String,
    pub credential: String,
}

/// Asa del canal de control: enviamos sobres por `tx` y recibimos por `events`.
/// Mantener vivo este struct mantiene viva la conexión; al soltarlo, las tareas
/// de E/S detectan el cierre del canal y bajan el WSS.
pub struct Signaling {
    tx: mpsc::Sender<Outgoing>,
    pub events: mpsc::Receiver<Incoming>,
}

impl Signaling {
    /// Abre el WSS y arranca las tareas de lectura/escritura. `ws_url` debe ser
    /// `wss://host[:port]/rtc` (TLS lo activa la feature rustls de tungstenite).
    pub async fn connect(ws_url: &str) -> Result<Signaling> {
        let (stream, _resp) = connect_async(ws_url)
            .await
            .map_err(|e| anyhow!("WSS al Rendezvous falló: {e}"))?;
        let (mut write, mut read) = stream.split();

        let (out_tx, mut out_rx) = mpsc::channel::<Outgoing>(32);
        let (ev_tx, ev_rx) = mpsc::channel::<Incoming>(64);

        // Escritor: drena los sobres salientes hacia el socket.
        tokio::spawn(async move {
            while let Some(msg) = out_rx.recv().await {
                let txt = match serde_json::to_string(&msg) {
                    Ok(t) => t,
                    Err(_) => continue,
                };
                if write.send(Message::Text(txt)).await.is_err() {
                    break;
                }
            }
            // Canal cerrado o error de socket: intento de cierre cortés.
            let _ = write.send(Message::Close(None)).await;
        });

        // Lector: parsea sobres entrantes y los empuja a la máquina de estados.
        let ev_tx_read = ev_tx.clone();
        tokio::spawn(async move {
            while let Some(item) = read.next().await {
                match item {
                    Ok(Message::Text(t)) => {
                        if let Ok(inc) = serde_json::from_str::<Incoming>(&t) {
                            if ev_tx_read.send(inc).await.is_err() {
                                break;
                            }
                        }
                    }
                    Ok(Message::Ping(_)) | Ok(Message::Pong(_)) => {}
                    Ok(Message::Close(_)) | Err(_) => break,
                    _ => {}
                }
            }
            // Avisamos a la sesión que el control murió para que decida reintentar.
            let _ = ev_tx_read.send(Incoming::Closed).await;
        });

        Ok(Signaling {
            tx: out_tx,
            events: ev_rx,
        })
    }

    /// Encola un sobre saliente. Falla solo si el escritor ya se cerró.
    pub async fn send(&self, msg: Outgoing) -> Result<()> {
        self.tx
            .send(msg)
            .await
            .map_err(|_| anyhow!("canal de señalización cerrado"))
    }

    /// Clona el extremo de envío para que tareas de fondo manden señales.
    pub fn sender(&self) -> mpsc::Sender<Outgoing> {
        self.tx.clone()
    }
}
