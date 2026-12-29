package com.bluestudio.bluenode

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors

/**
 * FieldIngestServer — El Listener Universal.
 *
 * Convierte el celular en un Servidor de Ingesta de campo: escucha en 0.0.0.0
 * (todas las interfaces: hotspot, mochila Wi-Fi, USB tethering) en
 *   • 1935/TCP  → RTMP (drones DJI, OBS portátil)
 *   • 8890/UDP  → SRT  (cámaras/encoders SRT)
 *
 * Todo el I/O es NO BLOQUEANTE sobre un único Selector NIO, manejado por UN solo
 * hilo. Así N cámaras se atienden sin N hilos: la CPU se mantiene plana y el
 * teléfono no entra en thermal throttling. Cada conexión RTMP se delega a un
 * [ZeroCopyProxy]; el SRT entrante se reenvía como passthrough puro.
 */
class FieldIngestServer(
    private val srtla: SrtlaUplink,
    private val onEndpointsReady: (rtmp: String, srt: String) -> Unit,
) {
    companion object {
        private const val TAG = "FieldIngestServer"
        const val RTMP_PORT = 1935
        const val SRT_PORT = 8890
        /** Buffer de recepción UDP: holgado para ráfagas SRT (MTU ~1316 útil). */
        private const val UDP_RCV = 2048
    }

    // Un hilo dedicado: el selector es de un solo dueño. Lo envolvemos como
    // dispatcher de coroutines para integrarlo al ciclo de vida estructurado.
    private val selectorThread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "field-ingest-selector").apply { priority = Thread.MAX_PRIORITY }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(selectorThread)
    private var loopJob: Job? = null

    private lateinit var selector: Selector
    private lateinit var rtmpServer: ServerSocketChannel
    private lateinit var srtChannel: DatagramChannel

    /** Buffer directo reutilizable para datagramas SRT (off-heap, sin GC). */
    private val udpBuffer = ByteBuffer.allocateDirect(UDP_RCV)

    fun start() {
        selector = Selector.open()

        // ── TCP / RTMP ──
        rtmpServer = ServerSocketChannel.open().apply {
            configureBlocking(false)
            socket().reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", RTMP_PORT), /* backlog */ 16)
            register(selector, SelectionKey.OP_ACCEPT)
        }

        // ── UDP / SRT ──
        srtChannel = DatagramChannel.open().apply {
            configureBlocking(false)
            socket().reuseAddress = true
            socket().receiveBufferSize = 1 shl 20 // 1 MB: absorbe ráfagas SRT
            bind(InetSocketAddress("0.0.0.0", SRT_PORT))
            register(selector, SelectionKey.OP_READ)
        }

        val ip = primaryLocalIp()
        onEndpointsReady("rtmp://$ip:$RTMP_PORT/live", "srt://$ip:$SRT_PORT")
        Log.i(TAG, "Listener universal arriba en $ip · RTMP:$RTMP_PORT UDP:$SRT_PORT")

        loopJob = scope.launch { selectLoop() }
    }

    fun stop() {
        loopJob?.cancel()
        scope.cancel()
        runCatching { rtmpServer.close() }
        runCatching { srtChannel.close() }
        runCatching { selector.close() }
        selectorThread.close()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  El corazón: un solo lazo de selección para TODAS las cámaras
    // ─────────────────────────────────────────────────────────────────────────

    private suspend fun selectLoop() {
        while (scope.isActive) {
            // Bloqueo eficiente del SO hasta que algún canal tenga trabajo: el
            // hilo duerme (0% CPU) en lugar de hacer busy-poll.
            if (selector.select(500) == 0) continue

            val it = selector.selectedKeys().iterator()
            while (it.hasNext()) {
                val key = it.next()
                it.remove()
                if (!key.isValid) continue
                try {
                    when {
                        key.isAcceptable -> acceptRtmp()
                        key.isReadable && key.channel() === srtChannel -> pumpSrt()
                        key.isReadable || key.isWritable -> // sesiones RTMP
                            (key.attachment() as? ZeroCopyProxy)?.onReady(key)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Canal con fallo, cerrando sesión", e)
                    runCatching { key.channel().close() }
                    key.cancel()
                }
            }
        }
    }

    /** Nueva cámara RTMP: registramos su socket y le asignamos un proxy zero-copy. */
    private fun acceptRtmp() {
        var client: SocketChannel? = rtmpServer.accept()
        while (client != null) {
            client.configureBlocking(false)
            client.socket().tcpNoDelay = true // latencia mínima: sin Nagle
            val key = client.register(selector, SelectionKey.OP_READ)
            key.attach(ZeroCopyProxy(client, srtla, key))
            Log.i(TAG, "Cámara RTMP conectada: ${client.remoteAddress}")
            client = rtmpServer.accept() // drena el backlog de golpe
        }
    }

    /**
     * SRT entrante → passthrough PURO. Recibimos el datagrama en un buffer directo
     * y lo reenviamos crudo por el bonding. No parseamos el contenedor SRT: cero
     * copia de payload, cero CPU de remux.
     */
    private fun pumpSrt() {
        while (true) {
            udpBuffer.clear()
            val from = srtChannel.receive(udpBuffer) ?: break
            udpBuffer.flip()
            srtla.relayDatagram(udpBuffer) // reenvío inmediato, byte por byte
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Descubrir la IP local que las cámaras deben teclear/escanear
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Devuelve la IPv4 de la interfaz que usan los clientes locales. Prioriza el
     * AP del hotspot (192.168.43.x / 192.168.x.1) y cae a cualquier IPv4 de sitio.
     */
    fun primaryLocalIp(): String {
        val candidates = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<InetAddress>()
            .filter { !it.isLoopbackAddress && it.address.size == 4 } // solo IPv4

        return candidates.firstOrNull { it.hostAddress?.startsWith("192.168.") == true }
            ?.hostAddress
            ?: candidates.firstOrNull()?.hostAddress
            ?: "0.0.0.0"
    }
}
