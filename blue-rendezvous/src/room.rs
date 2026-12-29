//! Registro de salas en memoria pura. Sin disco, sin DB: una sala existe solo
//! mientras haya un WSS vivo dentro. Cuando el último extremo cae, se evapora.
//! Esto mantiene el servicio sin estado persistente, soberano y reiniciable en
//! caliente sin migraciones ni limpieza.

use std::collections::HashMap;
use std::sync::Mutex;
use tokio::sync::mpsc::UnboundedSender;

use crate::protocol::{Role, ServerMsg};

/// Un extremo conectado: su canal de salida y su rol.
struct Conn {
    tx: UnboundedSender<ServerMsg>,
    role: Role,
}

/// Una sala: un host (el Master) y N peers (cámaras/drones/PTZ).
#[derive(Default)]
struct Room {
    conns: HashMap<String, Conn>,
}

impl Room {
    fn host_id(&self) -> Option<String> {
        self.conns
            .iter()
            .find(|(_, c)| c.role == Role::Host)
            .map(|(id, _)| id.clone())
    }
}

/// El casamentero. Thread-safe vía Mutex; las secciones críticas son O(peers)
/// y muy cortas (clonar un Sender), así que el lock jamás es cuello de botella.
#[derive(Default)]
pub struct Registry {
    rooms: Mutex<HashMap<String, Room>>,
}

impl Registry {
    pub fn new() -> Self {
        Self::default()
    }

    /// Reserva un código de sala libre y registra al host. Devuelve el código.
    pub fn create(&self, conn_id: String, tx: UnboundedSender<ServerMsg>) -> String {
        let mut rooms = self.rooms.lock().unwrap();
        let code = loop {
            let candidate = gen_room_code();
            if !rooms.contains_key(&candidate) {
                break candidate;
            }
        };
        let mut room = Room::default();
        room.conns.insert(conn_id, Conn { tx, role: Role::Host });
        rooms.insert(code.clone(), room);
        code
    }

    /// Une un peer a una sala existente. Notifica al host y devuelve true si
    /// la sala existía. Si no existe, false (el cliente recibe Error).
    pub fn join(&self, room: &str, conn_id: String, tx: UnboundedSender<ServerMsg>) -> bool {
        let mut rooms = self.rooms.lock().unwrap();
        let Some(r) = rooms.get_mut(room) else {
            return false;
        };
        // Avisa al host que llegó un dispositivo, dándole su id para señalizarlo.
        if let Some(host) = r.host_id() {
            if let Some(host_conn) = r.conns.get(&host) {
                let _ = host_conn.tx.send(ServerMsg::PeerJoined {
                    peer: conn_id.clone(),
                });
            }
        }
        r.conns.insert(conn_id, Conn { tx, role: Role::Peer });
        true
    }

    /// Reenvía un sobre de señalización. Regla de enrutamiento:
    ///  - Si `to` viene dado, va a ese id exacto.
    ///  - Si lo envía un peer sin `to`, va al host de la sala.
    ///  - Si lo envía el host sin `to`, se ignora (debe nombrar al peer).
    pub fn route_signal(&self, room: &str, from: &str, to: Option<String>, data: serde_json::Value) {
        let rooms = self.rooms.lock().unwrap();
        let Some(r) = rooms.get(room) else { return };
        let Some(sender) = r.conns.get(from) else { return };

        let target = match to {
            Some(id) => Some(id),
            None => match sender.role {
                Role::Peer => r.host_id(),
                Role::Host => None,
            },
        };

        if let Some(target_id) = target {
            if let Some(dest) = r.conns.get(&target_id) {
                let _ = dest.tx.send(ServerMsg::Signal {
                    from: from.to_string(),
                    data,
                });
            }
        }
    }

    /// Saca a un extremo. Si era el host o la sala queda vacía, se elimina la
    /// sala entera y se avisa a los que quedaban (su sesión ya no tiene sentido).
    pub fn leave(&self, room: &str, conn_id: &str) {
        let mut rooms = self.rooms.lock().unwrap();
        let Some(r) = rooms.get_mut(room) else { return };

        let was_host = r
            .conns
            .get(conn_id)
            .map(|c| c.role == Role::Host)
            .unwrap_or(false);
        r.conns.remove(conn_id);

        // Notifica a los sobrevivientes que este extremo se fue.
        for (_, c) in r.conns.iter() {
            let _ = c.tx.send(ServerMsg::PeerLeft {
                peer: conn_id.to_string(),
            });
        }

        // Si cae el host o la sala queda vacía, desmantela la sala.
        if was_host || r.conns.is_empty() {
            rooms.remove(room);
        }
    }
}

/// Código de sala corto, legible y sin caracteres ambiguos (sin 0/O/1/I) para
/// que quepa en un QR pequeño y, en apuro, se pueda dictar por radio.
fn gen_room_code() -> String {
    use rand::Rng;
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let mut rng = rand::thread_rng();
    (0..6)
        .map(|_| ALPHABET[rng.gen_range(0..ALPHABET.len())] as char)
        .collect()
}
