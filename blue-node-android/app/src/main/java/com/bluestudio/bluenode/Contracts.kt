package com.bluestudio.bluenode

import android.net.Network
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Contratos de pegamento entre las 4 clases maestras. Son finos a propósito: la
 * lógica vive en las clases maestras; esto solo las conecta.
 */

/**
 * Tag Táctico: cómo se identifica el nodo ante el Hub en el mensaje `hello`.
 * Espejo exacto de `NodeMode` + `HelloPayload` en protocol.rs (lado Rust). El
 * Hub lo usa para pintar la fuente y decidir qué controles habilita.
 */
enum class NodeMode(val wire: String) {
    /** Lente del propio teléfono → encoder local, controlable en vivo. */
    CAMERA("camera"),

    /** Field Relay: puente zero-copy para hardware externo (dron / OBSBOT). */
    RELAY("relay");
}

/**
 * Identidad que viaja en el `hello`. `deviceSignature` es texto libre (p.ej.
 * "dji_drone", "obsbot", "internal_lens") para no encerrar el catálogo de
 * hardware en el protocolo; el Hub solo lo usa para iconografía y advertencias.
 */
data class NodeIdentity(
    val mode: NodeMode,
    val deviceSignature: String,
) {
    /** Payload JSON del `hello`, idéntico al que espera `HelloPayload` en Rust. */
    fun helloPayload(): String =
        """{"mode":"${mode.wire}","deviceSignature":"$deviceSignature"}"""
}

/** Órdenes que el Hub envía al nodo por el canal de control (WS / SRT control). */
sealed interface HubCommand {
    data class SetBitrate(val bps: Int) : HubCommand
    data class SetResolution(val width: Int, val height: Int, val fps: Int) : HubCommand
    data class Haptic(val pattern: TacticalHardware.HapticPattern) : HubCommand
}

/**
 * Bus de estado reactivo. El NodeService PUBLICA; la UI (Edge Lighting) y la
 * háptica OBSERVAN. Desacopla el motor de la presentación.
 */
object StateBus {
    private val _bonding = MutableStateFlow(NodeService.BondingState.OFFLINE)
    val bonding: StateFlow<NodeService.BondingState> = _bonding.asStateFlow()

    private val _haptics = MutableSharedFlow<TacticalHardware.HapticPattern>(extraBufferCapacity = 8)
    val haptics: SharedFlow<TacticalHardware.HapticPattern> = _haptics.asSharedFlow()

    /** Endpoints locales que las cámaras de campo deben usar. La UI los muestra en grande. */
    private val _endpoints = MutableStateFlow(RelayEndpoints())
    val endpoints: StateFlow<RelayEndpoints> = _endpoints.asStateFlow()

    /** Telemetría de codificación para el HUD del Reportero (modo cámara). */
    private val _telemetry = MutableStateFlow(CameraTelemetry())
    val telemetry: StateFlow<CameraTelemetry> = _telemetry.asStateFlow()

    /** Progreso del túnel ICE soberano (modo puente). La UI lo pinta en vivo. */
    private val _bridge = MutableStateFlow(BridgeStatus())
    val bridge: StateFlow<BridgeStatus> = _bridge.asStateFlow()

    fun publish(state: NodeService.BondingState) { _bonding.value = state }
    fun publishHaptic(pattern: TacticalHardware.HapticPattern) { _haptics.tryEmit(pattern) }
    fun publishEndpoints(e: RelayEndpoints) { _endpoints.value = e }
    fun publishTelemetry(t: CameraTelemetry) { _telemetry.value = t }
    fun publishBridge(s: BridgeStatus) { _bridge.value = s }
}

/**
 * Estado del Puente ICE para el operador en campo. No es telemetría fina: es la
 * señal de "cero toques" de que el túnel soberano se está levantando contra el Hub
 * remoto. [phase] colorea el indicador; [detail] es el texto humano del IceManager.
 */
