package com.bluestudio.bluenode.ice

import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.bluestudio.bluenode.SrtlaUplink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * IceNodeManager — el director de orquesta del túnel del Nodo.
 *
 * Responsabilidades:
 *   · Mantener VIVO el control WSS al Rendezvous, con reconexión exponencial y
 *     re-join automático (las redes celulares parpadean: asumimos cortes constantes).
 *   · Por cada NIC física que NodeService levante, hilar un [IceTransport] que
 *     negocia su propio camino (directo o TURN) y se lo entrega al bonding C++.
 *   · Cruzar candidatos: firma los locales hacia el Hub y reparte los del Hub a
 *     todos los transports.
 *
 * No conoce de SRT ni de codecs: solo de descubrimiento, señalización y hand-off.
 * La GUI/servicio solo lo arranca con el ticket del QR y le notifica altas/bajas
 * de red. Esa es toda la superficie.
 */
class IceNodeManager(
    private val ticket: BridgeTicket,
    private val srtla: SrtlaUplink,
    private val connectivity: ConnectivityManager,
    private val scope: CoroutineScope,
    private val onState: (String) -> Unit = {},
) {
    companion object {
        private const val TAG = "IceNodeManager"
        private const val BACKOFF_BASE_MS = 1_000L
        private const val BACKOFF_MAX_MS = 15_000L
    }

    private data class Pending(val kindName: String, val useTurn: Boolean)

    @Volatile private var rv: RendezvousClient? = null
    @Volatile private var iceConfig: IceConfig? = null
    @Volatile private var reconnectBackoff = BACKOFF_BASE_MS

    private val transports = ConcurrentHashMap<Network, IceTransport>()
    private val pending = ConcurrentHashMap<Network, Pending>()
    // Candidatos locales acumulados (de todas las NIC) para re-firmar tras reconectar.
    private val localBuffer = Collections.synchronizedList(mutableListOf<IceCandidate>())

    fun start() {
        scope.launch { controlLoop() }
    }

    /** NodeService nos avisa que una NIC física está disponible. */
    fun onNetworkAvailable(network: Network, kindName: String) {
        val useTurn = kindName.equals("CELLULAR", ignoreCase = true)
        val cfg = iceConfig
        if (cfg != null) {
            spinTransport(network, Pending(kindName, useTurn))
        } else {
            // Aún sin config ICE (no llegó `joined`): encolamos para cuando llegue.
            pending[network] = Pending(kindName, useTurn)
        }
    }

    /** La NIC cayó: matamos su transport. El bonding absorbe con la otra ruta. */
    fun onNetworkLost(network: Network) {
        pending.remove(network)
        transports.remove(network)?.stop()
    }

    fun stop() {
        runCatching { rv?.bye() }
        rv?.close()
        transports.values.forEach { it.stop() }
        transports.clear()
        pending.clear()
    }

    // ── Bucle de control resiliente ──────────────────────────────────────────

    private suspend fun CoroutineScope.controlLoop() {
        while (isActive) {
            val closed = CompletableDeferred<Unit>()
            val client = RendezvousClient(ticket.rendezvousWsUrl()).also { rv = it }
            val collector = launch {
                client.events.collect { ev ->
                    if (ev is RendezvousClient.Event.Closed) closed.complete(Unit)
                    else handleEvent(ev)
                }
            }
            Log.i(TAG, "Conectando al Rendezvous: ${ticket.rendezvousWsUrl()}")
            client.connect()

            closed.await()         // bloquea hasta que el WSS muera
            collector.cancel()
            client.close()
            Log.w(TAG, "WSS caído; reintento en ${reconnectBackoff}ms")
            onState("reconectando al puente…")
            delay(reconnectBackoff)
            reconnectBackoff = (reconnectBackoff * 2).coerceAtMost(BACKOFF_MAX_MS)
        }
    }

    private fun handleEvent(ev: RendezvousClient.Event) {
        when (ev) {
            is RendezvousClient.Event.Open -> {
                reconnectBackoff = BACKOFF_BASE_MS
                rv?.joinRoom(ticket.room)
                resignalLocal() // tras reconectar, re-anunciamos lo ya descubierto
                onState("puente conectado; uniéndose a la sala")
            }
            is RendezvousClient.Event.Joined -> {
                iceConfig = ev.ice
                Log.i(TAG, "En la sala ${ev.room}; STUN=${ev.ice.stun.size} TURN=${ev.ice.turn.size}")
                onState("en la sala; descubriendo rutas")
                // Arrancamos los transports que esperaban la config ICE.
                pending.forEach { (net, p) -> spinTransport(net, p) }
                pending.clear()
            }
            is RendezvousClient.Event.Signal -> {
                val remote = parseCandidates(ev.data)
                if (remote.isNotEmpty()) {
                    transports.values.forEach { it.addRemoteCandidates(remote) }
                }
            }
            is RendezvousClient.Event.PeerLeft -> {
                // El Hub se fue del control; si ya hay media directa, sigue fluyendo.
                onState("el Hub salió del canal de control")
            }
            is RendezvousClient.Event.Error ->
                onState("error del rendezvous ${ev.code}: ${ev.message}")
            RendezvousClient.Event.Closed -> { /* lo maneja controlLoop */ }
        }
    }

    // ── Transports por interfaz ──────────────────────────────────────────────

    private fun spinTransport(network: Network, p: Pending) {
        val cfg = iceConfig ?: return
        if (transports.containsKey(network)) return
        val t = IceTransport(
            network = network,
            kindName = p.kindName,
            useTurn = p.useTurn,
            connectivity = connectivity,
            iceConfig = cfg,
            srtla = srtla,
            scope = scope,
            onLocalCandidates = { cands -> publishLocal(cands) },
            onState = { st -> onState("[${p.kindName}] $st") },
        )
        transports[network] = t
        t.start()
    }

    private fun publishLocal(cands: List<IceCandidate>) {
        synchronized(localBuffer) {
            for (c in cands) if (localBuffer.none { it.ip == c.ip && it.port == c.port }) localBuffer.add(c)
        }
        rv?.signal(to = null, data = candidatesEnvelope(cands))
    }

    private fun resignalLocal() {
        val snapshot = synchronized(localBuffer) { localBuffer.toList() }
        if (snapshot.isNotEmpty()) rv?.signal(to = null, data = candidatesEnvelope(snapshot))
    }

    // ── Sobre de candidatos (formato idéntico al que parsea el Hub) ──────────

    private fun candidatesEnvelope(cands: List<IceCandidate>): JSONObject {
        val arr = JSONArray()
        cands.forEach { arr.put(it.wire()) }
        return JSONObject().put("kind", "candidates").put("list", arr)
    }

    private fun parseCandidates(data: JSONObject): List<IceCandidate> {
        if (data.optString("kind") != "candidates") return emptyList()
        val arr = data.optJSONArray("list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { IceCandidate.parse(arr.optString(it)) }
    }
}
