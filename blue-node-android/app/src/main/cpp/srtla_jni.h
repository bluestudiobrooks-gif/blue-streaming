// srtla_jni.h — Cabeceras del motor nativo de bonding SRTLA (Blue Node).
//
// Dos capas claramente separadas:
//   • BondingEngine: lógica pura C++ (sin JNI) — sockets por NIC, reparto de
//     paquetes, sesión SRT. Testeable en host sin Android.
//   • Exports JNI: el puente delgado que SrtlaNative.kt invoca; solo traduce
//     tipos (jlong↔puntero, jobject↔buffer directo) y delega en BondingEngine.
//
// Filosofía: NADA de recodificación. El motor mueve datagramas; el reparto entre
// 5G y Wi-Fi es lo único "inteligente" que ocurre aquí.

#ifndef BLUENODE_SRTLA_JNI_H
#define BLUENODE_SRTLA_JNI_H

#include <jni.h>
#include <netinet/in.h>  // sockaddr_storage: destino por-enlace
#include <sys/socket.h>  // socklen_t
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace bluenode {

enum class LinkKind { kWifi, kCellular, kEthernet, kOther };

// Un enlace físico = un fd ya atado a un Network de Android por Kotlin, MÁS su
// destino remoto propio. El motor DUPLICA el fd (dup) para no compartir ciclo de
// vida con el socket Java. El destino es por-enlace: una NIC puede ir directa
// (P2P) y otra por relay TURN; cada `sendto` usa el sockaddr de su enlace.
struct Link {
    int link_id = -1;
    int fd = -1;                       // fd duplicado, gobernado por C++
    LinkKind kind = LinkKind::kOther;

    // Destino resuelto por ICE para ESTE enlace (srflx directo o allocation TURN).
    sockaddr_storage remote_addr{};    // IPv4 o IPv6
    socklen_t remote_len = 0;
    std::string remote_desc;           // "ip:port" solo para logs

    std::atomic<uint32_t> up_kbps{0};  // estimación de subida (updateLinkBandwidth)
    std::atomic<uint64_t> bytes_inflight{0};
    std::atomic<bool> alive{true};

    // ── Salud para el failover sub-segundo (modo SRT bonded) ─────────────────
    // Última vez (ms monotónicos) que ESTE enlace devolvió tráfico del Hub. Si una
    // NIC celular muere, deja de llegar ACK/NAK por ella: el enlace "envejece" y el
    // reparto lo deja caer en milisegundos hacia el Wi-Fi, sin congelar un frame.
    std::atomic<int64_t> last_rx_ms{0};
    // Marca de error de envío reciente (ENETUNREACH/EAGAIN): degrada al instante.
    std::atomic<bool> send_failed{false};

    // Saturado si el inflight supera el producto bandwidth·ventana de seguridad.
    bool saturated() const;
};

// Sumidero de órdenes del Hub: referencia GLOBAL al HubCommandSink de Kotlin.
// El motor llama a onCommand(json) desde su hilo de red (AttachCurrentThread).
struct CommandSink {
    JavaVM* vm = nullptr;
    jobject global_ref = nullptr;      // NewGlobalRef del HubCommandSink
    jmethodID on_command = nullptr;    // void onCommand(String)

    ~CommandSink();  // libera el global_ref atándose al hilo si hace falta
    void emit(const std::string& json) const;
};

// ── El corazón: agrega enlaces y reparte el flujo entre ellos ────────────────
class BondingEngine {
public:
    BondingEngine();
    ~BondingEngine();

    // Fija SOLO la identidad de stream SRT ("publish:room_xxx"). El destino dejó
    // de ser global: ahora viaja por-enlace en AddLink.
    bool SetStreamId(const std::string& stream_id);

    // Arma el cifrado SRT-AES de la sesión con la passphrase derivada de la PSK del
    // QR. Valida las reglas de SRT (passphrase 10–79 chars; key_len ∈ {16,24,32}) y
    // guarda la config; la llamada real a srt_setsockflag se aplica vía
    // ApplyEncryption() en cuanto exista el socket SRT. Devuelve false si la config
    // viola el contrato de SRT (entonces el llamante DEBE abortar el túnel).
    bool SetPassphrase(const std::string& passphrase, int key_len);

    // Recibe el fd ya atado a una NIC + su destino remoto propio (resuelto por
    // ICE). Duplica el fd, construye el sockaddr y registra. Devuelve link_id.
    int AddLink(int bound_fd, LinkKind kind, const std::string& remote_ip, int remote_port);
    void RemoveLink(int link_id);
    void UpdateLinkBandwidth(int link_id, uint32_t kbps);

    // Plano de datos. `data` apunta a memoria DIRECTA del ByteBuffer (cero copia).
    // Trocea en datagramas SRT y reparte; `is_keyframe` puede forzar duplicado.
    int InjectRaw(const uint8_t* data, int32_t len);
    // Passthrough puro: un datagrama SRT entrante sale tal cual por el bonding.
    int RelayDatagram(const uint8_t* data, int32_t len);

    uint32_t AggregateSafeBitrate() const;
    bool AnyLinkSaturated() const;
    uint32_t LossPerSec() const;  // paquetes/seg perdidos agregados (telemetría HUD)
    bool IsConnected() const;

    void SetCommandSink(std::unique_ptr<CommandSink> sink);
    bool SendHello(const std::string& hello_json);

private:
    // Elige el/los enlace(s) de salida de un datagrama (round-robin ponderado
    // por ancho de banda, saltando los saturados/envejecidos). Núcleo del "sin brinco".
    Link* PickLink(size_t datagram_size);
    bool SendOn(Link& link, const uint8_t* data, int32_t len);

    // Aplica el cifrado SRT-AES configurado a un socket SRT recién creado. Contiene
    // las llamadas REALES a srt_setsockflag(SRTO_PBKEYLEN/SRTO_PASSPHRASE) cuando
    // libsrt está enlazado (macro BLUENODE_WITH_LIBSRT). `sock` es un SRTSOCKET
    // (typedef int). Sin passphrase configurada, no hace nada y devuelve true.
    bool ApplyEncryption(int sock) const;

    // ── Sesión SRT real + muxer de bonding (solo bajo BLUENODE_WITH_LIBSRT) ───
    // Levanta la sesión SRT de UNA vez, en cuanto hay un enlace por el que punzar.
    // El socket SRT habla con un proxy UDP de loopback que ESTE motor opera; el
    // muxer reparte los datagramas SRT (ya cifrados) sobre los enlaces físicos y
    // funde el retorno hacia el socket SRT. Así SRT corre extremo-a-extremo (su
    // ARQ y TSBPD miden el camino REAL Nodo↔Hub) mientras SRTLA elige la NIC.
    bool StartSrtSession();
    void StopSrtSession();
    void EgressLoop();   // loopback (egreso de SRT) → reparto por enlaces vivos
    void IngressLoop();  // enlaces (retorno del Hub) → loopback → socket SRT
    int  SendMediaSrt(const uint8_t* data, int32_t len);  // srt_sendmsg2 troceado

    mutable std::mutex links_mtx_;
    std::vector<std::unique_ptr<Link>> links_;
    std::atomic<int> next_link_id_{0};
    std::atomic<size_t> rr_cursor_{0};
    std::atomic<uint32_t> loss_per_sec_{0};  // muestreado por el lazo de red SRT

    std::string stream_id_;            // identidad SRT de la sesión (no es endpoint)
    std::atomic<bool> connected_{false};
    std::unique_ptr<CommandSink> command_sink_;

    // Cifrado SRT-AES de la sesión (E2E, derivado de la PSK del QR). passphrase_
    // vacío = sesión sin cifrar. pbkeylen_ es la longitud de clave en bytes (16/24/32).
    std::string passphrase_;
    int pbkeylen_ = 0;

    // ── Estado de la sesión SRT + muxer de loopback (modo bonded) ────────────
    int srt_sock_ = -1;                 // SRTSOCKET (typedef int); -1 = sin sesión
    int mux_fd_ = -1;                   // UDP de loopback al que el socket SRT egresa
    uint16_t mux_port_ = 0;             // puerto efímero de mux_fd_ (al que SRT "conecta")
    sockaddr_storage srt_peer_{};       // origen aprendido del socket SRT (para el retorno)
    socklen_t srt_peer_len_ = 0;
    std::atomic<bool> srt_peer_known_{false};
    std::atomic<bool> srt_running_{false};
    std::once_flag srt_once_;           // arranque idempotente en el primer enlace
    std::thread egress_thread_;
    std::thread ingress_thread_;
};

}  // namespace bluenode

