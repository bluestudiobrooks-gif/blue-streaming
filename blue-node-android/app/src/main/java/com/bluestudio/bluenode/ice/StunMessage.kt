package com.bluestudio.bluenode.ice

import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * STUN/TURN mínimo (RFC 5389 + RFC 5766), JUSTO lo que el Nodo necesita:
 *   · BINDING  → srflx (descubrir nuestra IP pública) y el cruce de punch P2P.
 *   · ALLOCATE / REFRESH / CREATE-PERMISSION / CHANNEL-BIND → levantar el relevo
 *     TURN soberano cuando el 5G/CGNAT bloquea el camino directo.
 *
 * A diferencia del Hub (que solo hace BINDING contra su propio par), el Nodo SÍ
 * habla el control TURN completo, con MESSAGE-INTEGRITY (HMAC-SHA1) y el baile de
 * 401 (REALM/NONCE). Por eso este códec es más rico que el `stun.rs` del Hub.
 *
 * Implementado a mano (sin lib WebRTC) para mantener el binario pequeño y el
 * control total del cable. Validación byte-exacta contra el coturn real es parte
 * del endurecimiento on-device.
 */
object Stun {

    const val MAGIC_COOKIE = 0x2112A442.toInt()
    private val rng = SecureRandom()

    // ── Métodos (12 bits) ──
    const val METHOD_BINDING = 0x001
    const val METHOD_ALLOCATE = 0x003
    const val METHOD_REFRESH = 0x004
    const val METHOD_SEND = 0x006
    const val METHOD_DATA = 0x007
    const val METHOD_CREATE_PERMISSION = 0x008
    const val METHOD_CHANNEL_BIND = 0x009

    // ── Clases (2 bits) ──
    const val CLASS_REQUEST = 0x00
    const val CLASS_INDICATION = 0x01
    const val CLASS_SUCCESS = 0x02
    const val CLASS_ERROR = 0x03

    // ── Atributos ──
    const val ATTR_MAPPED_ADDRESS = 0x0001
    const val ATTR_USERNAME = 0x0006
    const val ATTR_MESSAGE_INTEGRITY = 0x0008
    const val ATTR_ERROR_CODE = 0x0009
    const val ATTR_CHANNEL_NUMBER = 0x000C
    const val ATTR_LIFETIME = 0x000D
    const val ATTR_XOR_PEER_ADDRESS = 0x0012
    const val ATTR_DATA = 0x0013
    const val ATTR_REALM = 0x0014
    const val ATTR_NONCE = 0x0015
    const val ATTR_XOR_RELAYED_ADDRESS = 0x0016
    const val ATTR_REQUESTED_TRANSPORT = 0x0019
    const val ATTR_XOR_MAPPED_ADDRESS = 0x0020
    const val ATTR_FINGERPRINT = 0x8028

    private const val HEADER_LEN = 20

    /** Compone el tipo de 16 bits intercalando método y clase (RFC 5389 §6). */
    fun messageType(method: Int, cls: Int): Int =
        ((method and 0x0F80) shl 2) or
            ((method and 0x0070) shl 1) or
            (method and 0x000F) or
            ((cls and 0x2) shl 7) or
            ((cls and 0x1) shl 4)

    fun newTransactionId(): ByteArray = ByteArray(12).also { rng.nextBytes(it) }

    /** ¿Parece STUN? (2 bits altos a 0 y magic cookie). Demux STUN-vs-media/relay. */
    fun looksLikeStun(b: ByteArray, len: Int): Boolean =
        len >= HEADER_LEN &&
            (b[0].toInt() and 0xC0) == 0 &&
            b[4] == 0x21.toByte() && b[5] == 0x12.toByte() &&
            b[6] == 0xA4.toByte() && b[7] == 0x42.toByte()

    /** ¿Es ChannelData de TURN? (canal en rango 0x4000..0x7FFF). */
    fun looksLikeChannelData(b: ByteArray, len: Int): Boolean =
        len >= 4 && (b[0].toInt() and 0xC0) == 0x40

    // ── Construcción de mensajes ─────────────────────────────────────────────

    /**
     * Constructor incremental de un mensaje STUN/TURN. Acumula atributos y al
     * `build()` resuelve la longitud; [addMessageIntegrity] y [addFingerprint]
     * deben ir los ÚLTIMOS y en ese orden (lo exige el RFC).
     */
    class Builder(method: Int, cls: Int, val txn: ByteArray = newTransactionId()) {
        private val type = messageType(method, cls)
        private val attrs = ArrayList<ByteArray>()

