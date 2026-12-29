package com.bluestudio.bluenode.ice

import android.net.Network
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Cliente TURN del Nodo (RFC 5766) — el relevo soberano OBLIGATORIO para las
 * interfaces móviles. En 5G/CGNAT el hole punching directo casi siempre falla,
 * así que el Nodo PIDE una *allocation* al TURN del Rendezvous con credenciales
 * efímeras y enruta el media por ahí.
 *
 * El socket TURN se ata a la [network] celular concreta (egress garantizado por
 * el 5G). El control (Allocate/Refresh/CreatePermission/ChannelBind) habla STUN
 * con MESSAGE-INTEGRITY; el plano de datos usa ChannelData (4 B de cabecera, lo
 * más barato).
 *
 * Honestidad: implementación manual; el ajuste fino de NONCE caducado (438) y la
 * validación byte-exacta contra el coturn real son endurecimiento on-device.
 */
class TurnClient(
    private val network: Network,
    serverUri: String,
    private val username: String,
    private val password: String,
) {
    companion object {
        private const val TAG = "TurnClient"
        private const val RTO_MS = 500            // retransmisión base STUN
        private const val MAX_RETRIES = 5
        private const val DEFAULT_LIFETIME = 600  // s, si el server no dice otra cosa
        const val CHANNEL_BASE = 0x4000           // rango legal de canales TURN
    }

    data class Allocation(val relayed: InetSocketAddress, val lifetimeSec: Int)

    private val server: InetSocketAddress = parseTurnUri(serverUri)
    private var socket: DatagramSocket? = null
    private var realmBytes: ByteArray = ByteArray(0)
    private var nonce: ByteArray = ByteArray(0)
    private var key: ByteArray = ByteArray(0)
    @Volatile private var lifetime: Int = DEFAULT_LIFETIME

    /** El socket atado al celular que carga TODO el tráfico TURN (control+datos). */
    fun turnSocket(): DatagramSocket? = socket

    // ── Allocate (con baile de 401 REALM/NONCE) ──────────────────────────────

    suspend fun allocate(): Allocation? = withContext(Dispatchers.IO) {
        val sock = runCatching {
            DatagramSocket().also {
                network.bindSocket(it)   // egress por la NIC celular
                it.connect(server)        // todo el TURN va al server
                it.soTimeout = RTO_MS
            }
        }.getOrElse { Log.w(TAG, "no se pudo atar el socket TURN: ${it.message}"); return@withContext null }
        socket = sock

        // 1ª Allocate SIN credenciales → esperamos 401 con REALM + NONCE.
        var resp = transact(
            sock,
            Stun.Builder(Stun.METHOD_ALLOCATE, Stun.CLASS_REQUEST)
                .addRequestedTransportUdp()
                .addFingerprint()
                .build(),
        ) ?: return@withContext null

        if (resp.cls == Stun.CLASS_ERROR && resp.errorCode() == 401) {
            realmBytes = resp.attrs[Stun.ATTR_REALM] ?: return@withContext null
            nonce = resp.nonce() ?: return@withContext null
            key = Stun.longTermKey(username, String(realmBytes, Charsets.UTF_8), password)
            resp = transact(sock, buildAllocateAuthed()) ?: return@withContext null
        }
        if (resp.cls != Stun.CLASS_SUCCESS) {
            Log.w(TAG, "Allocate falló: clase=${resp.cls} err=${resp.errorCode()}")
            return@withContext null
        }
        val relayed = resp.xorRelayed() ?: return@withContext null
        lifetime = resp.lifetime() ?: DEFAULT_LIFETIME
        Log.i(TAG, "TURN allocation OK: relayed=$relayed lifetime=${lifetime}s")
        Allocation(relayed, lifetime)
    }

    private fun buildAllocateAuthed(): ByteArray =
        Stun.Builder(Stun.METHOD_ALLOCATE, Stun.CLASS_REQUEST)
            .addRequestedTransportUdp()
            .addString(Stun.ATTR_USERNAME, username)
            .addRaw(Stun.ATTR_REALM, realmBytes)
            .addRaw(Stun.ATTR_NONCE, nonce)
            .addMessageIntegrity(key)
            .addFingerprint()
            .build()

    // ── Permiso + canal hacia el peer (el Hub) ───────────────────────────────

    /** Abre permiso para recibir del peer (cortafuegos del relay). */
    suspend fun createPermission(peer: InetSocketAddress): Boolean = withContext(Dispatchers.IO) {
        val sock = socket ?: return@withContext false
        val resp = authedTransact(sock, Stun.METHOD_CREATE_PERMISSION) {
            it.addXorPeerAddress(peer)
        } ?: return@withContext false
        resp.cls == Stun.CLASS_SUCCESS
    }

    /** Liga un número de canal al peer: a partir de aquí el media va por ChannelData. */
    suspend fun channelBind(peer: InetSocketAddress, channel: Int): Boolean = withContext(Dispatchers.IO) {
        val sock = socket ?: return@withContext false
        val resp = authedTransact(sock, Stun.METHOD_CHANNEL_BIND) {
            it.addChannelNumber(channel).addXorPeerAddress(peer)
        } ?: return@withContext false
        resp.cls == Stun.CLASS_SUCCESS
    }

    /** Renueva la allocation; el manager lo llama a lifetime/2 mientras viva. */
    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        val sock = socket ?: return@withContext false
        val resp = authedTransact(sock, Stun.METHOD_REFRESH) {
            it.addU32(Stun.ATTR_LIFETIME, lifetime)
        } ?: return@withContext false
        resp.cls == Stun.CLASS_SUCCESS
    }

    fun lifetimeSec(): Int = lifetime

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    /**
     * Transacción autenticada genérica con UN reintento si el NONCE caducó (438):
     * el server entrega un NONCE fresco y reintentamos. Robustez ante sesiones
     * TURN largas en campo.
     */
    private fun authedTransact(
        sock: DatagramSocket,
        method: Int,
        attrs: (Stun.Builder) -> Stun.Builder,
    ): Stun.Parsed? {
        repeat(2) {
            val req = Stun.Builder(method, Stun.CLASS_REQUEST).let { b ->
                attrs(b)
                    .addString(Stun.ATTR_USERNAME, username)
                    .addRaw(Stun.ATTR_REALM, realmBytes)
                    .addRaw(Stun.ATTR_NONCE, nonce)
                    .addMessageIntegrity(key)
                    .addFingerprint()
                    .build()
            }
            val resp = transact(sock, req) ?: return null
            if (resp.cls == Stun.CLASS_ERROR && resp.errorCode() == 438) {
                // NONCE caducado: tomamos el nuevo y reintentamos una vez.
                resp.nonce()?.let { nonce = it }
                resp.attrs[Stun.ATTR_REALM]?.let {
                    realmBytes = it
                    key = Stun.longTermKey(username, String(realmBytes, Charsets.UTF_8), password)
                }
                return@repeat
            }
            return resp
        }
        return null
    }

    /** Envía un request y espera su respuesta con retransmisión exponencial. */
    private fun transact(sock: DatagramSocket, req: ByteArray): Stun.Parsed? {
        val buf = ByteArray(1500)
        var backoff = RTO_MS
        repeat(MAX_RETRIES) {
            runCatching {
                sock.send(DatagramPacket(req, req.size))
                sock.soTimeout = backoff
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                Stun.parse(buf, pkt.length)
            }.onSuccess { if (it != null) return it }
            backoff = (backoff * 2).coerceAtMost(1600)
        }
        return null
    }

    private fun parseTurnUri(uri: String): InetSocketAddress {
        // "turn:host:3478?transport=udp" / "turns:host:5349"
        val noScheme = uri.removePrefix("turns:").removePrefix("turn:")
        val hostPort = noScheme.substringBefore('?')
        val (host, port) = IceCandidate.splitHostPort(hostPort) ?: (hostPort to 3478)
        return InetSocketAddress(host, port)
    }
}