data class BridgeStatus(
    val phase: Phase = Phase.IDLE,
    val room: String = "",
    val detail: String = "",
) {
    enum class Phase { IDLE, ESTABLISHING, LIVE, FAILED }

    val active: Boolean get() = phase != Phase.IDLE
}

/**
 * Lo que el HUD de broadcast pinta sobre la vista óptica. El bitrate y el formato
 * pueden cambiar EN VIVO si el Hub ordena una degradación: la UI los observa y se
 * actualiza sin tocar la cámara.
 */
data class CameraTelemetry(
    val bitrateKbps: Int = 0,
    val lossPerSec: Int = 0,
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 60,
) {
    /** Etiqueta compacta tipo "1080p · 60fps" para el HUD. */
    val formatLabel: String get() = "${height}p · ${fps}fps"
}

/** Lo que el Field Relay expone a las cámaras locales (mostrado en Modo Táctico). */
data class RelayEndpoints(
    val rtmp: String = "",
    val srt: String = "",
    val room: String = "",
    val hubPaired: Boolean = false,
)

/**
 * Envoltura idiomática del motor SRTLA. NO contiene lógica de red: delega TODO en
 * [SrtlaNative] (JNI → C++). Su única responsabilidad propia es el puente que el
 * motor nativo NO puede cruzar solo: atar un socket a un [Network] físico concreto
 * (Wi-Fi o celular) y entregar su fd ya enlazado a C++. Así el reparto de bytes
 * entre las múltiples NIC ocurre en el socket nativo, pero la atadura a la NIC la
 * hace el framework Java, que es el único que sabe.
 */
class SrtlaUplink {

    private data class LinkBinding(val linkId: Int, val socket: java.net.DatagramSocket)

    /** Handle opaco al BondingEngine de C++ (0 = aún sin inicializar). */
    @Volatile private var handle: Long = 0L

    /** Network → (linkId nativo, socket Java que mantiene viva la atadura a la NIC). */
    private val links = java.util.concurrent.ConcurrentHashMap<Network, LinkBinding>()

    @Volatile private var commandHandler: ((HubCommand) -> Unit)? = null

    // Destino por defecto PRE-ICE que heredan los enlaces hasta que el cliente
    // ICE resuelva un endpoint propio por NIC. NO es un endpoint global del motor
    // (el motor ya no tiene uno): es solo el valor que este wrapper pasa a addLink
    // mientras ICE no entra en juego (Fase 2).
    @Volatile private var defaultRemoteHost: String = ""
    @Volatile private var defaultRemotePort: Int = 0

    fun connect(hubHost: String, port: Int, streamId: String) {
        if (handle == 0L) handle = SrtlaNative.initBonding()
        defaultRemoteHost = hubHost
        defaultRemotePort = port
        if (handle != 0L) SrtlaNative.setStreamId(handle, streamId)
    }

    /**
     * Arma el cifrado SRT-AES de la sesión con la passphrase derivada de la PSK del
     * QR. Cifrado de PUNTA A PUNTA: ni el relay TURN ve un solo frame en claro.
     * Debe llamarse tras [connect] (necesita el handle) y ANTES de levantar enlaces.
     * AES-256 por defecto (32 B): es campo, no hay excusa para menos.
     */
    fun setPassphrase(passphrase: String, keyBytes: Int = 32): Boolean {
        if (handle == 0L || passphrase.isEmpty()) return false
        return SrtlaNative.setPassphrase(handle, passphrase, keyBytes)
    }

    fun disconnect() {
        val h = handle
        handle = 0L
        links.values.forEach { runCatching { it.socket.close() } }
        links.clear()
        if (h != 0L) SrtlaNative.destroy(h)
    }

