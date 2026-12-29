package com.bluestudio.bluenode.ice

import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.bluestudio.bluenode.SrtlaUplink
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
import java.util.Collections

/**
 * IceTransport — la negociación ICE de UNA interfaz física (Wi-Fi o Celular).
 *
 * Cada NIC corre su PROPIO gathering y su propio camino, porque el bonding SRTLA
 * agrega rutas heterogéneas: una puede ir directa por Wi-Fi (LAN/cono) y otra por
 * relay TURN sobre 5G (CGNAT). Al final, ESTA clase entrega a C++ el fd correcto:
 *   · Directo → el mismísimo socket que punzó el agujero (atado a la NIC).
 *   · Relay   → un socket de loopback puenteado por [TurnRelay] hacia el TURN.
 *
 * Filosofía de campo: las redes móviles parpadean. Si la ruta se cae, el
 * [IceNodeManager] destruye y recrea este transport; aquí no intentamos heroísmos
 * de auto-curación: somos desechables y baratos de recrear.
 */
class IceTransport(
    private val network: Network,
    private val kindName: String,          // "WIFI" / "CELLULAR" → política de reparto en C++
    private val useTurn: Boolean,          // celular: TURN obligatorio como respaldo
    private val connectivity: ConnectivityManager,
    private val iceConfig: IceConfig,
    private val srtla: SrtlaUplink,
    private val scope: CoroutineScope,
    private val onLocalCandidates: (List<IceCandidate>) -> Unit,
    private val onState: (State) -> Unit,
) {
    companion object {
        private const val TAG = "IceTransport"
        private const val DIRECT_DEADLINE_MS = 6_000L  // tras esto, caemos a TURN
        private const val WIFI_DEADLINE_MS = 12_000L   // Wi-Fi insiste más en directo
        private const val PUNCH_RECV_TIMEOUT = 200      // ms por intento de recepción
    }

    enum class State { GATHERING, PUNCHING, CONNECTED_DIRECT, CONNECTED_RELAY, FAILED }

    // Candidatos remotos (del Hub) que van llegando por señalización.
    private val remotes = Collections.synchronizedList(mutableListOf<IceCandidate>())

    private var directSocket: DatagramSocket? = null
    private var turnClient: TurnClient? = null
    private var turnRelay: TurnRelay? = null
    private var refreshJob: Job? = null
    @Volatile private var done = false
    // Si el socket de punch acabó entregado a C++, su cierre lo gobierna srtla.
    @Volatile private var directHandedToCpp = false

    /** El manager empuja aquí los candidatos del Hub conforme llegan. */
    fun addRemoteCandidates(list: List<IceCandidate>) {
        synchronized(remotes) {
            for (c in list) if (remotes.none { it.ip == c.ip && it.port == c.port }) remotes.add(c)
        }
    }

    fun start() {
        scope.launch { run() }
    }

    private suspend fun run() {
        onState(State.GATHERING)

        val sock = runCatching {
            // bindSocket liga TODO el tráfico del socket a esta NIC física concreta.
            DatagramSocket().also { network.bindSocket(it) }
        }.getOrElse {
            Log.w(TAG, "[$kindName] no se pudo atar socket a la NIC: ${it.message}")
            onState(State.FAILED); return
        }
        directSocket = sock

        // ── Gathering: host (direcciones de la NIC) + srflx (STUN) ──
        val local = mutableListOf<IceCandidate>()
        local += gatherHost(sock.localPort)
        gatherSrflx(sock)?.let { local += it }

        // ── TURN obligatorio en celular: pedimos allocation y candidato relay ──
        if (useTurn) {
            val relayCand = allocateTurn()
            if (relayCand != null) local += relayCand
        }

        if (local.isEmpty()) { onState(State.FAILED); return }
        onLocalCandidates(local) // → el manager los firma y los manda al Hub

        // ── Punch directo (con deadline) ──
        onState(State.PUNCHING)
        val deadline = if (useTurn) DIRECT_DEADLINE_MS else WIFI_DEADLINE_MS
        val confirmed = punchDirect(sock, deadline)

        if (confirmed != null) {
            handoffDirect(sock, confirmed)
            return
        }

        // ── Sin camino directo: caemos al relevo TURN (si lo hay) ──
        if (useTurn && turnClient != null) {
            handoffRelay()
        } else {
            Log.w(TAG, "[$kindName] sin camino directo y sin TURN: enlace caído")
            onState(State.FAILED)
        }
    }

    // ── Gathering ────────────────────────────────────────────────────────────

    private fun gatherHost(localPort: Int): List<IceCandidate> {
        val lp = connectivity.getLinkProperties(network) ?: return emptyList()
        return lp.linkAddresses.mapNotNull { la ->
            val a = la.address
            if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress) null
            else a.hostAddress?.let { IceCandidate(CandidateKind.HOST, it, localPort) }
        }
    }

    private suspend fun gatherSrflx(sock: DatagramSocket): IceCandidate? = withContext(Dispatchers.IO) {
        for (server in iceConfig.stun) {
            val addr = resolveStun(server) ?: continue
            val txn = Stun.newTransactionId()
            val req = Stun.Builder(Stun.METHOD_BINDING, Stun.CLASS_REQUEST, txn).build()
            val mapped = runCatching {
                sock.soTimeout = 800
                sock.send(DatagramPacket(req, req.size, addr.address, addr.port))
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                Stun.parse(buf, pkt.length)?.xorMapped()
            }.getOrNull()
            if (mapped != null) {
                return@withContext IceCandidate(
                    CandidateKind.SRFLX, mapped.address.hostAddress ?: continue, mapped.port,
                )
            }
        }
        null
    }

    private suspend fun allocateTurn(): IceCandidate? {
        val server = iceConfig.turn.firstOrNull() ?: return null
        val uri = server.urls.firstOrNull { it.contains("transport=udp") } ?: server.urls.firstOrNull() ?: return null
        val client = TurnClient(network, uri, server.username, server.credential)
        val alloc = client.allocate() ?: run {
            Log.w(TAG, "[$kindName] Allocate TURN falló")
            return null
        }
        turnClient = client
        // Refresco periódico para sobrevivir sesiones largas en campo.
        refreshJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay((client.lifetimeSec().coerceAtLeast(60) / 2) * 1000L)
                if (!client.refresh()) Log.w(TAG, "[$kindName] refresh TURN falló")
            }
        }
        return IceCandidate(
            CandidateKind.RELAY, alloc.relayed.address.hostAddress ?: return null, alloc.relayed.port,
        )
    }

    // ── Punch directo (probador + respondedor sobre el mismo socket) ─────────

    private suspend fun punchDirect(sock: DatagramSocket, deadlineMs: Long): InetSocketAddress? =
        withContext(Dispatchers.IO) {
            val buf = ByteArray(1500)
            val start = SystemClock.elapsedRealtime()
            sock.soTimeout = PUNCH_RECV_TIMEOUT
            while (isActive && SystemClock.elapsedRealtime() - start < deadlineMs) {
                // Ráfaga: Binding Request a cada candidato del Hub (sin atributos,
                // length 0 — espejo exacto del request del Hub).
                val targets = synchronized(remotes) { remotes.toList() }
                for (r in targets) {
                    val req = Stun.Builder(Stun.METHOD_BINDING, Stun.CLASS_REQUEST).build()
                    runCatching {
                        sock.send(DatagramPacket(req, req.size, InetSocketAddress(r.ip, r.port).address, r.port))
                    }
                }
                // Escucha: un Request entrante lo CONTESTAMOS (y prueba el camino);
                // un Success a nuestra prueba también confirma.
                val hit = runCatching {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val from = pkt.socketAddress as InetSocketAddress
                    if (!Stun.looksLikeStun(buf, pkt.length)) return@runCatching null
                    val p = Stun.parse(buf, pkt.length) ?: return@runCatching null
                    when {
                        p.method == Stun.METHOD_BINDING && p.cls == Stun.CLASS_REQUEST -> {
                            val resp = Stun.Builder(Stun.METHOD_BINDING, Stun.CLASS_SUCCESS, p.txn)
                                .addRaw(Stun.ATTR_XOR_MAPPED_ADDRESS, Stun.encodeXorAddress(from, p.txn))
                                .build()
                            sock.send(DatagramPacket(resp, resp.size, from.address, from.port))
                            from
                        }
                        p.method == Stun.METHOD_BINDING && p.cls == Stun.CLASS_SUCCESS -> from
                        else -> null
                    }
                }.getOrNull()
                if (hit != null) return@withContext hit
            }
            null
        }

    // ── Hand-off al motor C++ (la sobrecarga parcheada en la Fase 2) ─────────

    private fun handoffDirect(sock: DatagramSocket, remote: InetSocketAddress) {
        val ip = remote.address.hostAddress ?: run { onState(State.FAILED); return }
        val ok = srtla.addBoundLink(network, kindName, sock, ip, remote.port)
        if (ok) {
            directHandedToCpp = true
            Log.i(TAG, "[$kindName] CAMINO DIRECTO ↔ $remote → entregado al bonding")
            onState(State.CONNECTED_DIRECT)
        } else {
            onState(State.FAILED)
        }
        done = true
    }

    private suspend fun handoffRelay() {
        val client = turnClient ?: run { onState(State.FAILED); return }
        val turnSock = client.turnSocket() ?: run { onState(State.FAILED); return }

        // Elegimos el destino del peer en el relay: su srflx (público) primero.
        val hub = synchronized(remotes) {
            remotes.firstOrNull { it.kind == CandidateKind.SRFLX }
                ?: remotes.firstOrNull { it.kind == CandidateKind.RELAY }
                ?: remotes.firstOrNull()
        } ?: run {
            Log.w(TAG, "[$kindName] TURN listo pero sin candidato del Hub")
            onState(State.FAILED); return
        }
        val hubAddr = InetSocketAddress(hub.ip, hub.port)
        val channel = TurnClient.CHANNEL_BASE

        if (!client.createPermission(hubAddr) || !client.channelBind(hubAddr, channel)) {
            Log.w(TAG, "[$kindName] permiso/canal TURN falló hacia $hubAddr")
            onState(State.FAILED); return
        }

        // Par de loopback: el fd que recibe C++ es el extremo local; el otro
        // extremo lo bombea TurnRelay envolviendo/desenvolviendo ChannelData.
        val cppSock = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val bridge = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val relay = TurnRelay(turnSock, channel, cppSock.localPort, bridge).also { it.start(scope) }
        turnRelay = relay

        // C++ manda su SRT a 127.0.0.1:bridge; el egress real sale por el celular.
        val ok = srtla.addBoundLink(network, kindName, cppSock, "127.0.0.1", bridge.localPort)
        if (ok) {
            Log.i(TAG, "[$kindName] RELEVO TURN ↔ $hubAddr (canal $channel) → bonding")
            onState(State.CONNECTED_RELAY)
        } else {
            relay.stop(); cppSock.close()
            onState(State.FAILED)
        }
        done = true
    }

    // ── Teardown (el manager nos recrea si la red parpadea) ──────────────────

    fun stop() {
        done = true
        refreshJob?.cancel()
        turnRelay?.stop()
        turnClient?.close()
        srtla.removeLink(network) // cierra el socket entregado (directo o loopback)
        // El socket de punch SOLO lo cerramos si NO acabó entregado a C++ (camino
        // relay o fallido); si fue directo, srtla.removeLink ya lo cerró.
        if (!directHandedToCpp) runCatching { directSocket?.close() }
    }

    private fun resolveStun(s: String): InetSocketAddress? = runCatching {
        val hostPort = s.removePrefix("stun:").removePrefix("stuns:")
        val (host, port) = IceCandidate.splitHostPort(hostPort) ?: (hostPort to 3478)
        InetSocketAddress(host, port)
    }.getOrNull()
}
