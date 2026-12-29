package com.bluestudio.bluenode

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/**
 * CameraModeActivity — El Reportero.
 *
 * A diferencia del MainActivity (router pasivo que se vuelve negro), aquí un HUMANO
 * sostiene el teléfono y encuadra. La pantalla es un visor de broadcast: la vista
 * óptica a pantalla completa con un HUD profesional encima (semáforo, bitrate,
 * loss, formato) y un disparador de PÁNICO. El encoder y el bonding viven en el
 * NodeService; esta Activity solo VE la lente y PINTA la telemetría del StateBus.
 *
 * La háptica es la clave táctica: si el Hub degrada la resolución, el TacticalHardware
 * vibra. El camarógrafo SIENTE que el director bajó la calidad sin mirar la pantalla.
 */
class CameraModeActivity : ComponentActivity() {

    private lateinit var hardware: TacticalHardware

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Inmersivo y siempre encendido: grabar no debe apagar la pantalla.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Háptica + botones ciegos: el operador puede gobernar a tientas.
        hardware = TacticalHardware(this).apply {
            attach()
            onBlindCommand = { cmd ->
                if (cmd == TacticalHardware.BlindCommand.PANIC_TOGGLE_STREAM) sendPanic()
            }
        }

        // Arranca el motor en modo cámara (lente propia → encoder controlable).
        startService(Intent(this, NodeService::class.java).apply {
            action = NodeService.ACTION_START_CAMERA
        })

        setContent { ReporterRoot(onPanic = ::sendPanic) }

        // La vibración del HUD vive en la Activity: traduce los patrones del
        // StateBus (incluida la ALERT de degradación remota) en háptica real.
        observeHaptics()
    }

    private fun observeHaptics() {
        // Traduce los patrones del StateBus (incluida la ALERT de degradación
        // remota del Hub) en vibración real, solo mientras la Activity está viva.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                StateBus.haptics.collect { pattern -> hardware.play(pattern) }
            }
        }
    }

    private fun sendPanic() {
        startService(Intent(this, NodeService::class.java).apply {
            action = NodeService.ACTION_PANIC
        })
        Log.w("CameraMode", "PÁNICO enviado al NodeService")
    }

    override fun onDestroy() {
        hardware.detach()
        super.onDestroy()
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  UI Compose
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun ReporterRoot(onPanic: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        CameraPreviewLayer(Modifier.fillMaxSize())
        BroadcastHud(onPanic = onPanic)
    }
}

/** Vista óptica: incrusta el PreviewView de CameraX y le ata el Preview use case. */
@Composable
private fun CameraPreviewLayer(modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            }
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                provider.unbindAll()
                // La Activity ES el LifecycleOwner: el visor sigue su ciclo de vida.
                provider.bindToLifecycle(
                    ctx as androidx.lifecycle.LifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                )
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
    )
}

/** El Head-Up Display: telemetría profesional minimalista sobre la toma. */
@Composable
private fun BroadcastHud(onPanic: () -> Unit) {
    val bonding by StateBus.bonding.collectAsState()
    val tlm by StateBus.telemetry.collectAsState()

    Column(Modifier.fillMaxSize().padding(20.dp)) {
        // ── Franja superior: semáforo + red + formato ──
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            StatusLight(bonding)
            Column(horizontalAlignment = Alignment.End) {
                val mbps = String.format("%.1f Mbps", tlm.bitrateKbps / 1000.0)
                HudChip(mbps, label = "BITRATE")
                Spacer(Modifier.size(6.dp))
                HudChip("${tlm.lossPerSec} /s", label = "LOSS", danger = tlm.lossPerSec > 0)
            }
        }

        Spacer(Modifier.weight(1f))

        // ── Franja inferior: formato activo + disparador de pánico ──
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HudChip(tlm.formatLabel, label = "FORMATO")
            PanicButton(onPanic)
        }
    }
}

/** Punto del semáforo: verde sólido = Al Aire; ámbar parpadeante = Inestable. */
@Composable
private fun StatusLight(state: NodeService.BondingState) {
    val (color, blink, label) = when (state) {
        NodeService.BondingState.BONDED -> Triple(Color(0xFF22C55E), false, "AL AIRE")
        NodeService.BondingState.SINGLE_LINK -> Triple(Color(0xFFFBBF24), true, "UN ENLACE")
        NodeService.BondingState.DEGRADED -> Triple(Color(0xFFFB923C), true, "INESTABLE")
        NodeService.BondingState.OFFLINE -> Triple(Color(0xFF6B7280), false, "SIN SEÑAL")
    }

    val transition = rememberInfiniteTransition(label = "statusBlink")
    val pulse by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )
    val dotAlpha = if (blink) pulse else 1f
    val dotColor by animateColorAsState(color, label = "dotColor")

    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(14.dp)
                .alpha(dotAlpha)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(8.dp))
        Text(label, color = Color.White, fontSize = 13.sp,
            fontWeight = FontWeight.Black, letterSpacing = 2.sp)
    }
}

/** Pastilla de telemetría con etiqueta pequeña + valor monoespaciado grande. */
@Composable
private fun HudChip(value: String, label: String, danger: Boolean = false) {
    Column(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xCC0B0F19))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Text(label, color = Color(0xFF94A3B8), fontSize = 9.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Text(
            value,
            color = if (danger) Color(0xFFF87171) else Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
        )
    }
}

/** Disparador de PÁNICO: corte/reporte de falla. Grande y rojo, imposible de fallar. */
@Composable
private fun PanicButton(onPanic: () -> Unit) {
    Box(
        Modifier
            .size(76.dp)
            .clip(CircleShape)
            .background(Color(0xFFDC2626))
            .pointerInput(Unit) { detectTapHold(onPanic) },
        contentAlignment = Alignment.Center,
    ) {
        Text("PÁNICO", color = Color.White, fontSize = 12.sp,
            fontWeight = FontWeight.Black, letterSpacing = 1.sp)
    }
}

/** Tap simple dispara pánico; encapsulado para mantener limpio el composable. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.detectTapHold(
    onTrigger: () -> Unit,
) {
    androidx.compose.foundation.gestures.detectTapGestures(onTap = { onTrigger() })
}
