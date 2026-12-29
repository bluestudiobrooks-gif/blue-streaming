//! Store de llaves efímeras de sala (simula Redis con TTL).
//! En producción esto se respalda en Redis o en el Orchestrator; aquí va
//! en memoria con poda perezosa para mantener el consumo al mínimo.

use std::collections::HashMap;
use std::sync::RwLock;
use std::time::{Duration, Instant};

struct Entry {
    key: String,
    expires: Instant,
}

pub struct KeyStore {
    inner: RwLock<HashMap<String, Entry>>, // clave = room
}

impl KeyStore {
    pub fn new() -> Self {
        Self {
            inner: RwLock::new(HashMap::new()),
        }
    }

    /// Alta de llave para una sala (equivale a SET room key EX ttl).
    pub fn put(&self, room: impl Into<String>, key: impl Into<String>, ttl: Duration) {
        self.inner.write().unwrap().insert(
            room.into(),
            Entry {
                key: key.into(),
                expires: Instant::now() + ttl,
            },
        );
    }

    /// Revoca la llave de una sala (el operador expulsó la fuente). Aunque la
    /// cámara reintente publicar, el authHook la rechazará: no hay reingreso.
    pub fn revoke(&self, room: &str) {
        self.inner.write().unwrap().remove(room);
    }

    /// Valida la llave de publicación y poda la entrada si ya expiró.
    pub fn validate(&self, room: &str, key: &str) -> bool {
        let mut g = self.inner.write().unwrap();
        match g.get(room) {
            Some(e) if e.expires > Instant::now() => ct_eq(e.key.as_bytes(), key.as_bytes()),
            Some(_) => {
                g.remove(room); // expirada → la barremos
                false
            }
            None => false,
        }
    }
}

/// Comparación en tiempo constante: no filtra la llave por timing.
fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b) {
        diff |= x ^ y;
    }
    diff == 0
}
