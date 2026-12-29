package com.bluestudio.bluenode.ice

import android.net.Uri

/**
 * Modelos compartidos del cliente ICE del Nodo (Fase 4).
 *
 * El cable casa byte a byte con el Hub (Rust): los candidatos viajan como
 * `ip:port|kind` y los sobres de señalización como `{"kind":"candidates",...}`.
 * Aquí NO hay lógica de red; solo tipos y parsers puros, fáciles de auditar.
 */

/** Tipo de candidato ICE. El orden de preferencia es host > srflx > relay. */
enum class CandidateKind(val wire: String) {
    HOST("host"),
    SRFLX("srflx"),
    RELAY("relay");

    companion object {
        fun fromWire(s: String): CandidateKind? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * Un candidato: por dónde se nos puede alcanzar. `ip` puede ser IPv4 o IPv6; la
 * forma de cable usa corchetes para IPv6 igual que `SocketAddr` de Rust, de modo
 * que el Hub lo parsea sin ambigüedad.
 */
data class IceCandidate(val kind: CandidateKind, val ip: String, val port: Int) {

    /** "1.2.3.4:5000|host" o "[2001:db8::1]:5000|relay". */
    fun wire(): String {
        val host = if (ip.contains(':')) "[$ip]" else ip
        return "$host:$port|${kind.wire}"
    }

    companion object {
        /** Inversa de [wire]; tolera IPv6 entre corchetes. Null si no parsea. */
        fun parse(s: String): IceCandidate? {
            val pipe = s.lastIndexOf('|')
            if (pipe <= 0) return null
            val kind = CandidateKind.fromWire(s.substring(pipe + 1)) ?: return null
            val addr = s.substring(0, pipe)
            val (ip, port) = splitHostPort(addr) ?: return null
            return IceCandidate(kind, ip, port)
        }

        /** Separa "host:port" respetando IPv6 "[..]:port". */
        fun splitHostPort(addr: String): Pair<String, Int>? {
            if (addr.startsWith("[")) {
                val end = addr.indexOf(']')
                if (end < 0 || end + 1 >= addr.length || addr[end + 1] != ':') return null
                val ip = addr.substring(1, end)
                val port = addr.substring(end + 2).toIntOrNull() ?: return null
                return ip to port
            }
            val colon = addr.lastIndexOf(':')
            if (colon <= 0) return null
            val ip = addr.substring(0, colon)
            val port = addr.substring(colon + 1).toIntOrNull() ?: return null
            return ip to port
        }
    }
}

/**
 * Lo que el QR del Hub codifica: `bluehub://<host>/<ROOM>?psk=<hex>`. El Nodo lo
 * lee del escáner, abre el WSS al mismo Rendezvous y deriva de la PSK la
 * passphrase SRT-AES (cripto de punta a punta: ni el relay TURN ve claro).
 */
data class BridgeTicket(
    val rendezvousHost: String,
    val room: String,
    val psk: String,
) {
    /** URL de control que casa con `host_of` del Hub (`wss://host/rtc`). */
    fun rendezvousWsUrl(): String = "wss://$rendezvousHost/rtc"

    /**
     * Passphrase SRT-AES derivada de la PSK. La PSK es el secreto compartido que el
     * Hub acuñó y metió en el QR; la usamos VERBATIM como `SRTO_PASSPHRASE` (cae de
     * lleno en el rango 10–79 chars que exige SRT). Como AMBOS extremos parten del
     * mismo string, la clave AES converge sin un intercambio extra: el video viaja
     * cifrado de punta a punta y ni el relay TURN —que solo mueve datagramas opacos—
     * ve un frame en claro. El Hub DEBE armar su listener SRT con esta misma PSK.
     */
    fun srtPassphrase(): String = psk

    companion object {
        fun parse(deepLink: String): BridgeTicket? = runCatching {
            val uri = Uri.parse(deepLink)
            if (uri.scheme != "bluehub") return null
            val host = uri.host ?: return null
            // El código de sala es el primer (y único) segmento de ruta.
            val room = uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
            val psk = uri.getQueryParameter("psk") ?: return null
            BridgeTicket(host, room, psk)
        }.getOrNull()
    }
}

/** Config ICE que el Rendezvous entrega en `joined`: por dónde punzar y relevar. */
data class IceConfig(
    val stun: List<String>,
    val turn: List<TurnServer>,
    val ttl: Long,
)

/** Servidor TURN con credenciales EFÍMERAS firmadas por HMAC (caducan en `ttl`). */
data class TurnServer(
    val urls: List<String>,
    val username: String,
    val credential: String,
)
