//! Acuñador de credenciales TURN efímeras (mecanismo `use-auth-secret` de coturn,
//! a.k.a. "TURN REST API", RFC-borrador de Uberti/Reddy).
//!
//! El truco soberano: el Nodo NUNCA recibe una contraseña TURN permanente. El
//! Rendezvous y coturn comparten UN secreto estático fuera de banda. El servidor
//! firma un usuario con forma `<expiración_unix>:<sala>` y entrega como password
//! el HMAC-SHA1 de ese usuario. coturn recalcula el mismo HMAC y valida sin tener
//! que conocer al usuario de antemano. Si el QR se filtra, las credenciales ya
//! caducaron. Cero base de datos de usuarios, cero estado.

use base64::Engine;
use hmac::{Hmac, Mac};
use sha1::Sha1;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::protocol::TurnServer;

type HmacSha1 = Hmac<Sha1>;

/// Parámetros del relevo, inyectados por entorno (ver `Config`).
pub struct TurnMinter {
    /// Mismo valor que `static-auth-secret` en turnserver.conf.
    pub secret: String,
    /// URLs públicas del coturn (UDP + TLS).
    pub urls: Vec<String>,
    /// Segundos de validez de cada credencial.
    pub ttl: u64,
}

impl TurnMinter {
    /// Genera credenciales atadas a una sala y con caducidad. El `room` se
    /// incrusta en el usuario solo como trazabilidad/diagnóstico: coturn no lo
    /// interpreta, pero nos deja correlacionar relevos con salas en los logs.
    pub fn mint(&self, room: &str) -> TurnServer {
        let expiry = now_unix() + self.ttl;
        // Usuario = "exp:room"; coturn parte por ':' y solo mira la expiración.
        let username = format!("{expiry}:{room}");

        let mut mac = HmacSha1::new_from_slice(self.secret.as_bytes())
            .expect("HMAC acepta clave de cualquier tamaño");
        mac.update(username.as_bytes());
        let credential = base64::engine::general_purpose::STANDARD.encode(mac.finalize().into_bytes());

        TurnServer {
            urls: self.urls.clone(),
            username,
            credential,
        }
    }
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}
