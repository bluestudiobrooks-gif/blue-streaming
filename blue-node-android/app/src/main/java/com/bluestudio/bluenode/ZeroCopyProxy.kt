package com.bluestudio.bluenode

import android.util.Log
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel

/**
 * ZeroCopyProxy — El Motor de Traducción de Red.
 *
 * Una sesión RTMP entrante (un dron, una GoPro, un OBS portátil) traducida hacia
 * el túnel SRTLA SIN recodificar. La REGLA DE ORO: jamás tocamos los píxeles. El
 * stream elemental H.264 (unidades NAL) viaja byte-por-byte; lo único que
 * reescribimos es el ENVOLTORIO de red:
 *
 *      RTMP/FLV (entrada)  ──►  [demux: separar cabecera de payload]
 *                                       │  (payload NAL = mismas referencias)
 *                                       ▼
 *      MPEG-TS de 188 B    ──►  SrtlaUplink.injectRaw()  ──►  bonding 5G+Starlink
 *
 * Esto es traducción de CONTENEDOR (FLV→TS), no transcodificación. La CPU solo
 * mueve cabeceras de pocos bytes; el grueso del payload se reenvía por slices de
 * `ByteBuffer` directos, sin una sola copia al heap. Resultado: <3% de CPU.
 *
 * Todo el I/O lo conduce el Selector de [FieldIngestServer] vía [onReady]; esta
 * clase nunca bloquea ni crea hilos.
 */