    /**
     * Envía el `hello` con el Tag Táctico por el canal de control. El Hub registra
     * (modo, firma) y ajusta la SourceCard. Reenviar tras un re-pairing es seguro:
     * el Hub reemplaza el registro de la sala.
     */
    fun announce(identity: NodeIdentity) {
        if (handle != 0L) SrtlaNative.sendHello(handle, identity.helloPayload())
    }

    /**
     * Alta de enlace con el destino por DEFECTO (pre-ICE): mismo endpoint para
     * todas las NIC. Es el camino que usa hoy NodeService; cuando el cliente ICE
     * aterrice, llamará a la sobrecarga con destino explícito por enlace.
     */
    fun addLink(network: Network, kind: String) =
        addLink(network, kind, defaultRemoteHost, defaultRemotePort)

    /**
     * Da de alta un enlace CON SU DESTINO PROPIO: crea un DatagramSocket, lo ATA a
     * [network] (la NIC física) y pasa su fd + endpoint al motor nativo. [remoteIp]/
     * [remotePort] los resuelve el cliente ICE — directo (srflx del Master) o relay
     * TURN — y pueden diferir entre enlaces. El socket Java se conserva vivo en
     * [links] porque cerrarlo invalidaría el fd que C++ duplicó.
     */
    fun addLink(network: Network, kind: String, remoteIp: String, remotePort: Int) {
        if (handle == 0L || remoteIp.isEmpty() || remotePort == 0) return
        val socket = java.net.DatagramSocket()
        runCatching { network.bindSocket(socket) }
            .onFailure { socket.close(); return }
        val fd = NetworkSockets.fdOf(socket)
        if (fd < 0) { socket.close(); return }
        val id = SrtlaNative.addLink(handle, fd, kind, remoteIp, remotePort)
        if (id >= 0) links[network] = LinkBinding(id, socket)
        else socket.close()
    }

    /**
     * Alta de enlace para el cliente ICE: recibe un socket YA ATADO (a la NIC en
     * el camino directo, o de loopback en el camino TURN) que es EXACTAMENTE el
     * que punzó el agujero NAT. Crítico: el mapeo NAT lo abrió ESTE socket, así
     * que el media DEBE salir por él — crear uno nuevo (como la otra sobrecarga)
     * estrenaría otro puerto de origen y tiraría el agujero. C++ duplica su fd;
     * nosotros conservamos el socket vivo en [links] para que el fd no se invalide.
     */
    fun addBoundLink(
        network: Network,
        kind: String,
        socket: java.net.DatagramSocket,
        remoteIp: String,
        remotePort: Int,
    ): Boolean {
        if (handle == 0L || remoteIp.isEmpty() || remotePort == 0) return false
        val fd = NetworkSockets.fdOf(socket)
        if (fd < 0) return false
        val id = SrtlaNative.addLink(handle, fd, kind, remoteIp, remotePort)
        return if (id >= 0) { links[network] = LinkBinding(id, socket); true } else false
    }

    fun removeLink(network: Network) {
        val binding = links.remove(network) ?: return
        if (handle != 0L) SrtlaNative.removeLink(handle, binding.linkId)
        runCatching { binding.socket.close() }
    }

    fun updateLinkBandwidth(network: Network, kbps: Int) {
        val binding = links[network] ?: return
        if (handle != 0L) SrtlaNative.updateLinkBandwidth(handle, binding.linkId, kbps)
    }

    /** Caudal seguro agregado (suma de enlaces vivos con margen anti-saturación). */
    fun aggregateSafeBitrate(): Int =
        if (handle != 0L) SrtlaNative.aggregateSafeBitrate(handle) else 0

    fun anyLinkSaturated(): Boolean =
        handle != 0L && SrtlaNative.anyLinkSaturated(handle)

    /** Pérdida agregada (paquetes/seg) que reporta el motor; la pinta el HUD. */
    fun lossPerSec(): Int =
        if (handle != 0L) SrtlaNative.lossPerSec(handle) else 0

