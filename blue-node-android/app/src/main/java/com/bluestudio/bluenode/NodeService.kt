package com.bluestudio.bluenode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bluestudio.bluenode.ice.BridgeTicket
import com.bluestudio.bluenode.ice.IceNodeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * NodeService — El Motor Inmortal y el Bonding.
 *
 * Un Foreground Service que NO debe morir en campo: sobrevive al Doze Mode, a la
 * app en segundo plano y a la pantalla apagada (OLED saver). Mantiene vivo el
 * uplink hacia el Hub mediante SRTLA (SRT Link Aggregation): manda los mismos
 * paquetes por Wi-Fi Y celular a la vez. Si una red cae, NO hay brinco — la otra
 * ya estaba transmitiendo. Esa redundancia es la base física de la "transición
 * fluida" que exige la Directiva Suprema.
 */
class NodeService : Service() {

    companion object {
        private const val TAG = "NodeService"
        private const val CHANNEL_ID = "blue_node_uplink"
        private const val NOTIF_ID = 0x4E4F4445 // "NODE"
        private const val RATE_CONTROL_HZ = 10L  // lazo de bitrate: 10 ticks/s

        const val ACTION_START = "com.bluestudio.bluenode.START"
        const val ACTION_START_CAMERA = "com.bluestudio.bluenode.START_CAMERA"
        /** Arranque por túnel ICE soberano: el QR del Hub trae sala + PSK. */
        const val ACTION_START_BRIDGE = "com.bluestudio.bluenode.START_BRIDGE"
        const val ACTION_STOP = "com.bluestudio.bluenode.STOP"
        const val ACTION_PANIC = "com.bluestudio.bluenode.PANIC"

        /** Deep link `bluehub://…` que entrega QrScannerActivity (EXTRA_HUB_URL). */
        const val EXTRA_BRIDGE_URL = "bridge_url"

        /** Formato de arranque del Reportero; el Hub puede degradarlo en vivo. */
        private const val CAM_W = 1920
        private const val CAM_H = 1080
        private const val CAM_FPS = 60
        private const val CAM_START_BPS = 6_000_000
    }

    /** Estado del agregado de enlaces que la UI (Edge Lighting) observa. */
    enum class BondingState { OFFLINE, SINGLE_LINK, BONDED, DEGRADED }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var connectivity: ConnectivityManager

    private lateinit var codec: StreamCodecEngine
    private val srtla = SrtlaUplink() // wrapper JNI sobre la lib nativa SRTLA

    // Modo Field Relay (arquitectura dumb-pipe): el teléfono enruta cámaras
    // externas hacia el bonding sin recodificar. El [codec] queda solo para el
    // modo legado de cámara propia del dispositivo.
    private lateinit var fieldRelay: FieldIngestServer
    private lateinit var mdns: DiscoverymDNS
    @Volatile private var room: String = "room_a1b2c3d4"

    /** Redes vivas por tipo. SRTLA enlaza un socket a cada Network físico. */
    private val activeLinks = ConcurrentHashMap<Network, LinkKind>()

    /**
     * Director del túnel ICE. Si es != null estamos en MODO PUENTE: las altas/bajas
     * de red se delegan a él (negocia ICE y entrega el fd al bonding) en vez de
     * atar el socket directo legado. null = modo directo-SRT clásico (LAN/Tailscale).
     */
    @Volatile private var iceManager: IceNodeManager? = null

    enum class LinkKind { WIFI, CELLULAR, ETHERNET, OTHER }