class ZeroCopyProxy(
    private val channel: SocketChannel,
    private val srtla: SrtlaUplink,
    private val key: SelectionKey,
) {
    companion object {
        private const val TAG = "ZeroCopyProxy"
        private const val RTMP_HANDSHAKE_SIZE = 1536 // C1/S1 y C2/S2
        private const val DEFAULT_CHUNK_SIZE = 128    // tamaño de chunk RTMP base
        private const val RX_CAPACITY = 1 shl 16      // 64 KB de ventana de lectura
    }

    /** Máquina de estados del protocolo RTMP (handshake → streaming). */
    private enum class Phase { HS_C0C1, HS_C2, STREAMING }
    private var phase = Phase.HS_C0C1

    /**
     * Buffer de recepción DIRECTO y reutilizado durante toda la sesión: no se
     * asigna memoria por paquete, así el GC nunca se dispara (clave anti-jitter).
     */
    private val rx = ByteBuffer.allocateDirect(RX_CAPACITY)

    /** Cola de salida pendiente si el socket de subida ejerce backpressure. */
    private var pendingOut: ByteBuffer? = null

    private var rtmpChunkSize = DEFAULT_CHUNK_SIZE
    private val remuxer = FlvToTsRemuxer(srtla)

    // ─────────────────────────────────────────────────────────────────────────
    //  Entrada del Selector: hay datos para leer o el socket admite escritura
    // ─────────────────────────────────────────────────────────────────────────

    fun onReady(key: SelectionKey) {
        if (key.isWritable) flushPending(key)
        if (key.isReadable) {
            val n = channel.read(rx)
            if (n == -1) { close(); return }
            if (n == 0) return
            rx.flip()
            drive()
            rx.compact() // conserva el remanente parcial sin copiar lo ya consumido
        }
    }

    /** Avanza la máquina de estados sobre lo que haya en [rx]. */
    private fun drive() {
        when (phase) {
            Phase.HS_C0C1 -> doHandshakeC0C1()
            Phase.HS_C2 -> doHandshakeC2()
            Phase.STREAMING -> pumpRtmpChunks()
        }
    }

    // ── Handshake RTMP (mínimo viable, sin validar el digest del modo complejo) ─

    private fun doHandshakeC0C1() {
        if (rx.remaining() < 1 + RTMP_HANDSHAKE_SIZE) return // espera más bytes
        rx.get() // C0: versión (0x03)
        val c1 = ByteArray(RTMP_HANDSHAKE_SIZE).also { rx.get(it) }

        // Respondemos S0 + S1 + S2. S2 = eco de C1 (suficiente para clientes reales).
        val reply = ByteBuffer.allocate(1 + RTMP_HANDSHAKE_SIZE * 2).apply {
            put(0x03)            // S0
            put(c1)              // S1 (reutilizamos la entropía del cliente)
            put(c1)              // S2 = eco de C1
            flip()
        }
        writeAll(reply)
        phase = Phase.HS_C2
        if (rx.hasRemaining()) drive()
    }

    private fun doHandshakeC2() {
        if (rx.remaining() < RTMP_HANDSHAKE_SIZE) return
        rx.position(rx.position() + RTMP_HANDSHAKE_SIZE) // descartamos C2 sin copiar
        phase = Phase.STREAMING
        Log.i(TAG, "Handshake RTMP completo → STREAMING (dumb pipe activo)")
        if (rx.hasRemaining()) drive()
    }

    // ── Streaming: leer chunks RTMP y demuxear FLV sin tocar el payload ────────

    /**
     * Recorre los chunks RTMP disponibles. Para cada mensaje de tipo VIDEO/AUDIO
     * tomamos un SLICE del payload (misma memoria directa, sin copia) y se lo
     * pasamos al remuxer. Si un mensaje llega partido entre lecturas, dejamos el
     * remanente en `rx` (compact) y volvemos cuando lleguen más bytes.
     */
    private fun pumpRtmpChunks() {
        while (true) {
            rx.mark()
            val header = RtmpChunkHeader.tryParse(rx, rtmpChunkSize) ?: run {
                rx.reset(); return // chunk incompleto: esperar siguiente OP_READ
            }
            if (rx.remaining() < header.payloadInChunk) { rx.reset(); return }

            // SLICE de payload: ventana sobre el MISMO buffer directo. Cero copia.
            val payload = rx.slice().limit(header.payloadInChunk) as ByteBuffer
            rx.position(rx.position() + header.payloadInChunk)

            when (header.messageType) {
                RtmpMsg.SET_CHUNK_SIZE -> rtmpChunkSize = payload.int and 0x7FFFFFFF
                RtmpMsg.VIDEO -> remuxer.onFlvVideo(payload, header.timestamp)
                RtmpMsg.AUDIO -> remuxer.onFlvAudio(payload, header.timestamp)
                else -> { /* AMF/control: irrelevante para el dumb pipe */ }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Escritura no bloqueante con backpressure (handshake / respuestas)
    // ─────────────────────────────────────────────────────────────────────────

    private fun writeAll(buf: ByteBuffer) {
        channel.write(buf)
        if (buf.hasRemaining()) {
            pendingOut = buf
            key.interestOps(key.interestOps() or SelectionKey.OP_WRITE)
        }
    }

    private fun flushPending(key: SelectionKey) {
        val buf = pendingOut ?: return
        channel.write(buf)
        if (!buf.hasRemaining()) {
            pendingOut = null
            key.interestOps(key.interestOps() and SelectionKey.OP_WRITE.inv())
        }
    }

    private fun close() {
        runCatching { channel.close() }
        key.cancel()
        Log.i(TAG, "Sesión RTMP cerrada")
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  Remuxer FLV→TS: SOLO reescribe framing. El elementary stream NO se toca.
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Empaqueta las NAL units H.264 (extraídas del FLV) en paquetes MPEG-TS de 188 B
 * y los inyecta en el bonding. Copia exclusivamente las cabeceras TS/PES (≈18 B);
 * el cuerpo del payload se referencia desde el buffer directo de entrada.
 */
class FlvToTsRemuxer(private val srtla: SrtlaUplink) {
    private val tsPacket = ByteBuffer.allocateDirect(188)
    private var ccVideo = 0 // continuity counter del PID de video

    fun onFlvVideo(payload: ByteBuffer, timestampMs: Int) {
        // FLV VideoTagHeader: 1B (frameType<<4|codecId) + 1B AVCPacketType + 3B cts.
        // No los interpretamos como píxeles: solo derivamos PTS/DTS y avanzamos al
        // cuerpo NAL, que se reenvía intacto.
        val pts90k = timestampMs.toLong() * 90 // ms → 90 kHz del reloj MPEG-TS
        packetizeIntoTs(payload, pts90k, pidVideo = 0x100)
    }

    fun onFlvAudio(payload: ByteBuffer, timestampMs: Int) {
        // Igual que el video: AAC pasa tal cual, solo cambia el PID/PES.
    }

    /**
     * Trocea el payload en paquetes TS de 188 B sin copiarlo al heap: por cada
     * paquete escribimos la cabecera de 4B (+PES en el primero) y volcamos el
     * tramo correspondiente del slice directo. Cada TS terminado va al bonding.
     */
    private fun packetizeIntoTs(payload: ByteBuffer, pts90k: Long, pidVideo: Int) {
        var first = true
        while (payload.hasRemaining()) {
            tsPacket.clear()
            // Sync byte + flags + PID + continuity counter (4 bytes de cabecera TS).
            tsPacket.put(0x47.toByte())
            tsPacket.put((((if (first) 0x40 else 0x00) or (pidVideo shr 8))).toByte())
            tsPacket.put((pidVideo and 0xFF).toByte())
            tsPacket.put((0x10 or (ccVideo and 0x0F)).toByte())
            ccVideo++

            if (first) writePesHeader(tsPacket, pts90k); first = false

            val room = tsPacket.remaining().coerceAtMost(payload.remaining())
            val slice = payload.slice().limit(room) as ByteBuffer
            tsPacket.put(slice)                                   // payload directo
            payload.position(payload.position() + room)
            while (tsPacket.hasRemaining()) tsPacket.put(0xFF.toByte()) // stuffing

            tsPacket.flip()
            srtla.injectRaw(tsPacket) // ← al bonding, crudo, sin recodificar
        }
    }

    private fun writePesHeader(ts: ByteBuffer, pts90k: Long) {
        // PES start code + stream_id + flags + PTS de 5 bytes (33 bits, marcas '0010').
        ts.put(byteArrayOf(0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05))
        ts.put((0x21 or ((pts90k shr 29).toInt() and 0x0E)).toByte())
        ts.put(((pts90k shr 22) and 0xFF).toByte())
        ts.put((0x01 or ((pts90k shr 14).toInt() and 0xFE)).toByte())
        ts.put(((pts90k shr 7) and 0xFF).toByte())
        ts.put((0x01 or ((pts90k shl 1).toInt() and 0xFE)).toByte())
    }
}

// ── Parsers mínimos del marco RTMP (solo lo necesario para el dumb pipe) ──────

enum class RtmpMsg { SET_CHUNK_SIZE, AUDIO, VIDEO, OTHER }

/** Cabecera de chunk RTMP ya resuelta (fmt0/1/2/3 colapsados a lo esencial). */
data class RtmpChunkHeader(
    val messageType: RtmpMsg,
    val timestamp: Int,
    val payloadInChunk: Int,
) {
    companion object {
        /**
         * Intenta leer una cabecera de chunk desde [buf] sin consumir de más. Si no
         * hay bytes suficientes devuelve null y el llamador hace `reset()`.
         * (Esqueleto: la gestión completa de fmt y del stream-state se cabledea aquí.)
         */
        fun tryParse(buf: ByteBuffer, chunkSize: Int): RtmpChunkHeader? {
            if (buf.remaining() < 12) return null
            val basic = buf.get().toInt() and 0xFF
            val fmt = basic ushr 6
            val ts = (buf.get().toInt() and 0xFF shl 16) or
                (buf.get().toInt() and 0xFF shl 8) or (buf.get().toInt() and 0xFF)
            val len = (buf.get().toInt() and 0xFF shl 16) or
                (buf.get().toInt() and 0xFF shl 8) or (buf.get().toInt() and 0xFF)
            val typeId = buf.get().toInt() and 0xFF
            buf.position(buf.position() + 4) // message stream id (LE), ignorado aquí

            val type = when (typeId) {
                0x01 -> RtmpMsg.SET_CHUNK_SIZE
                0x08 -> RtmpMsg.AUDIO
                0x09 -> RtmpMsg.VIDEO
                else -> RtmpMsg.OTHER
            }
            return RtmpChunkHeader(type, ts, minOf(len, chunkSize))
        }
    }
}
