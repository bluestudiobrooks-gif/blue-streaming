package com.bluestudio.bluenode

import java.nio.ByteBuffer

/**
 * SrtlaNative — La Frontera JNI hacia el motor C++ de bonding.
 *
 * Esta clase es la ÚNICA superficie `external`: declara las firmas nativas y nada
 * más. El motor real (sockets, reparto de paquetes por NIC, retransmisión SRT)
 * vive en `cpp/srtla_jni.cpp` sobre la lib C de SRT. [SrtlaUplink] (en Contracts.kt)
 * es el envoltorio idiomático que delega aquí; así el resto de la app nunca toca
 * punteros ni `long handle`.
 *
 * ── Por qué el fd lo entrega Kotlin y no lo abre C++ ──────────────────────────
 * En Android, "usar el 5G Y el Wi-Fi a la vez" exige enlazar cada socket a un
 * [android.net.Network] físico concreto (`Network.bindSocket`). Esa atadura solo
 * la sabe hacer el framework Java. Por eso el flujo es:
 *
 *   1. NodeService obtiene un `Network` por transporte (requestNetwork).
 *   2. Crea un DatagramSocket, lo ata con `network.bindSocket(socket)`.
 *   3. Extrae su descriptor de fichero (fd) y se lo PASA a [addLink].
 *   4. C++ recibe un fd ya clavado a esa NIC: solo hace `sendto()` por él.
 *
 * Así C++ explota las múltiples interfaces sin reimplementar la pila de red de
 * Android: cada `linkId` es una salida física independiente.
 *
 * Todos los buffers de datos DEBEN ser `ByteBuffer.allocateDirect` (off-heap):
 * el lado nativo lee el puntero con `GetDirectBufferAddress`, cero copia JNI.
 */
object SrtlaNative {

    init {
        // libsrtla_node.so — empaquetada por CMake (ver cpp/CMakeLists.txt).
        System.loadLibrary("srtla_node")
    }

    /** El Hub manda órdenes por el canal de control; native las entrega aquí. */
    fun interface HubCommandSink {
        /** `json` es el Envelope crudo (mismo formato que protocol.rs). */
        fun onCommand(json: String)
    }

    // ── Ciclo de vida del agregado ───────────────────────────────────────────

    /**
     * Crea el contexto de bonding y devuelve un handle opaco (puntero al
     * `BondingEngine` en C++). 0 = fallo de asignación.
     */
    external fun initBonding(): Long

    /**
     * Fija SOLO la identidad de stream SRT (p.ej. "publish:room_xxx"). Ya NO lleva
     * host/puerto: el destino dejó de ser global y ahora viaja por-enlace en
     * [addLink], porque en redes mixtas una NIC puede ir directa (P2P) y otra por
     * relay TURN. El `streamId` sí es propiedad de la sesión, no del camino.
     */
    external fun setStreamId(handle: Long, streamId: String): Boolean

    /**
     * Arma la encriptación SRT-AES de la sesión con la passphrase derivada de la
     * PSK del QR (`SRTO_PASSPHRASE` + `SRTO_PBKEYLEN`). El cifrado es de PUNTA A
     * PUNTA: las claves de medios nunca salen de los dos extremos legítimos, así
     * que ni nuestro propio relay TURN (que solo reenvía datagramas opacos) puede
     * descifrar un solo frame de video. DEBE invocarse ANTES de levantar enlaces.
     *
     * [keyLen] es la longitud de clave AES en bytes: 16 (AES-128), 24 (AES-192)
     * o 32 (AES-256). Devuelve false si la passphrase viola el rango SRT (10–79).
     */
    external fun setPassphrase(handle: Long, passphrase: String, keyLen: Int): Boolean

    /** Suelta el contexto, cierra todos los enlaces y libera la sesión SRT. */
    external fun destroy(handle: Long)

    // ── Gestión de enlaces (un fd ya atado a una NIC por enlace) ──────────────

    /**
     * Da de alta un enlace físico CON SU DESTINO PROPIO. [boundFd] es un descriptor
     * YA enlazado a un `Network` concreto por Kotlin (Wi-Fi o celular). [kind] es
     * WIFI/CELLULAR/… (informativo, para políticas de reparto). [remoteIp]/[remotePort]
     * son el endpoint que ESTE enlace debe alcanzar — lo resuelve el cliente ICE:
     * la dirección reflexiva del Master si hubo hole punching directo, o la
     * *allocation* TURN si la NIC quedó tras NAT simétrico. Devuelve el `linkId`, o -1.
     *
     * native DUPLICA el fd (`dup`) y construye el sockaddr del destino: a partir de
     * aquí cada datagrama sale por `sendto(fd, …, remote)`. Dos enlaces pueden
     * apuntar a destinos distintos (uno directo, otro relevado) sin conflicto.
     */
    external fun addLink(
        handle: Long,
        boundFd: Int,
        kind: String,
        remoteIp: String,
        remotePort: Int,
    ): Int

    /** Retira un enlace caído. El reparto deja de elegirlo de inmediato. */
    external fun removeLink(handle: Long, linkId: Int)

    /**
     * Realimenta la estimación de ancho de banda de subida del enlace (kbps),
     * tomada de `onCapabilitiesChanged`. Ajusta el peso del enlace en el reparto.
     */
    external fun updateLinkBandwidth(handle: Long, linkId: Int, kbps: Int)

    // ── Plano de datos (off-heap, cero copia) ─────────────────────────────────

    /**
     * Inyecta bytes YA empaquetados (MPEG-TS de 188 B desde ZeroCopyProxy). El
     * motor los TROCEA en datagramas SRT y los REPARTE entre los enlaces vivos
     * según peso/saturación; el keyframe se puede duplicar para blindarlo.
     *
     * [buf] debe ser directo. [offset]/[len] acotan la región válida sin reposicionar.
     * Devuelve bytes aceptados (puede ser < len si hay contrapresión).
     */
    external fun injectRawPacket(handle: Long, buf: ByteBuffer, offset: Int, len: Int): Int

    /**
     * Passthrough puro SRT-in → SRT-out: reenvía el datagrama tal cual por el
     * bonding, sin tocar el contenedor. Mismo contrato de buffer directo.
     */
    external fun relayDatagram(handle: Long, buf: ByteBuffer, offset: Int, len: Int): Int

    // ── Telemetría que alimenta el rate-control (lado Kotlin) ─────────────────

    /** Caudal seguro agregado (suma ponderada de enlaces vivos, con margen). */
    external fun aggregateSafeBitrate(handle: Long): Int

    /** ¿Algún enlace al borde de saturación? → estado DEGRADED en la UI. */
    external fun anyLinkSaturated(handle: Long): Boolean

    /** Paquetes/seg perdidos agregados (retransmisiones SRT). Alimenta el HUD. */
    external fun lossPerSec(handle: Long): Int

    /** ¿Hay sesión SRTLA establecida con el Hub? */
    external fun isConnected(handle: Long): Boolean

    // ── Canal de control (Hub → nodo) ─────────────────────────────────────────

    /**
     * Registra el sumidero de órdenes del Hub. native invoca [sink] desde su hilo
     * de red (hace AttachCurrentThread internamente). Pasar `null` lo desconecta.
     */
    external fun setHubCommandSink(handle: Long, sink: HubCommandSink?)

    /**
     * Envía el `hello` con el Tag Táctico (JSON de NodeIdentity.helloPayload) por
     * el canal de control. El Hub registra modo + firma de hardware.
     */
    external fun sendHello(handle: Long, helloJson: String): Boolean
}
