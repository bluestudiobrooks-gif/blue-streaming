//! Servidor WebSocket háptico (Nivel 3).
//! Uplink: botones de hardware + salud. Downlink: vibración + comandos.
//! Ping cada 15s (mata el timeout de NAT celular) + reanudación por seq.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::response::Response;
use futures_util::{SinkExt, StreamExt};
use tokio::sync::mpsc;

use super::protocol::{Envelope, MsgType};
use super::ControlPlane;

/// < timeout típico de NAT celular (30–60s) para no perder el mapeo.
const PING_INTERVAL: Duration = Duration::from_secs(15);
/// Si el nodo lleva esto mudo, cerramos para forzar una reconexión limpia.
const LIVENESS_TIMEOUT_MS: u64 = 45_000;

pub async fn handle(ws: WebSocketUpgrade, State(cp): State<Arc<ControlPlane>>) -> Response {
    ws.on_upgrade(move |socket| socket_loop(socket, cp))
}

async fn socket_loop(socket: WebSocket, cp: Arc<ControlPlane>) {
    let (mut sink, mut stream) = socket.split();
    // Cola de downlink hacia ESTE nodo. El registro guarda el `tx`.
    let (tx, mut rx) = mpsc::unbounded_channel::<Envelope>();
    let last_seen = Arc::new(AtomicU64::new(Envelope::now_ms()));

    // ── Tarea escritora: downlink + ping periódico + vigilancia de liveness ──
    let writer_seen = last_seen.clone();
    let cp_w = cp.clone();
    let writer = tokio::spawn(async move {
        let mut ping = tokio::time::interval(PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        loop {
            tokio::select! {
                maybe = rx.recv() => match maybe {
                    Some(env) => {
                        if sink.send(Message::Text(env.to_json())).await.is_err() {
                            break;
                        }
                    }
                    None => break, // canal cerrado → la lectora terminó
                },
                _ = ping.tick() => {
                    let now = Envelope::now_ms();
                    if now.saturating_sub(writer_seen.load(Ordering::Relaxed)) > LIVENESS_TIMEOUT_MS {
                        break; // nodo mudo: cerramos para forzar reconexión
                    }
                    let p = Envelope::server_ping(cp_w.next_seq());
                    if sink.send(Message::Text(p.to_json())).await.is_err() {
                        break;
                    }
                }
            }
        }
        let _ = sink.close().await;
    });

    // ── Tarea lectora: procesa el uplink del nodo móvil ──
    let mut room: Option<String> = None;
    while let Some(Ok(msg)) = stream.next().await {
        let text = match msg {
            Message::Text(t) => t,
            Message::Close(_) => break,
            _ => continue, // ignoramos binario/ping/pong de transporte
        };
        last_seen.store(Envelope::now_ms(), Ordering::Relaxed);

        let Ok(env) = Envelope::from_json(&text) else {
            continue; // frame malformado: lo descartamos sin romper la sesión
        };

        match env.kind {
            MsgType::Hello => {
                // Registra sala→nodo con su Tag Táctico (modo + firma de hardware)
                // y habilita reanudación rápida por seq.
                room = Some(env.room.clone());
                let tag = env.hello_payload();
                cp.register_node(
                    env.room.clone(),
                    env.node.clone(),
                    tag.mode,
                    tag.device_signature,
                    tx.clone(),
                );
                let _ = tx.send(Envelope::ack_for(&env, cp.next_seq()));
            }
            MsgType::Button => {
                // panic/fail/ready van qos:1 → ack garantizado.
                if env.qos == 1 {
                    let _ = tx.send(Envelope::ack_for(&env, cp.next_seq()));
                }
                // (El panel reacciona aquí: pánico, falla, encuadre listo.)
            }
            MsgType::Health => { /* alimenta el Semáforo; qos:0, sin ack */ }
            MsgType::Ack => { /* el nodo confirmó un downlink qos:1 */ }
            MsgType::Pong => { /* liveness ya actualizado arriba */ }
            _ => {}
        }
    }

    // ── Desconexión: limpia el registro y cierra la escritora ──
    if let Some(r) = room {
        cp.unregister_node(&r);
    }
    drop(tx); // cierra el canal → la escritora termina
    let _ = writer.await;
}