        fun addRaw(attrType: Int, value: ByteArray): Builder {
            val padded = pad4(value)
            val tlv = ByteArray(4 + padded.size)
            writeU16(tlv, 0, attrType)
            writeU16(tlv, 2, value.size) // longitud SIN padding (el padding no cuenta)
            System.arraycopy(padded, 0, tlv, 4, padded.size)
            attrs.add(tlv)
            return this
        }

        fun addString(attrType: Int, s: String) = addRaw(attrType, s.toByteArray(Charsets.UTF_8))

        fun addU32(attrType: Int, v: Int): Builder {
            val b = ByteArray(4); writeU32(b, 0, v); return addRaw(attrType, b)
        }

        /** REQUESTED-TRANSPORT = UDP (17) en el byte alto; resto reservado. */
        fun addRequestedTransportUdp(): Builder =
            addRaw(ATTR_REQUESTED_TRANSPORT, byteArrayOf(17, 0, 0, 0))

        fun addChannelNumber(channel: Int): Builder {
            val b = ByteArray(4); writeU16(b, 0, channel); return addRaw(ATTR_CHANNEL_NUMBER, b)
        }

        fun addXorPeerAddress(addr: InetSocketAddress): Builder =
            addRaw(ATTR_XOR_PEER_ADDRESS, encodeXorAddress(addr, txn))

        /**
         * MESSAGE-INTEGRITY: HMAC-SHA1 sobre el mensaje YA serializado hasta este
         * punto, con el campo Length ajustado para INCLUIR este atributo (+24).
         * La clave es la de credenciales de largo plazo: MD5(user:realm:pass).
         */
        fun addMessageIntegrity(key: ByteArray): Builder {
            val partial = serialize(extraLenForIntegrity = 24)
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            val digest = mac.doFinal(partial)
            return addRaw(ATTR_MESSAGE_INTEGRITY, digest)
        }

        /**
         * FINGERPRINT: CRC-32 del mensaje (Length ajustado +8) XOR 0x5354554E.
         * Va SIEMPRE el último atributo.
         */
        fun addFingerprint(): Builder {
            val partial = serialize(extraLenForIntegrity = 8)
            val crc = CRC32().apply { update(partial) }.value.toInt() xor 0x5354554E
            val b = ByteArray(4); writeU32(b, 0, crc); return addRaw(ATTR_FINGERPRINT, b)
        }

        fun build(): ByteArray = serialize(extraLenForIntegrity = 0)

        /** Serializa header + atributos. `extraLen` simula un atributo aún no añadido. */
        private fun serialize(extraLenForIntegrity: Int): ByteArray {
            val bodyLen = attrs.sumOf { it.size }
            val out = ByteArray(HEADER_LEN + bodyLen)
            writeU16(out, 0, type)
            writeU16(out, 2, bodyLen + extraLenForIntegrity)
            writeU32(out, 4, MAGIC_COOKIE)
            System.arraycopy(txn, 0, out, 8, 12)
            var off = HEADER_LEN
            for (a in attrs) { System.arraycopy(a, 0, out, off, a.size); off += a.size }
            return out
        }
    }

    // ── Parseo de respuestas ─────────────────────────────────────────────────

    /** Vista parseada de un mensaje STUN/TURN entrante. */
    class Parsed(
        val type: Int,
        val method: Int,
        val cls: Int,
        val txn: ByteArray,
        val attrs: Map<Int, ByteArray>,
    ) {
        fun xorMapped(): InetSocketAddress? = attrs[ATTR_XOR_MAPPED_ADDRESS]?.let { decodeXorAddress(it, txn) }
        fun xorRelayed(): InetSocketAddress? = attrs[ATTR_XOR_RELAYED_ADDRESS]?.let { decodeXorAddress(it, txn) }
        fun realm(): String? = attrs[ATTR_REALM]?.toString(Charsets.UTF_8)
        fun nonce(): ByteArray? = attrs[ATTR_NONCE]
        fun lifetime(): Int? = attrs[ATTR_LIFETIME]?.let { if (it.size >= 4) readU32(it, 0) else null }
        fun errorCode(): Int? = attrs[ATTR_ERROR_CODE]?.let {
            if (it.size >= 4) (it[2].toInt() and 0x07) * 100 + (it[3].toInt() and 0xFF) else null
        }
        fun data(): ByteArray? = attrs[ATTR_DATA]
        fun xorPeer(): InetSocketAddress? = attrs[ATTR_XOR_PEER_ADDRESS]?.let { decodeXorAddress(it, txn) }
    }

