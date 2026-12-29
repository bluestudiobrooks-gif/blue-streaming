package com.bluestudio.bluenode

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * MainActivity — La Interfaz Táctica / OLED Saver.
 *
 * Dos modos pensados para el campo, no para el escritorio:
 *
 *  • TÁCTICO — texto ENORME y de alto contraste con el endpoint local exacto
 *    (rtmp://192.168.43.1:1935/live). El operador lo lee de un vistazo bajo el
 *    sol y lo teclea en el dron si el descubrimiento mDNS no aplica.
 *
 *  • BLACKOUT — negro puro #000000. El ForegroundService, los sockets NIO y el
 *    bonding SIGUEN vivos; solo se apaga la luz para frenar el thermal throttling
 *    y ahorrar batería. Un toque en cualquier parte vuelve al modo táctico.
 *
 * El QR del Hub se escanea para emparejar (pairing) y arrancar el anuncio mDNS.
 */
class MainActivity : ComponentActivity() {

    // Lanzador del escáner QR (CameraX + MLKit). Devuelve la URL que codifica el QR
    // del Hub; según su esquema detonamos el modo adecuado en el NodeService:
    //   · bluehub://host/ROOM?psk=…  → TÚNEL SOBERANO (ICE/TURN, cifrado E2E).
    //   · srt:// / https://          → emparejamiento directo legado (LAN/Tailscale).
    private val scanHub = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val url = res.data?.getStringExtra(QrScannerActivity.EXTRA_HUB_URL) ?: return@registerForActivityResult
        if (url.startsWith("bluehub://")) detonateBridge(url) else pairDirect(url)
    }

    /** El Detonador: lanza el túnel ICE soberano con el ticket (sala + PSK) del QR. */
    private fun detonateBridge(deepLink: String) {
        startService(Intent(this, NodeService::class.java).apply {
            action = NodeService.ACTION_START_BRIDGE
            putExtra(NodeService.EXTRA_BRIDGE_URL, deepLink)
        })
    }

    /** Camino directo legado: el Hub es alcanzable sin cruzar NAT (LAN/Tailscale). */
    private fun pairDirect(hubUrl: String) {
        startService(Intent(this, NodeService::class.java).apply {
            action = NodeService.ACTION_START
            putExtra("hub_url", hubUrl)
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Estado INERTE: al abrir, la app es SOLO interfaz. El motor C++ y el
        // enrutamiento de red NO despiertan aquí — un dispositivo en campo no abre
        // túneles fantasma al arrancar. El servicio solo cobra vida cuando el
        // operador escanea un QR (ACTION_START_BRIDGE) o detona el camino legado.
        setContent { TacticalRoot(onScan = { launchScanner() }, onBrightness = ::setBrightness) }
    }

    private fun launchScanner() {
        scanHub.launch(Intent(this, QrScannerActivity::class.java))
    }

    /** Ajusta el brillo de la ventana sin matar la pantalla (blackout = casi 0). */
    private fun setBrightness(value: Float) {
        window.attributes = window.attributes.apply { screenBrightness = value }
    }
}

@Composable
private fun TacticalRoot(onScan: () -> Unit, onBrightness: (Float) -> Unit) {
    var blackout by remember { mutableStateOf(false) }
    val endpoints by StateBus.endpoints.collectAsState()
    val bonding by StateBus.bonding.collectAsState(initial = NodeService.BondingState.OFFLINE)
    val bridge by StateBus.bridge.collectAsState()

    // El blackout solo cambia el BRILLO y la capa visual: el servicio sigue intacto.
    onBrightness(if (blackout) 0.01f else 0.6f)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (!blackout) {
            TacticalScreen(
                endpoints = endpoints,
                bonding = bonding,
                bridge = bridge,
                onScan = onScan,
                onBlackout = { blackout = true },
            )
        }
        // Capa de apagado: negro absoluto, toca para volver. Sockets vivos debajo.
        AnimatedVisibility(visible = blackout, enter = fadeIn(), exit = fadeOut()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0xFF000000))
                    .clickable { blackout = false }
            )
        }
    }
}

@Composable
private fun TacticalScreen(
    endpoints: RelayEndpoints,
    bonding: NodeService.BondingState,
    bridge: BridgeStatus,
    onScan: () -> Unit,
    onBlackout: () -> Unit,
) {
    val linkColor = when (bonding) {
        NodeService.BondingState.BONDED -> Color(0xFF22C55E)
        NodeService.BondingState.SINGLE_LINK, NodeService.BondingState.DEGRADED -> Color(0xFFFBBF24)
        NodeService.BondingState.OFFLINE -> Color(0xFF6B7280)
    }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("FIELD RELAY", color = linkColor, fontSize = 22.sp,
            fontWeight = FontWeight.Black, letterSpacing = 4.sp)

        // Indicador del Puente soberano: solo aparece si el túnel ICE está en juego.
        if (bridge.active) BridgeBanner(bridge)

        if (!endpoints.hubPaired) {
            // Sin emparejar: invitamos a escanear el QR del Hub.
            Button(
                onClick = onScan,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("ESCANEAR QR DEL HUB", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
        } else {
            // Emparejado: endpoint local en el TAMAÑO MÁS GRANDE posible.
            Text("CONECTA TU CÁMARA A:", color = Color.White, fontSize = 16.sp,
                letterSpacing = 2.sp)
            BigEndpoint(label = "RTMP", value = endpoints.rtmp, color = Color.White)
            BigEndpoint(label = "SRT", value = endpoints.srt, color = Color(0xFFCBD5E1))
            Text("Sala ${endpoints.room} · descubrimiento mDNS activo",
                color = linkColor, fontSize = 14.sp, textAlign = TextAlign.Center)
        }

        Button(
            onClick = onBlackout,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF111827)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("APAGAR PANTALLA", color = linkColor, fontSize = 20.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 2.sp) }
    }
}

/**
 * Banner del Puente ICE: la señal "cero toques" de que el túnel soberano se está
 * levantando contra el Hub remoto. Color por fase, texto humano del IceManager.
 */
@Composable
private fun BridgeBanner(bridge: BridgeStatus) {
    val (color, title) = when (bridge.phase) {
        BridgeStatus.Phase.ESTABLISHING -> Color(0xFFFBBF24) to "ESTABLECIENDO PUENTE…"
        BridgeStatus.Phase.LIVE -> Color(0xFF22C55E) to "PUENTE ACTIVO · CIFRADO E2E"
        BridgeStatus.Phase.FAILED -> Color(0xFFEF4444) to "PUENTE FALLIDO"
        BridgeStatus.Phase.IDLE -> Color(0xFF6B7280) to ""
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, color = color, fontSize = 16.sp,
            fontWeight = FontWeight.Black, letterSpacing = 2.sp, textAlign = TextAlign.Center)
        if (bridge.room.isNotEmpty()) {
            Text("Sala ${bridge.room}", color = color.copy(alpha = 0.8f),
                fontSize = 13.sp, letterSpacing = 1.sp)
        }
        if (bridge.detail.isNotEmpty()) {
            Text(bridge.detail, color = Color.White.copy(alpha = 0.75f),
                fontSize = 13.sp, textAlign = TextAlign.Center)
        }
    }
}

/** Endpoint a pantalla completa: el texto más grande y legible posible en campo. */
@Composable
private fun BigEndpoint(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = color.copy(alpha = 0.6f), fontSize = 14.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
        Text(
            text = value.ifEmpty { "iniciando…" },
            color = color,
            fontSize = 34.sp,
            fontWeight = FontWeight.Black,
            textAlign = TextAlign.Center,
        )
    }
}
