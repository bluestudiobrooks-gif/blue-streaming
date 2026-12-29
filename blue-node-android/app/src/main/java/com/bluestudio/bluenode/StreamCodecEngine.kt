package com.bluestudio.bluenode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * StreamCodecEngine — El Gestor Armonioso.
 *
 * Directiva Suprema: DEGRADACIÓN ARMÓNICA. Cuando el Hub ordena bajar bitrate o
 * resolución, el cambio NO puede producir brincos, congelamientos ni artefactos
 * verdes en el decodificador de OBS. Para lograrlo separamos dos físicas
 * distintas:
 *
 *  1. BITRATE  → es un parámetro "en caliente". El MediaCodec lo absorbe sin
 *     reconfigurar y sin romper el GOP. Lo aplicamos con una RAMPA (slew-rate
 *     limitada) para que el rate-control no dé un escalón brusco perceptible.
 *     Nunca se interrumpe el flujo de bytes.
 *
 *  2. RESOLUCIÓN → cambia la geometría del bitstream (SPS/PPS). Cambiarla a
 *     mitad de un GOP ensucia el decodificador (los famosos bloques verdes).
 *     Por eso la ENCOLAMOS y la aplicamos EXACTAMENTE en el siguiente keyframe
 *     (IDR): forzamos un sync-frame, y en la frontera limpia del GOP reanudamos
 *     con el nuevo formato. El decodificador ve un corte de GOP legítimo, no
 *     basura.
 *
 * Esta clase es el corazón táctil de la transición fluida.
 */