// ── Exports JNI (firmas espejo de SrtlaNative.kt) ────────────────────────────
extern "C" {

JNIEXPORT jlong JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_initBonding(JNIEnv*, jobject);

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_setStreamId(
    JNIEnv*, jobject, jlong handle, jstring stream_id);

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_setPassphrase(
    JNIEnv*, jobject, jlong handle, jstring passphrase, jint key_len);

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_destroy(JNIEnv*, jobject, jlong handle);

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_addLink(
    JNIEnv*, jobject, jlong handle, jint bound_fd, jstring kind,
    jstring remote_ip, jint remote_port);

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_removeLink(
    JNIEnv*, jobject, jlong handle, jint link_id);

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_updateLinkBandwidth(
    JNIEnv*, jobject, jlong handle, jint link_id, jint kbps);

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_injectRawPacket(
    JNIEnv*, jobject, jlong handle, jobject buf, jint offset, jint len);

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_relayDatagram(
    JNIEnv*, jobject, jlong handle, jobject buf, jint offset, jint len);

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_aggregateSafeBitrate(JNIEnv*, jobject, jlong handle);

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_anyLinkSaturated(JNIEnv*, jobject, jlong handle);

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_lossPerSec(JNIEnv*, jobject, jlong handle);

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_isConnected(JNIEnv*, jobject, jlong handle);

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_setHubCommandSink(
    JNIEnv*, jobject, jlong handle, jobject sink);

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_sendHello(
    JNIEnv*, jobject, jlong handle, jstring hello_json);

}  // extern "C"

#endif  // BLUENODE_SRTLA_JNI_H
