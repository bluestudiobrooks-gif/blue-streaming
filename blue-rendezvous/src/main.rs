//! Blue Rendezvous — el casamentero ciego de Blue Streamer.
//!
//! Un único binario, sin estado en disco, pensado para un LXC de juguete. Su
//! ÚNICO trabajo: aceptar dos WebSockets salientes (uno del Master, otro del
//! Nodo), presentarlos dentro de una "sala", reenviar sus sobres ICE/SDP y
//! apartarse para que el media viaje P2P (o por TURN si el NAT es simétrico).
//!
//! Por qué resuelve la regla de oro (cero config de red del usuario):
//!  · NADIE abre puertos entrantes. El Master y el Nodo MARCAN HACIA AFUERA a
//!    este servicio por WSS/443. El router doméstico permite salientes sin tocar
//!    nada. El Rendezvous tampoco escucha media: solo señalización.
//!  · Las credenciales TURN se acuñan al vuelo y caducan. No hay nada que
//!    configurar ni que filtrar de forma permanente.
//!
//! Variables de entorno (todas con defaults sanos para pruebas en LXC):
//!   BLUE_BIND            dirección de escucha        (def. 0.0.0.0:8080)
//!   BLUE_TURN_SECRET     == static-auth-secret coturn (OBLIGATORIA en prod)
//!   BLUE_TURN_URLS       coma-separadas               (def. turn:127.0.0.1:3478?transport=udp)
//!   BLUE_STUN_URLS       coma-separadas               (def. stun:127.0.0.1:3478)
//!   BLUE_TURN_TTL        segundos de validez          (def. 3600)

mod protocol;
mod room;
mod turn;

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use axum::{
    extract::{
        ws::{Message, WebSocket, WebSocketUpgrade},
        State,
    },
    response::IntoResponse,
    routing::get,
    Router,
};
use futures::{SinkExt, StreamExt};
use tokio::sync::mpsc;

use protocol::{ClientMsg, IceConfig, ServerMsg};
use room::Registry;
use turn::TurnMinter;

/// Estado compartido entre todas las conexiones. Barato de clonar (Arc).
struct AppState {
    registry: Registry,
    turn: TurnMinter,
    stun: Vec<String>,
    /// Contador atómico para ids de conexión únicos y baratos.
    next_id: AtomicU64,
}

impl AppState {
    /// Arma la config ICE que se entrega a un extremo recién conectado.
    fn ice_for(&self, room: &str) -> IceConfig {
        IceConfig {
            stun: self.stun.clone(),
            turn: vec![self.turn.mint(room)],
            ttl: self.turn.ttl,
        }
    }
}

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "blue_rendezvous=info".into()),
        )
        .init();

    let bind = env_or("BLUE_BIND", "0.0.0.0:8080");
    let turn_secret = std::env::var("BLUE_TURN_SECRET").unwrap_or_else(|_| {
        tracing::warn!("BLUE_TURN_SECRET sin definir: usando secreto de PRUEBAS. NO usar en prod.");
        "dev-only-insecure-secret-change-me".into()
    });
    let turn_urls = csv(&env_or(
        "BLUE_TURN_URLS",
        "turn:127.0.0.1:3478?transport=udp",
    ));
    let stun_urls = csv(&env_or("BLUE_STUN_URLS", "stun:127.0.0.1:3478"));
    let ttl: u64 = env_or("BLUE_TURN_TTL", "3600").parse().unwrap_or(3600);

    let state = Arc::new(AppState {
        registry: Registry::new(),
        turn: TurnMinter {
            secret: turn_secret,
            urls: turn_urls,
            ttl,
        },
        stun: stun_urls,
        next_id: AtomicU64::new(1),
    });

    let app = Router::new()
        .route("/healthz", get(|| async { "ok" }))
        .route("/rtc", get(ws_upgrade))
        .with_state(state);

    let listener = tokio::net::TcpListener::bind(&bind)
        .await
        .unwrap_or_else(|e| panic!("no pude escuchar en {bind}: {e}"));
    tracing::info!("Blue Rendezvous escuchando en {bind} (WSS lo termina el reverse-proxy)");

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await
        .expect("servidor cayó");
}