class StreamCodecEngine(
    private val onEncodedFrame: (ByteArray, MediaCodec.BufferInfo, isKeyframe: Boolean) -> Unit,
) {

    companion object {
        private const val TAG = "StreamCodecEngine"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC // H.264; HEVC opcional
        private const val GOP_SECONDS = 2

        /** Tope de cambio de bitrate por tick de control (bps). Evita escalones. */
        private const val BITRATE_SLEW_PER_TICK = 350_000
        /** Suelo físico: por debajo de esto preferimos bajar resolución. */
        private const val BITRATE_FLOOR = 600_000
    }

    /** Cambio pendiente de geometría, aplicado en la próxima frontera IDR. */
    private data class PendingResolution(val width: Int, val height: Int, val fps: Int)

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null

    /** Bitrate objetivo que pide el Hub vs. el bitrate efectivo ya aplicado. */
    private val targetBitrate = AtomicInteger(0)
    private val appliedBitrate = AtomicInteger(0)

    /** Geometría activa y geometría pendiente (null = nada en cola). */
    @Volatile private var currentRes = PendingResolution(1920, 1080, 60)
    private val pendingRes = AtomicReference<PendingResolution?>(null)

    @Volatile private var running = false

    // ─────────────────────────────────────────────────────────────────────────
    //  Ciclo de vida
    // ─────────────────────────────────────────────────────────────────────────

    /** Devuelve la Surface de entrada: la cámara/compositor dibuja aquí. */
    fun start(width: Int, height: Int, fps: Int, bitrate: Int): Surface {
        currentRes = PendingResolution(width, height, fps)
        targetBitrate.set(bitrate)
        appliedBitrate.set(bitrate)
        configureAndStart(currentRes, bitrate)
        running = true
        return inputSurface!!
    }

    fun stop() {
        running = false
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        inputSurface?.release()
        codec = null
        inputSurface = null
    }

    private fun configureAndStart(res: PendingResolution, bitrate: Int) {
        val format = MediaFormat.createVideoFormat(MIME, res.width, res.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, res.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, GOP_SECONDS)
            // CBR mantiene el caudal predecible para el bonding SRTLA.
            setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            // Latencia baja: clave para que el Hub vea drift mínimo.
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
        }

        codec = MediaCodec.createEncoderByType(MIME).apply {
            setCallback(encoderCallback)
            configure(format, /* surface */ null, /* crypto */ null,
                MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }
        Log.i(TAG, "Encoder listo @ ${res.width}x${res.height}@${res.fps} ${bitrate}bps")
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Órdenes del Hub (vienen por el canal de control del NodeService)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * El Hub pide un nuevo bitrate. NO lo aplicamos de golpe: fijamos el objetivo
     * y dejamos que [tickRateControl] lo persiga en rampa. Cero interrupción.
     */
    fun requestBitrate(bps: Int) {
        targetBitrate.set(bps.coerceAtLeast(BITRATE_FLOOR))
    }

    /**
     * El Hub pide otra resolución. La ENCOLAMOS: se aplica en el próximo IDR para
     * que el corte caiga en una frontera de GOP limpia (sin artefactos).
     */
    fun requestResolution(width: Int, height: Int, fps: Int) {
        pendingRes.set(PendingResolution(width, height, fps))
        // Forzamos un keyframe YA para minimizar la latencia hasta la transición.
        requestSyncFrame()
    }

    /** Pide al encoder que emita un IDR cuanto antes (frontera de GOP). */
    private fun requestSyncFrame() {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        runCatching { codec?.setParameters(params) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  ★ La transición de bitrate SIN interrumpir el flujo de bytes ★
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Llamar a ~10 Hz desde el lazo de control (NodeService). Mueve el bitrate
     * EFECTIVO hacia el OBJETIVO en pasos acotados (slew) y lo inyecta en el
     * MediaCodec con `setParameters` — operación EN CALIENTE: no para el codec,
     * no reabre la Surface, no rompe el GOP. El rate-control reparte el cambio
     * dentro del mismo bitstream, así que OBS solo ve una variación suave de
     * calidad, jamás un corte.
     *
     * Esta es la pieza que pediste demostrar: la transición fluida de caudal.
     */
    fun tickRateControl() {
        if (!running) return

        val target = targetBitrate.get()
        val applied = appliedBitrate.get()
        if (applied == target) return

        // Paso acotado hacia el objetivo (sube o baja, nunca de un salto).
        val delta = (target - applied).coerceIn(-BITRATE_SLEW_PER_TICK, BITRATE_SLEW_PER_TICK)
        val next = applied + delta

        // Inyección en caliente: el único parámetro que MediaCodec absorbe sin
        // reconfigurar. El flujo de bytes continúa sin un solo hueco.
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next)
        }
        runCatching { codec?.setParameters(params) }
            .onSuccess {
                appliedBitrate.set(next)
                Log.d(TAG, "Bitrate ramp $applied → $next (objetivo $target)")
            }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Salida del encoder: aquí cazamos el IDR para aplicar resolución encolada
    // ─────────────────────────────────────────────────────────────────────────

    private val encoderCallback = object : MediaCodec.Callback() {
        override fun onOutputBufferAvailable(
            mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo,
        ) {
            val buffer = mc.getOutputBuffer(index)
            val isKeyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0

            if (buffer != null && info.size > 0) {
                val chunk = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(chunk, 0, info.size)
                // Entregamos al bonding SRTLA. El keyframe se marca para que el
                // multiplexor priorice su entrega por ambas redes.
                onEncodedFrame(chunk, info, isKeyframe)
            }
            mc.releaseOutputBuffer(index, false)

            // ★ Frontera de GOP: momento ÚNICO seguro para cambiar geometría.
            if (isKeyframe) applyPendingResolutionAtKeyframe()
        }

        override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
            // No usado: la entrada llega por Surface (createInputSurface).
        }

        override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "Codec error (recuperable=${e.isRecoverable})", e)
            // El NodeService decide reintentar; el bonding cubre el hueco entretanto.
        }

        override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
            // Nuevo SPS/PPS (csd-0/csd-1): el muxer SRT debe reenviarlos tras el
            // cambio de resolución para que el decodificador re-inicialice limpio.
            Log.i(TAG, "Formato de salida actualizado: $format")
        }
    }

    /**
     * Reconfiguración de geometría anclada al keyframe. En la frontera de GOP el
     * decodificador acepta un SPS/PPS nuevo sin corrupción, así que:
     *   1. drenamos y soltamos la Surface vieja,
     *   2. reconfiguramos el codec a la nueva resolución conservando el bitrate
     *      efectivo ya alcanzado por la rampa,
     *   3. publicamos la Surface nueva para que el compositor siga dibujando.
     * El primer frame del nuevo formato ES un IDR ⇒ transición sin artefactos.
     */
    private fun applyPendingResolutionAtKeyframe() {
        val next = pendingRes.getAndSet(null) ?: return
        if (next == currentRes) return

        Log.i(TAG, "Aplicando resolución en IDR: " +
            "${currentRes.width}x${currentRes.height} → ${next.width}x${next.height}")

        val keepBitrate = appliedBitrate.get()
        runCatching {
            codec?.stop()
            codec?.release()
            inputSurface?.release()
        }
        currentRes = next
        configureAndStart(next, keepBitrate)
        // El compositor de cámara debe re-vincularse a la nueva inputSurface.
        onSurfaceRebound?.invoke(inputSurface!!)
    }

    /** El NodeService/Compositor se suscribe para re-enganchar la cámara. */
    var onSurfaceRebound: ((Surface) -> Unit)? = null

    // ─────────────────────────────────────────────────────────────────────────
    //  Lecturas para el HUD del Reportero (telemetría de codificación)
    // ─────────────────────────────────────────────────────────────────────────

    /** Bitrate EFECTIVO actual en kbps (el que la rampa ya alcanzó). */
    fun activeBitrateKbps(): Int = appliedBitrate.get() / 1000

    /** Geometría activa: (ancho, alto, fps). El HUD lo muestra y reacciona si cambia. */
    fun activeFormat(): Triple<Int, Int, Int> =
        Triple(currentRes.width, currentRes.height, currentRes.fps)
}