    @Volatile var bondingState: BondingState = BondingState.OFFLINE
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        // PARTIAL_WAKE_LOCK: la CPU sigue codificando aunque la pantalla esté en
        // negro puro. El estrangulamiento térmico se mitiga por UI, no apagando el motor.
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlueNode::Uplink").apply {
            setReferenceCounted(false)
        }
        codec = StreamCodecEngine(onEncodedFrame = ::onEncodedFrame)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_PANIC -> { reportPanicAndStop(); return START_NOT_STICKY }
            ACTION_START_CAMERA -> startCameraUplink()
            ACTION_START_BRIDGE -> startBridgeUplink(intent.getStringExtra(EXTRA_BRIDGE_URL))
            ACTION_START -> startUplink()
            else -> {
                // Arranque SIN acción explícita (típicamente el redelivery del SO con
                // intent nulo tras un kill). NO levantamos ningún túnel: sin ticket no
                // hay sesión que resucitar y un auto-arranque sería una conexión
                // fantasma. Quedamos inertes y dejamos que el SO no nos reentregue.
                Log.i(TAG, "onStartCommand sin acción: estado inerte (sin auto-arranque)")
                return START_NOT_STICKY
            }
        }
        // START_STICKY: si el SO nos mata por presión de memoria, que nos resucite
        // para reintentar — pero solo cuando hubo un arranque EXPLÍCITO con su acción.
        return START_STICKY
    }

    private fun startUplink() {
        startForeground(NOTIF_ID, buildNotification(BondingState.OFFLINE))
        if (!wakeLock.isHeld) wakeLock.acquire()

        // El handle nativo debe existir ANTES de registrar transportes: los
        // callbacks de red (onAvailable → srtla.addLink) llegan asíncronos y se
        // perderían si el motor aún no está inicializado.
        srtla.connect(hubHost = "100.92.14.3", port = 8890, streamId = "publish:$room")
        registerAllTransports()

        // Tag Táctico: este nodo es un Field Relay. La firma concreta del hardware
        // (dji_drone / obsbot / …) se afina cuando una cámara externa se identifica
        // en el ingest; hasta entonces el Hub lo pinta como puente genérico.
        srtla.announce(NodeIdentity(NodeMode.RELAY, deviceSignature = "field_relay"))

        // ── Field Relay Server: el teléfono es un puente, no un encoder ──
        // Levanta los listeners NIO (1935/TCP, 8890/UDP) y publica los endpoints
        // locales a la UI. Cada cámara externa entra por ZeroCopyProxy.
        fieldRelay = FieldIngestServer(srtla) { rtmp, srt ->
            StateBus.publishEndpoints(RelayEndpoints(rtmp, srt, room, hubPaired = srtla.isConnected()))
        }.also { it.start() }

        // Anuncio mDNS para que las cámaras descubran el nodo sin teclear IPs.
        mdns = DiscoverymDNS(this).also { it.advertise(serviceName = "BlueNode", room = room) }

        startControlChannel() // órdenes del Hub (haptics, re-pairing)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Modo Reportero (El humano sostiene el teléfono y graba): la lente propia
    //  alimenta el encoder. El HUD de CameraModeActivity observa la telemetría.
    // ─────────────────────────────────────────────────────────────────────────

    private fun startCameraUplink() {
        startForeground(NOTIF_ID, buildNotification(BondingState.OFFLINE))
        if (!wakeLock.isHeld) wakeLock.acquire()

        srtla.connect(hubHost = "100.92.14.3", port = 8890, streamId = "publish:$room")
        registerAllTransports()
        // Tag Táctico: aquí SÍ somos cámara propia, controlable formato y bitrate.
        srtla.announce(NodeIdentity(NodeMode.CAMERA, deviceSignature = "internal_lens"))

        // Arranca el encoder y entrega su Surface a la cámara (Camera2/CameraX).
        val encoderSurface = codec.start(CAM_W, CAM_H, CAM_FPS, CAM_START_BPS)
        bindCameraToSurface(encoderSurface)
        codec.onSurfaceRebound = { surface -> bindCameraToSurface(surface) }

        startRateControlLoop()  // rampa de bitrate + publicación de telemetría
        startControlChannel()   // degradaciones del Hub → háptica + re-formato
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Modo Puente (túnel ICE soberano): el Nodo cruza NAT/CGNAT contra el Hub
    //  remoto sin abrir puertos. El QR trae la sala y la PSK; cada NIC negocia su
    //  ruta (directa o TURN) y entrega su fd al bonding.
    // ─────────────────────────────────────────────────────────────────────────

    private fun startBridgeUplink(deepLink: String?) {
        startForeground(NOTIF_ID, buildNotification(BondingState.OFFLINE))
        if (!wakeLock.isHeld) wakeLock.acquire()

        val ticket = deepLink?.let { BridgeTicket.parse(it) }
        if (ticket == null) {
            Log.e(TAG, "Ticket de puente inválido: $deepLink — abortando")
            shutdown(); return
        }
        room = ticket.room

        // Cero toques: el operador acaba de escanear el QR. Avisamos a la UI que el
        // Puente arranca ANTES de cualquier I/O de red, para que el indicador salte ya.
        StateBus.publishBridge(BridgeStatus(BridgeStatus.Phase.ESTABLISHING, room, "leyendo ticket del Hub"))

        // Sesión SRT SIN destino global: el endpoint de cada enlace lo resuelve el
        // cliente ICE (directo o relay TURN) y entra por addBoundLink. Pasamos host
        // vacío para que la sobrecarga legada de addLink quede inerte.
        srtla.connect(hubHost = "", port = 0, streamId = "publish:$room")

        // Cripto de punta a punta: la PSK del QR arma el AES-256 de SRT ANTES de
        // levantar enlaces. El relay TURN moverá datagramas que no puede descifrar.
        if (!srtla.setPassphrase(ticket.srtPassphrase())) {
            Log.w(TAG, "SRT-AES no se armó (passphrase fuera de rango); abortando puente")
            StateBus.publishBridge(BridgeStatus(BridgeStatus.Phase.FAILED, room, "llave de cifrado inválida"))
            shutdown(); return
        }
        srtla.announce(NodeIdentity(NodeMode.RELAY, deviceSignature = "field_relay"))

        // El director ICE: mantiene el control WSS y negocia por interfaz. Cada
        // cambio de estado se refleja en el indicador del operador (cero toques).
        iceManager = IceNodeManager(ticket, srtla, connectivity, serviceScope) { st ->
            Log.i(TAG, "ICE: $st")
            val phase = if (srtla.isConnected()) BridgeStatus.Phase.LIVE else BridgeStatus.Phase.ESTABLISHING
            StateBus.publishBridge(BridgeStatus(phase, room, st))
        }.also { it.start() }

        // Pedimos Wi-Fi + Celular; los callbacks delegan en iceManager (modo puente).
        registerAllTransports()

        // Field Relay + descubrimiento local idénticos al modo directo: el plano
        // de datos local (cámaras → bonding) no cambia; solo cambió el transporte.
        fieldRelay = FieldIngestServer(srtla) { rtmp, srt ->
            StateBus.publishEndpoints(RelayEndpoints(rtmp, srt, room, hubPaired = srtla.isConnected()))
        }.also { it.start() }
        mdns = DiscoverymDNS(this).also { it.advertise(serviceName = "BlueNode", room = room) }

        startControlChannel()
    }

    private fun reportPanicAndStop() {
        // El operador pulsó PÁNICO: acuse táctil y corte inmediato del stream. El
        // Hub detecta la caída de la fuente y libera la sala.
        StateBus.publishHaptic(TacticalHardware.HapticPattern.PANIC_ACK)
        Log.w(TAG, "PÁNICO del operador: cortando uplink y reportando falla")
        shutdown()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Bonding: un socket SRTLA por cada transporte físico disponible
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Pedimos a la vez Wi-Fi y celular. Android normalmente enruta todo por una
     * sola red "por defecto"; con `requestNetwork` por transporte forzamos a
     * mantener AMBAS activas y obtenemos su `Network` para enlazar sockets.
     */
    private fun registerAllTransports() {
        requestTransport(NetworkCapabilities.TRANSPORT_WIFI, LinkKind.WIFI)
        requestTransport(NetworkCapabilities.TRANSPORT_CELLULAR, LinkKind.CELLULAR)
    }

    private fun requestTransport(transport: Int, kind: LinkKind) {
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        connectivity.requestNetwork(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeLinks[network] = kind
                val ice = iceManager
                if (ice != null) {
                    // Modo puente: el transport ICE negocia la ruta y, al confirmar,
                    // llama él mismo a srtla.addBoundLink con el fd que punzó el NAT.
                    ice.onNetworkAvailable(network, kind.name)
                } else {
                    // Modo directo legado: atamos el socket a la NIC y al endpoint global.
                    srtla.addLink(network, kind.name)
                }
                recomputeBonding()
                Log.i(TAG, "Enlace ARRIBA: $kind ($network) — links=${activeLinks.size}")
            }

            override fun onLost(network: Network) {
                activeLinks.remove(network)
                val ice = iceManager
                if (ice != null) ice.onNetworkLost(network) else srtla.removeLink(network)
                recomputeBonding()
                // Clave: NO cortamos el stream. El otro enlace ya carga el flujo.
                Log.w(TAG, "Enlace CAÍDO: $kind — el bonding absorbe sin brinco")
            }

            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                // Estimación de ancho de banda por enlace → realimenta el rate-control.
                srtla.updateLinkBandwidth(n, caps.linkUpstreamBandwidthKbps)
            }
        })
    }

    private fun recomputeBonding() {
        val n = activeLinks.size
        bondingState = when {
            n == 0 -> BondingState.OFFLINE
            n == 1 -> BondingState.SINGLE_LINK
            srtla.anyLinkSaturated() -> BondingState.DEGRADED
            else -> BondingState.BONDED
        }
        notify(bondingState)
        StateBus.publish(bondingState) // la UI (Edge Lighting) y la háptica reaccionan

        // En modo puente, que el bonding tenga enlaces vivos Y la sesión SRT esté
        // arriba = el túnel soberano quedó LIVE. La UI corona el indicador del puente.
        if (iceManager != null && bondingState != BondingState.OFFLINE && srtla.isConnected()) {
            StateBus.publishBridge(BridgeStatus(BridgeStatus.Phase.LIVE, room, "túnel activo · video cifrado"))
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Lazo de control de bitrate (la rampa que evita brincos)
    // ─────────────────────────────────────────────────────────────────────────

    private fun startRateControlLoop() = serviceScope.launch {
        val periodMs = 1000L / RATE_CONTROL_HZ
        while (isActive) {
            // Caudal total disponible = suma de los enlaces vivos, con margen.
            val safeBitrate = srtla.aggregateSafeBitrate()
            codec.requestBitrate(safeBitrate)
            codec.tickRateControl() // mueve el bitrate efectivo en pasos suaves
            publishCameraTelemetry()
            delay(periodMs)
        }
    }

    /** Empuja al HUD el estado real de codificación (bitrate/loss/formato). */
    private fun publishCameraTelemetry() {
        val (w, h, fps) = codec.activeFormat()
        StateBus.publishTelemetry(
            CameraTelemetry(
                bitrateKbps = codec.activeBitrateKbps(),
                lossPerSec = srtla.lossPerSec(),
                width = w, height = h, fps = fps,
            )
        )
    }

    /** Canal de control bidireccional con el Hub (WS háptico / órdenes). */
    private fun startControlChannel() = serviceScope.launch {
        srtla.onHubCommand { cmd ->
            when (cmd) {
                is HubCommand.SetBitrate -> codec.requestBitrate(cmd.bps)
                is HubCommand.SetResolution -> {
                    codec.requestResolution(cmd.width, cmd.height, cmd.fps)
                    // El director remoto degradó la calidad: el camarógrafo lo SIENTE
                    // sin apartar los ojos de la toma (háptica de alerta).
                    StateBus.publishHaptic(TacticalHardware.HapticPattern.ALERT)
                }
                is HubCommand.Haptic -> StateBus.publishHaptic(cmd.pattern)
            }
        }
    }

    private fun onEncodedFrame(
        chunk: ByteArray, info: android.media.MediaCodec.BufferInfo, isKeyframe: Boolean,
    ) {
        // El bonding decide por cuál(es) enlace(s) sale cada paquete; el keyframe
        // se duplica por ambas redes para garantizar su llegada (anti-artefacto).
        srtla.sendFrame(chunk, info.presentationTimeUs, isKeyframe)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Notificación persistente (requisito del Foreground Service)
    // ─────────────────────────────────────────────────────────────────────────

    private fun buildNotification(state: BondingState): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "Uplink del Nodo",
                NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            mgr.createNotificationChannel(ch)
        }
        val text = when (state) {
            BondingState.BONDED -> "Bonding activo · Wi-Fi + Celular"
            BondingState.SINGLE_LINK -> "Un solo enlace · sin redundancia"
            BondingState.DEGRADED -> "Enlace saturado · degradando con suavidad"
            BondingState.OFFLINE -> "Buscando enlaces…"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Blue Node — En la trinchera")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notify(state: BondingState) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(state))
    }

    private fun shutdown() {
        iceManager?.stop()
        iceManager = null
        StateBus.publishBridge(BridgeStatus()) // el indicador del puente vuelve a IDLE
        serviceScope.cancel()
        if (::mdns.isInitialized) mdns.stop()
        if (::fieldRelay.isInitialized) fieldRelay.stop()
        runCatching { codec.stop() }
        srtla.disconnect()
        if (wakeLock.isHeld) wakeLock.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (::wakeLock.isInitialized && wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    // El compositor de cámara real (CameraX/Camera2 → SurfaceTexture) se cablea aquí.
    private fun bindCameraToSurface(surface: android.view.Surface) {
        Log.d(TAG, "Cámara vinculada a la Surface del encoder")
    }
}
