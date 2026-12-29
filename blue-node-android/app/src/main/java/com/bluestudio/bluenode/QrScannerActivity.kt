package com.bluestudio.bluenode

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.bluestudio.bluenode.ice.BridgeTicket
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QrScannerActivity — El Lector de Llavero.
 *
 * Puerta de entrada de la app: ANTES de abrir el broadcast o el nodo ciego, abrimos
 * el lente solo para CAZAR el QR que el Hub genera. Extraemos su `srt://…` (o la
 * URL de emparejamiento) y lo devolvemos al llamador vía setResult — MainActivity y
 * CameraModeActivity lo recogen para emparejar y arrancar el uplink.
 *
 * Usa ML Kit (on-device, sin red) sobre un ImageAnalysis de CameraX: cada frame se
 * analiza en un executor propio; al primer código válido cerramos para no re-disparar.
 */
class QrScannerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_HUB_URL = "hub_url"
        private const val TAG = "QrScanner"
    }

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    // Un solo disparo: en cuanto leemos un QR válido, ignoramos el resto de frames.
    private val handled = AtomicBoolean(false)
    // La PreviewView ya enlazada por Compose; arrancamos la cámara cuando el permiso
    // esté concedido (puede llegar después si lo pedimos en caliente).
    @Volatile private var pendingPreview: PreviewView? = null

    // Permiso CAMERA en runtime: sin él la vista saldría negra y ML Kit no vería un
    // solo frame. Si el operador lo concede, arrancamos; si lo niega, cerramos limpio.
    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingPreview?.let(::startCamera)
        else { Log.w(TAG, "Permiso de cámara denegado; no se puede escanear el QR"); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ScannerScreen(onBind = ::bindScanner) }
    }

    /** Compose nos entrega la PreviewView: con permiso arrancamos ya; si no, lo pedimos. */
    private fun bindScanner(previewView: PreviewView) {
        pendingPreview = previewView
        if (hasCameraPermission()) startCamera(previewView)
        else requestCamera.launch(Manifest.permission.CAMERA)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startCamera(previewView: PreviewView) {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(analysisExecutor, QrAnalyzer(::onQrFound)) }

            provider.unbindAll()
            provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
            )
        }, ContextCompat.getMainExecutor(this))
    }

    /** Llega desde el hilo de análisis: validamos, devolvemos y cerramos una vez. */
    private fun onQrFound(raw: String) {
        if (!isHubUrl(raw)) return
        if (!handled.compareAndSet(false, true)) return
        Log.i(TAG, "QR del Hub capturado: $raw")
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_HUB_URL, raw))
        finish()
    }

    /**
     * Aceptamos el endpoint SRT del Hub, una URL de emparejamiento, o el ticket del
     * túnel soberano. Para `bluehub://` exigimos que TRAIGA sala + PSK (lo valida
     * [BridgeTicket.parse]): así un QR corrupto no detona un puente condenado y el
     * operador puede reintentar el escaneo en el acto.
     */
    private fun isHubUrl(s: String): Boolean = when {
        s.startsWith("bluehub://") -> BridgeTicket.parse(s) != null
        s.startsWith("srt://") || s.startsWith("https://") -> true
        else -> false
    }

    override fun onDestroy() {
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}

/** Analizador ML Kit: convierte cada frame en InputImage y extrae QR_CODE. */
private class QrAnalyzer(private val onText: (String) -> Unit) : ImageAnalysis.Analyzer {

    private val scanner = BarcodeScanning.getClient()

    @ExperimentalGetImage
    override fun analyze(proxy: androidx.camera.core.ImageProxy) {
        val media = proxy.image
        if (media == null) { proxy.close(); return }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { codes ->
                codes.firstOrNull { it.valueType == Barcode.TYPE_URL || it.rawValue != null }
                    ?.rawValue
                    ?.let(onText)
            }
            .addOnCompleteListener { proxy.close() } // SIEMPRE liberar el frame
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  UI
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun ScannerScreen(onBind: (PreviewView) -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }.also(onBind)
            },
        )
        // Retícula de puntería: marco vacío que invita a centrar el código.
        Box(
            Modifier
                .size(240.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0x14FFFFFF)),
        )
        Text(
            "Apunta al QR del Hub",
            color = Color.White,
            fontSize = 18.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp),
        )
    }
}