    /**
     * Empuja un frame codificado (modo cámara legado). Lo copia UNA vez a un buffer
     * directo porque MediaCodec entrega heap ByteArray; el reparto entre enlaces
     * ocurre en C++. En modo relay este camino no se usa: ahí mandan injectRaw/relay.
     */
    fun sendFrame(chunk: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
        if (handle == 0L) return
        val direct = java.nio.ByteBuffer.allocateDirect(chunk.size)
        direct.put(chunk).flip()
        SrtlaNative.injectRawPacket(handle, direct, 0, chunk.size)
    }

    /** Suscripción a las órdenes entrantes del Hub (parsea el Envelope JSON). */
    fun onHubCommand(handler: (HubCommand) -> Unit) {
        commandHandler = handler
        if (handle == 0L) return
        SrtlaNative.setHubCommandSink(handle, SrtlaNative.HubCommandSink { json ->
            HubCommandCodec.parse(json)?.let { cmd -> commandHandler?.invoke(cmd) }
        })
    }

    // ── Modo Field Relay (Dumb Pipe) ─────────────────────────────────────────
    /**
     * Inyecta bytes YA empaquetados (p. ej. paquetes MPEG-TS de 188 B) crudos en
     * el túnel SRTLA. El bonding NO mira el contenido: solo lo trocea en datagramas
     * y lo reparte por los enlaces. Cero recodificación, cero copia de payload.
     * El `ByteBuffer` debe ser directo (off-heap) para evitar copias JNI.
     */
    fun injectRaw(packetized: java.nio.ByteBuffer) {
        if (handle != 0L) {
            SrtlaNative.injectRawPacket(handle, packetized, packetized.position(), packetized.remaining())
        }
    }

    /**
     * Passthrough puro de datagramas SRT entrantes (SRT-in → SRT-out): reenvía el
     * datagrama tal cual por el bonding sin tocar un solo byte del contenedor.
     */
    fun relayDatagram(datagram: java.nio.ByteBuffer) {
        if (handle != 0L) {
            SrtlaNative.relayDatagram(handle, datagram, datagram.position(), datagram.remaining())
        }
    }

    /** ¿Hay sesión SRTLA establecida con el Hub? La UI lo refleja. */
    fun isConnected(): Boolean = handle != 0L && SrtlaNative.isConnected(handle)
}

/**
 * El ÚNICO punto de la app que toca API no-pública: extraer el fd entero de un
 * DatagramSocket ya atado a un Network. Android no expone un getter público para
 * DatagramSocket, así que descendemos por impl→FileDescriptor. Aislado aquí para
 * que el resto del código permanezca limpio y este seam sea fácil de auditar.
 */
private object NetworkSockets {
    fun fdOf(socket: java.net.DatagramSocket): Int = runCatching {
        val implField = java.net.DatagramSocket::class.java.getDeclaredField("impl").apply { isAccessible = true }
        val impl = implField.get(socket)
        val fdField = java.net.DatagramSocketImpl::class.java.getDeclaredField("fd").apply { isAccessible = true }
        val fileDescriptor = fdField.get(impl) as java.io.FileDescriptor
        val descField = java.io.FileDescriptor::class.java.getDeclaredField("descriptor").apply { isAccessible = true }
        descField.getInt(fileDescriptor)
    }.getOrDefault(-1)
}

/** Traduce el Envelope JSON del Hub (protocol.rs) a un [HubCommand] tipado. */
private object HubCommandCodec {
    fun parse(json: String): HubCommand? = runCatching {
        val env = org.json.JSONObject(json)
        val p = env.optJSONObject("payload") ?: return null
        when (p.optString("op")) {
            "set_bitrate", "degrade" -> HubCommand.SetBitrate(p.optInt("targetKbps") * 1000)
            "set_format" -> HubCommand.SetResolution(p.optInt("width"), p.optInt("height"), p.optInt("fps"))
            else -> null
        }
    }.getOrNull()
}