/// Eleva la petición HTTP a WebSocket y delega en el bucle de conexión.
async fn ws_upgrade(ws: WebSocketUpgrade, State(state): State<Arc<AppState>>) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_conn(socket, state))
}

/// Ciclo de vida de UNA conexión: lee mensajes del cliente, muta el registro y
/// bombea mensajes del servidor de vuelta. Al cerrarse, limpia su sala.
async fn handle_conn(socket: WebSocket, state: Arc<AppState>) {
    let conn_id = format!("c{}", state.next_id.fetch_add(1, Ordering::Relaxed));
    let (mut ws_tx, mut ws_rx) = socket.split();

    // Canal de salida: cualquier parte del registro empuja ServerMsg aquí y una
    // sola tarea los serializa al socket (evita contienda sobre el sink).
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<ServerMsg>();
    let writer = tokio::spawn(async move {
        while let Some(msg) = out_rx.recv().await {
            let json = serde_json::to_string(&msg).unwrap_or_default();
            if ws_tx.send(Message::Text(json)).await.is_err() {
                break;
            }
        }
    });

    // Estado local de esta conexión: en qué sala vive (si entró a alguna).
    let mut my_room: Option<String> = None;

    while let Some(Ok(msg)) = ws_rx.next().await {
        let text = match msg {
            Message::Text(t) => t,
            Message::Close(_) => break,
            Message::Ping(_) | Message::Pong(_) | Message::Binary(_) => continue,
        };

        let parsed: Result<ClientMsg, _> = serde_json::from_str(&text);
        let Ok(client_msg) = parsed else {
            let _ = out_tx.send(ServerMsg::Error {
                code: 400,
                message: "JSON inválido".into(),
            });
            continue;
        };

        match client_msg {
            ClientMsg::CreateRoom => {
                if my_room.is_some() {
                    let _ = out_tx.send(ServerMsg::Error {
                        code: 409,
                        message: "esta conexión ya está en una sala".into(),
                    });
                    continue;
                }
                let code = state.registry.create(conn_id.clone(), out_tx.clone());
                let ice = state.ice_for(&code);
                my_room = Some(code.clone());
                let _ = out_tx.send(ServerMsg::RoomCreated {
                    room: code,
                    self_id: conn_id.clone(),
                    ice,
                });
            }

            ClientMsg::JoinRoom { room } => {
                if my_room.is_some() {
                    let _ = out_tx.send(ServerMsg::Error {
                        code: 409,
                        message: "esta conexión ya está en una sala".into(),
                    });
                    continue;
                }
                if state.registry.join(&room, conn_id.clone(), out_tx.clone()) {
                    let ice = state.ice_for(&room);
                    my_room = Some(room.clone());
                    let _ = out_tx.send(ServerMsg::Joined {
                        room,
                        self_id: conn_id.clone(),
                        ice,
                    });
                } else {
                    let _ = out_tx.send(ServerMsg::Error {
                        code: 404,
                        message: "sala inexistente o ya cerrada".into(),
                    });
                }
            }

            ClientMsg::Signal { to, data } => {
                if let Some(room) = &my_room {
                    state.registry.route_signal(room, &conn_id, to, data);
                }
            }

            ClientMsg::Ping => {
                let _ = out_tx.send(ServerMsg::Pong);
            }

            ClientMsg::Bye => break,
        }
    }

    // Salida (cierre del socket o `Bye`): liberar la sala y cortar el writer.
    if let Some(room) = my_room {
        state.registry.leave(&room, &conn_id);
    }
    writer.abort();
    tracing::debug!("conexión {conn_id} cerrada");
}

async fn shutdown_signal() {
    let _ = tokio::signal::ctrl_c().await;
    tracing::info!("apagando con gracia");
}

// ── helpers de entorno ───────────────────────────────────────────────────────

fn env_or(key: &str, default: &str) -> String {
    std::env::var(key).unwrap_or_else(|_| default.to_string())
}

fn csv(s: &str) -> Vec<String> {
    s.split(',')
        .map(|x| x.trim().to_string())
        .filter(|x| !x.is_empty())
        .collect()
}