/**
 * TurnRelay — el puente que mantiene a C++ como un repartidor TONTO de bytes.
 *
 * El motor nativo solo sabe `sendto(fd, datos, destino)` en CRUDO; TURN exige
 * envolver cada datagrama en ChannelData (4 B). Reconciliamos sin ensuciar C++:
 *
 *   C++  ──sendto(fd, SRT, 127.0.0.1:bridge)──►  [bridgeSocket]  (Kotlin)
 *                                                      │ envuelve ChannelData
 *                                                      ▼
 *                                              [turnSocket@celular] ──► TURN ──► Hub
 *
 *   Hub ──► TURN ──► [turnSocket] ──ChannelData──►  (Kotlin) ─desenvuelve─►
 *                                              127.0.0.1:cpp  ──recvfrom──►  C++
 *
 * Así el fd que recibe C++ es un socket de loopback (no de red): el egress real
 * por el celular y el framing TURN viven AQUÍ, en el plano de control Kotlin,
 * exactamente donde dijimos que debía vivir ICE/STUN/TURN.
 */
class TurnRelay(
    private val turnSocket: DatagramSocket,
    private val channel: Int,
    private val cppLoopbackPort: Int,   // a dónde reenviar el media entrante (lo lee C++)
    private val bridgeSocket: DatagramSocket, // donde Kotlin recibe lo que C++ envía
) {
    companion object {
        private const val TAG = "TurnRelay"
        private val LOOPBACK = InetSocketAddress("127.0.0.1", 0).address
    }

    private val jobs = mutableListOf<Job>()

    fun start(scope: CoroutineScope) {
        // Salida: C++ → bridge → ChannelData → TURN.
        jobs += scope.launch(Dispatchers.IO) {
            val buf = ByteArray(1500)
            while (isActive) {
                runCatching {
                    val pkt = DatagramPacket(buf, buf.size)
                    bridgeSocket.receive(pkt)
                    val framed = Stun.channelData(channel, buf, pkt.offset, pkt.length)
                    turnSocket.send(DatagramPacket(framed, framed.size))
                }.onFailure { if (isActive) Log.w(TAG, "bridge→turn: ${it.message}") }
            }
        }
        // Entrada: TURN → ChannelData → desenvolver → C++ (127.0.0.1:cpp).
        jobs += scope.launch(Dispatchers.IO) {
            val buf = ByteArray(1500)
            val dst = InetSocketAddress(LOOPBACK, cppLoopbackPort)
            while (isActive) {
                runCatching {
                    val pkt = DatagramPacket(buf, buf.size)
                    turnSocket.receive(pkt)
                    if (Stun.looksLikeChannelData(buf, pkt.length)) {
                        val ch = Stun.readU16(buf, 0)
                        val len = Stun.readU16(buf, 2)
                        if (ch == channel && 4 + len <= pkt.length) {
                            bridgeSocket.send(DatagramPacket(buf, 4, len, dst.address, dst.port))
                        }
                    }
                    // STUN puro (Data indication / respuestas de refresh) → ignorado:
                    // usamos canales, no indications, para el plano de datos.
                }.onFailure { if (isActive) Log.w(TAG, "turn→bridge: ${it.message}") }
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        runCatching { bridgeSocket.close() }
    }
}
