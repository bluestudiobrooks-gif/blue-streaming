package com.bluestudio.bluenode.ice

import android.util.Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Cliente de señalización del Nodo: WSS al Rendezvous soberano.
 *
 * Espejo del protocolo de `blue-rendezvous/src/protocol.rs`. El Nodo es PEER:
 * envía `join_room`, recibe `joined` (con la config ICE efímera) y cruza sobres
 * `signal` opacos con el Hub. Una sola conexión; la RESILENCIA (reconexión con
 * backoff, re-join) la orquesta [IceNodeManager], que recrea este cliente cuando
 * el celular parpadea. Aquí solo vivimos un ciclo de conexión.
 */
class RendezvousClient(
    private val wsUrl: String,
) {
    companion object {
        private const val TAG = "RendezvousClient"
    }

    /** Eventos que la máquina de estados consume. */
    sealed interface Event {
        /** El WSS quedó abierto: el manager envía `join_room` y re-firma candidatos. */
        object Open : Event
        data class Joined(val room: String, val selfId: String, val ice: IceConfig) : Event
        data class Signal(val from: String, val data: JSONObject) : Event
        data class PeerLeft(val peer: String) : Event
        data class Error(val code: Int, val message: String) : Event
        /** El transporte WSS se cerró/cayó: el manager decide reconectar. */
        object Closed : Event
    }

    private val _events = MutableSharedFlow<Event>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private val client = OkHttpClient.Builder()
        // Ping de keep-alive del propio WS: detecta a tiempo el túnel muerto en
        // redes móviles que "parpadean" sin avisar (TCP medio-abierto).
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var closedEmitted = false

    fun connect() {
        closedEmitted = false
        val req = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // OkHttp descarta `send()` antes de abrir: avisamos para que el
                // manager haga el join_room justo ahora, no antes.
                _events.tryEmit(Event.Open)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { dispatch(JSONObject(text)) }
                    .onFailure { Log.w(TAG, "sobre ilegible: ${it.message}") }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                emitClosed()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WSS caído: ${t.message}")
                emitClosed()
            }
        })
    }

    /** Traduce un sobre del servidor a [Event]. */
    private fun dispatch(o: JSONObject) {
        when (o.optString("t")) {
            "joined" -> {
                val ice = parseIce(o.optJSONObject("ice"))
                _events.tryEmit(Event.Joined(o.optString("room"), o.optString("self_id"), ice))
            }
            "signal" -> {
                val data = o.optJSONObject("data") ?: JSONObject()
                _events.tryEmit(Event.Signal(o.optString("from"), data))
            }
            "peer_left" -> _events.tryEmit(Event.PeerLeft(o.optString("peer")))
            "error" -> _events.tryEmit(Event.Error(o.optInt("code"), o.optString("message")))
            "pong" -> {} // latido vivo; nada que hacer
            else -> {}    // peer_joined / room_created no aplican al peer
        }
    }

    private fun parseIce(o: JSONObject?): IceConfig {
        if (o == null) return IceConfig(emptyList(), emptyList(), 0)
        val stun = o.optJSONArray("stun")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        } ?: emptyList()
        val turn = o.optJSONArray("turn")?.let { arr ->
            (0 until arr.length()).mapNotNull { idx ->
                val t = arr.optJSONObject(idx) ?: return@mapNotNull null
                val urls = t.optJSONArray("urls")?.let { u ->
                    (0 until u.length()).map { u.getString(it) }
                } ?: emptyList()
                TurnServer(urls, t.optString("username"), t.optString("credential"))
            }
        } ?: emptyList()
        return IceConfig(stun, turn, o.optLong("ttl"))
    }

    // ── Envío (cliente → servidor) ───────────────────────────────────────────

    fun joinRoom(room: String) =
        sendJson(JSONObject().put("t", "join_room").put("room", room))

    /** Sobre opaco de candidatos. `to=null` → el servidor lo enruta al host. */
    fun signal(to: String?, data: JSONObject) {
        val o = JSONObject().put("t", "signal").put("data", data)
        if (to != null) o.put("to", to)
        sendJson(o)
    }

    fun ping() = sendJson(JSONObject().put("t", "ping"))

    fun bye() {
        sendJson(JSONObject().put("t", "bye"))
        ws?.close(1000, null)
    }

    private fun sendJson(o: JSONObject): Boolean = ws?.send(o.toString()) ?: false

    fun close() {
        ws?.close(1000, null)
        ws = null
    }

    private fun emitClosed() {
        if (!closedEmitted) {
            closedEmitted = true
            _events.tryEmit(Event.Closed)
        }
    }
}
