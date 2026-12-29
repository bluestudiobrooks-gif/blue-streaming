package com.bluestudio.bluenode

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/**
 * DiscoverymDNS — Zero-Config Automático.
 *
 * Anuncia el Nodo en la red local vía mDNS/DNS-SD (Bonjour) con [NsdManager], de
 * modo que las cámaras profesionales conectadas a la mochila Wi-Fi DESCUBRAN el
 * relay sin teclear IPs. Publicamos dos servicios:
 *   • _rtmp._tcp  en 1935  → para drones/OBS por RTMP
 *   • _srt._udp   en 8890  → para encoders SRT
 *
 * El nombre lleva la sala del Hub en el TXT, así el productor identifica el nodo
 * correcto entre varios en el set.
 */
class DiscoverymDNS(context: Context) {

    companion object {
        private const val TAG = "DiscoverymDNS"
        private const val RTMP_TYPE = "_rtmp._tcp"
        private const val SRT_TYPE = "_srt._udp"
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val listeners = mutableListOf<NsdManager.RegistrationListener>()

    /** Registra ambos servicios. [room] viaja en el TXT para identificar el nodo. */
    fun advertise(serviceName: String, room: String) {
        register(buildInfo("$serviceName-RTMP", RTMP_TYPE, FieldIngestServer.RTMP_PORT, room))
        register(buildInfo("$serviceName-SRT", SRT_TYPE, FieldIngestServer.SRT_PORT, room))
    }

    private fun buildInfo(name: String, type: String, port: Int, room: String) =
        NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
            setPort(port)
            // TXT records: metadatos que la cámara puede leer al descubrir.
            setAttribute("room", room)
            setAttribute("role", "field-relay")
            setAttribute("zeroCopy", "true")
        }

    private fun register(info: NsdServiceInfo) {
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(s: NsdServiceInfo) {
                Log.i(TAG, "Anunciado: ${s.serviceName} (${s.serviceType})")
            }
            override fun onRegistrationFailed(s: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Fallo al anunciar ${s.serviceType}: error $errorCode")
            }
            override fun onServiceUnregistered(s: NsdServiceInfo) {
                Log.i(TAG, "Retirado: ${s.serviceName}")
            }
            override fun onUnregistrationFailed(s: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Fallo al retirar ${s.serviceType}: error $errorCode")
            }
        }
        listeners += listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    /** Silencia el anuncio (al apagar el nodo). Idempotente. */
    fun stop() {
        listeners.forEach { runCatching { nsd.unregisterService(it) } }
        listeners.clear()
    }
}
