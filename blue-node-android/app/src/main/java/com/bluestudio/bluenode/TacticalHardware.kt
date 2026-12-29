package com.bluestudio.bluenode

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.support.v4.media.session.MediaSessionCompat
import android.util.Log
import android.view.KeyEvent

/**
 * TacticalHardware — Háptica y Botones Ciegos.
 *
 * En la trinchera el operador no ve la pantalla, así que el control es TÁCTIL en
 * ambos sentidos:
 *
 *  • ENTRADA — capturamos los botones físicos de volumen aun con la pantalla en
 *    negro. Vía MediaSessionCompat interceptamos los MEDIA/VOLUME key events que
 *    el SO entrega incluso en background. Definimos un "acorde ciego": Vol+ y
 *    Vol- mantenidos 800 ms a la vez = comando de pánico/confirmación, imposible
 *    de pulsar por accidente.
 *
 *  • SALIDA — traducimos las respuestas del Hub en patrones de vibración con el
 *    API moderno (VibratorManager + VibrationEffect): un "latido" para "todo
 *    bien", un doble toque para "confirmado", un patrón áspero para "alerta".
 */
class TacticalHardware(private val context: Context) {

    companion object {
        private const val TAG = "TacticalHardware"
        private const val CHORD_HOLD_MS = 800L
    }

    /** Patrones tácticos que el Hub puede solicitar (o que generamos local). */
    enum class HapticPattern { HEARTBEAT, CONFIRM, ALERT, PANIC_ACK }

    private var mediaSession: MediaSessionCompat? = null
    private val vibrator: Vibrator by lazy { resolveVibrator() }

    /** Marcas de tiempo de pulsación sostenida por keycode (para el acorde). */
    private var volUpDownSince = 0L
    private var volDownDownSince = 0L

    /** Callback hacia el NodeService cuando se dispara un comando ciego. */
    var onBlindCommand: ((BlindCommand) -> Unit)? = null

    enum class BlindCommand { PANIC_TOGGLE_STREAM, CYCLE_QUALITY }

    // ─────────────────────────────────────────────────────────────────────────
    //  Entrada: MediaSession capta los botones aun con pantalla apagada
    // ─────────────────────────────────────────────────────────────────────────

    fun attach() {
        mediaSession = MediaSessionCompat(context, "BlueNodeTactical").apply {
            setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS)
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(intent: android.content.Intent): Boolean {
                    val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                        ?: return false
                    return handleKey(event)
                }
            })
            isActive = true // imprescindible para recibir botones en background
        }
        Log.i(TAG, "MediaSession táctica activa — botones ciegos armados")
    }

    fun detach() {
        mediaSession?.release()
        mediaSession = null
    }

    /**
     * Detección del acorde ciego: Vol+ y Vol- sostenidos simultáneamente ≥800ms.
     * Registramos el instante de cada DOWN; en cada repetición comprobamos si AMBOS
     * llevan pulsados el tiempo mínimo. Al soltar, reseteamos.
     */
    private fun handleKey(event: KeyEvent): Boolean {
        val now = SystemClock.elapsedRealtime()
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> when (event.action) {
                KeyEvent.ACTION_DOWN -> if (volUpDownSince == 0L) volUpDownSince = now
                KeyEvent.ACTION_UP -> volUpDownSince = 0L
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> when (event.action) {
                KeyEvent.ACTION_DOWN -> if (volDownDownSince == 0L) volDownDownSince = now
                KeyEvent.ACTION_UP -> volDownDownSince = 0L
            }
            else -> return false
        }

        // ¿Ambos pulsados y el acorde ya cumplió el hold?
        if (volUpDownSince != 0L && volDownDownSince != 0L) {
            val heldFor = now - maxOf(volUpDownSince, volDownDownSince)
            if (heldFor >= CHORD_HOLD_MS) {
                fireChord()
                volUpDownSince = 0L; volDownDownSince = 0L // un disparo por acorde
            }
        }
        return true // consumimos el evento: nada de cambiar el volumen real
    }

    private fun fireChord() {
        Log.i(TAG, "★ Acorde ciego detectado → PANIC_TOGGLE_STREAM")
        play(HapticPattern.PANIC_ACK)            // confirmación táctil inmediata
        onBlindCommand?.invoke(BlindCommand.PANIC_TOGGLE_STREAM)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Salida: traducir respuestas del Hub a vibración (API moderno)
    // ─────────────────────────────────────────────────────────────────────────

    fun play(pattern: HapticPattern) {
        val effect = when (pattern) {
            // Latido suave: dos golpes cortos espaciados, como un corazón.
            HapticPattern.HEARTBEAT -> VibrationEffect.createWaveform(
                longArrayOf(0, 40, 120, 40), intArrayOf(0, 110, 0, 110), -1)
            // Confirmación: un toque limpio y firme.
            HapticPattern.CONFIRM -> VibrationEffect.createOneShot(60, 200)
            // Alerta: ráfaga áspera y repetida hasta acuse.
            HapticPattern.ALERT -> VibrationEffect.createWaveform(
                longArrayOf(0, 80, 60, 80, 60, 80), intArrayOf(0, 255, 0, 255, 0, 255), -1)
            // Acuse de pánico: golpe largo e inconfundible.
            HapticPattern.PANIC_ACK -> VibrationEffect.createOneShot(220, 255)
        }
        vibrateModern(effect)
    }

    /** El NodeService canaliza aquí las órdenes hápticas del Hub. */
    fun onHubHaptic(pattern: HapticPattern) = play(pattern)

    private fun vibrateModern(effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (vibrator as? Vibrator)?.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect)
        }
    }

    private fun resolveVibrator(): Vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            mgr.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
}