    fun parse(b: ByteArray, len: Int): Parsed? {
        if (len < HEADER_LEN) return null
        val type = readU16(b, 0)
        val method = (type and 0x000F) or ((type and 0x00E0) shr 1) or ((type and 0x3E00) shr 2)
        val cls = ((type and 0x0010) shr 4) or ((type and 0x0100) shr 7)
        val msgLen = readU16(b, 2)
        if (HEADER_LEN + msgLen > len) return null
        val txn = b.copyOfRange(8, 20)
        val attrs = HashMap<Int, ByteArray>()
        var i = HEADER_LEN
        val end = HEADER_LEN + msgLen
        while (i + 4 <= end) {
            val at = readU16(b, i)
            val al = readU16(b, i + 2)
            val vs = i + 4
            val ve = vs + al
            if (ve > end) break
            attrs[at] = b.copyOfRange(vs, ve)
            i = ve + ((4 - (al % 4)) % 4) // atributos alineados a 4 bytes
        }
        return Parsed(type, method, cls, txn, attrs)
    }

    // ── ChannelData (plano de datos TURN) ────────────────────────────────────

    /** Empaqueta `data` como ChannelData del canal `channel` (cabecera de 4 B). */
    fun channelData(channel: Int, data: ByteArray, off: Int, len: Int): ByteArray {
        val out = ByteArray(4 + len)
        writeU16(out, 0, channel)
        writeU16(out, 2, len)
        System.arraycopy(data, off, out, 4, len)
        return out
    }

    // ── Clave de integridad de largo plazo ───────────────────────────────────

    /** key = MD5(username ":" realm ":" password) — credenciales de largo plazo. */
    fun longTermKey(username: String, realm: String, password: String): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        return md.digest("$username:$realm:$password".toByteArray(Charsets.UTF_8))
    }

    // ── XOR-*-ADDRESS encode/decode (v4 XOR cookie; v6 XOR cookie+txn) ───────

    fun encodeXorAddress(addr: InetSocketAddress, txn: ByteArray): ByteArray {
        val ipBytes = addr.address.address
        val xport = addr.port xor (MAGIC_COOKIE ushr 16 and 0xFFFF)
        val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
        return if (ipBytes.size == 4) {
            val v = ByteArray(8)
            v[1] = 0x01 // IPv4
            writeU16(v, 2, xport)
            for (k in 0 until 4) v[4 + k] = (ipBytes[k].toInt() xor cookie[k].toInt()).toByte()
            v
        } else {
            val key = ByteArray(16)
            System.arraycopy(cookie, 0, key, 0, 4)
            System.arraycopy(txn, 0, key, 4, 12)
            val v = ByteArray(20)
            v[1] = 0x02 // IPv6
            writeU16(v, 2, xport)
            for (k in 0 until 16) v[4 + k] = (ipBytes[k].toInt() xor key[k].toInt()).toByte()
            v
        }
    }

    fun decodeXorAddress(v: ByteArray, txn: ByteArray): InetSocketAddress? {
        if (v.size < 4) return null
        val family = v[1].toInt()
        val port = readU16(v, 2) xor (MAGIC_COOKIE ushr 16 and 0xFFFF)
        val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
        return when (family) {
            0x01 -> {
                if (v.size < 8) return null
                val ip = ByteArray(4)
                for (k in 0 until 4) ip[k] = (v[4 + k].toInt() xor cookie[k].toInt()).toByte()
                InetSocketAddress(InetAddress.getByAddress(ip), port)
            }
            0x02 -> {
                if (v.size < 20) return null
                val key = ByteArray(16)
                System.arraycopy(cookie, 0, key, 0, 4)
                System.arraycopy(txn, 0, key, 4, 12)
                val ip = ByteArray(16)
                for (k in 0 until 16) ip[k] = (v[4 + k].toInt() xor key[k].toInt()).toByte()
                InetSocketAddress(InetAddress.getByAddress(ip), port)
            }
            else -> null
        }
    }

    // ── Helpers de bytes ─────────────────────────────────────────────────────

    private fun pad4(v: ByteArray): ByteArray {
        val rem = v.size % 4
        if (rem == 0) return v
        return v.copyOf(v.size + (4 - rem))
    }

    fun writeU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 8).toByte(); b[off + 1] = v.toByte()
    }

    fun writeU32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte(); b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte(); b[off + 3] = v.toByte()
    }

    fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    fun readU32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)
}
