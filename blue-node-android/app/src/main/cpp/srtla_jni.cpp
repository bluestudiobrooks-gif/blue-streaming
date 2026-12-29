// srtla_jni.cpp — Implementación base del motor de bonding (Blue Node).
//
// Esto es el ESQUELETO del Santo Grial: el reparto de un flujo único entre varias
// NIC físicas (5G + Wi-Fi) a nivel de socket C++. La integración con la lib SRT
// (srt_sendmsg2 sobre cada fd) queda marcada con TODO: aquí dejamos la estructura,
// la concurrencia y la política de reparto ya cableadas y razonadas.

#include "srtla_jni.h"

#include <android/log.h>
#include <unistd.h>      // dup, close
#include <sys/socket.h>  // sendto, recvfrom
#include <netdb.h>       // getaddrinfo: parsea el destino numérico por-enlace
#include <netinet/in.h>  // sockaddr_in, htons
#include <arpa/inet.h>   // inet_pton (loopback del muxer)
#include <poll.h>        // multiplexa la lectura de todos los fds de enlace
#include <cerrno>        // errno: EAGAIN/ENETUNREACH disparan el failover
#include <cstring>
#include <chrono>        // reloj monotónico para la salud del enlace
#include <string>

// libsrt solo se incluye cuando CMake detecta el prebuilt por ABI y define la
// macro. Sin él, el motor sigue siendo el esqueleto de sendto crudo (build verde)
// y ApplyEncryption() guarda la config sin tocar un socket que aún no existe.
#ifdef BLUENODE_WITH_LIBSRT
#include <srt/srt.h>
#endif

#define LOG_TAG "SrtlaNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace bluenode {

// Ventana de seguridad: dejamos 20 % de cabecera antes de declarar saturación,
// para que el rate-control frene ANTES de que el enlace tire paquetes.
static constexpr double kSafetyHeadroom = 0.80;

// MTU efectivo del payload SRT en vivo (SRTO_PAYLOADSIZE estándar). El troceo de
// media respeta este límite para que SRT no fragmente bajo IP.
static constexpr int kSrtPayload = 1316;

// Latencia objetivo del buffer SRT (TSBPD). 120 ms da margen al ARQ celular sin
// hinchar la latencia de glass-to-glass más allá de lo aceptable en directo.
static constexpr int kSrtLatencyMs = 120;

// Umbral de envejecimiento del failover sub-segundo: si un enlace YA devolvió
// tráfico del Hub alguna vez pero lleva >250 ms mudo, lo damos por degradado y el
// reparto deja de elegirlo. 250 ms < un frame a 30 fps: el Wi-Fi absorbe sin brinco.
static constexpr int64_t kLinkStaleMs = 250;

// Reloj monotónico en milisegundos: inmune a saltos de hora del sistema. Es la
// base de la salud de enlaces (last_rx_ms) y, por ende, del failover.
static int64_t now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

#ifdef BLUENODE_WITH_LIBSRT
// srt_startup() debe correr UNA vez por proceso antes de tocar cualquier socket
// SRT. Lo atamos a un flag global perezoso: el primer motor que arranca una sesión
// inicializa la librería; srt_cleanup queda para el apagado del proceso (no por
// motor, para no derribar SRT bajo otra sesión concurrente).
static std::once_flag g_srt_init_once;
static void EnsureSrtStartup() {
    std::call_once(g_srt_init_once, [] {
        if (srt_startup() == SRT_ERROR) {
            LOGW("srt_startup() falló: %s", srt_getlasterror_str());
        } else {
            LOGI("libsrt inicializado (srt_startup) — transporte SRT real en línea");
        }
    });
}
#endif

bool Link::saturated() const {
    const uint32_t kbps = up_kbps.load();
    if (kbps == 0) return false;  // sin estimación → no penalizamos
    // Presupuesto de bytes en vuelo ~ (kbps * RTT). Aproximación de base; la
    // versión real lo deriva de la ventana de congestión de SRT por enlace.
    const uint64_t budget = static_cast<uint64_t>(kbps * 1000.0 / 8.0 * kSafetyHeadroom);
    return bytes_inflight.load() > budget;
}

// ── CommandSink: rebote de órdenes del Hub al HubCommandSink de Kotlin ───────
void CommandSink::emit(const std::string& json) const {
    if (!vm || !global_ref || !on_command) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    jstring js = env->NewStringUTF(json.c_str());
    env->CallVoidMethod(global_ref, on_command, js);
    env->DeleteLocalRef(js);
    if (attached) vm->DetachCurrentThread();
}

CommandSink::~CommandSink() {
    if (!vm || !global_ref) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    env->DeleteGlobalRef(global_ref);
    global_ref = nullptr;
    if (attached) vm->DetachCurrentThread();
}

// Construye el sockaddr del destino de un enlace a partir de IP+puerto NUMÉRICOS
// (los que entrega ICE). Soporta IPv4 e IPv6 sin DNS: AI_NUMERICHOST evita
// cualquier resolución bloqueante. Devuelve false si la IP es inválida.
static bool BuildSockaddr(const std::string& ip, int port,
                          sockaddr_storage* ss, socklen_t* len) {
    addrinfo hints{};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;
    hints.ai_flags = AI_NUMERICHOST | AI_NUMERICSERV;
    addrinfo* res = nullptr;
    const std::string port_s = std::to_string(port);
    if (::getaddrinfo(ip.c_str(), port_s.c_str(), &hints, &res) != 0 || !res) {
        return false;
    }
    std::memcpy(ss, res->ai_addr, res->ai_addrlen);
    *len = res->ai_addrlen;
    ::freeaddrinfo(res);
    return true;
}

// ── BondingEngine ────────────────────────────────────────────────────────────
BondingEngine::BondingEngine() = default;

BondingEngine::~BondingEngine() {
    // Primero derribamos la sesión SRT y sus hilos de muxer: los lazos egress/
    // ingress tocan los fds de enlace, así que han de detenerse ANTES de cerrarlos.
    StopSrtSession();
    std::lock_guard<std::mutex> lk(links_mtx_);
    for (auto& l : links_) {
        if (l->fd >= 0) ::close(l->fd);
    }
    links_.clear();
}

bool BondingEngine::SetStreamId(const std::string& stream_id) {
    stream_id_ = stream_id;
    LOGI("SRT stream id=%s", stream_id.c_str());
    // El orden de la sesión es: SetStreamId → SetPassphrase → AddLink. El primer
    // AddLink dispara StartSrtSession(), que aplica SRTO_STREAMID y ApplyEncryption()
    // (SRTO_PBKEYLEN + SRTO_PASSPHRASE, E2E) sobre el socket recién creado.
    connected_.store(false);  // IsConnected() lo deriva de srt_getsockstate.
    return true;
}

// Valida y guarda la config de cifrado SRT-AES. NO toca un socket aquí: la sesión
// SRT se levanta más tarde (hoy es esqueleto). La aplicación real ocurre en
// ApplyEncryption(), invocada justo tras crear el socket SRT.
bool BondingEngine::SetPassphrase(const std::string& passphrase, int key_len) {
    // Reglas duras de SRT: SRTO_PASSPHRASE exige 10–79 chars; SRTO_PBKEYLEN solo
    // admite 16 (AES-128), 24 (AES-192) o 32 (AES-256). Si la PSK del QR no encaja,
    // rechazamos: mejor abortar el túnel que creer que ciframos cuando no.
    if (passphrase.size() < 10 || passphrase.size() > 79) {
        LOGW("SRT-AES rechazado: passphrase de %zu chars fuera de 10–79", passphrase.size());
        return false;
    }
    if (key_len != 16 && key_len != 24 && key_len != 32) {
        LOGW("SRT-AES rechazado: pbkeylen=%d inválido (use 16/24/32)", key_len);
        return false;
    }
    passphrase_ = passphrase;
    pbkeylen_ = key_len;
    LOGI("SRT-AES configurado: AES-%d (pbkeylen=%d B), pendiente de socket", key_len * 8, key_len);
    return true;
}

// Aplica el cifrado configurado a un socket SRT recién creado. Aquí viven las
// llamadas REALES a la API de SRT; sin libsrt enlazado, dejamos constancia y
// devolvemos true para no romper el build del esqueleto.
bool BondingEngine::ApplyEncryption(int sock) const {
    if (passphrase_.empty()) return true;  // sesión sin cifrar: nada que armar
#ifdef BLUENODE_WITH_LIBSRT
    // SRTO_PBKEYLEN ANTES que SRTO_PASSPHRASE: define la fuerza de la clave que la
    // passphrase derivará vía PBKDF2 dentro de SRT.
    if (srt_setsockflag(sock, SRTO_PBKEYLEN, &pbkeylen_, sizeof(pbkeylen_)) == SRT_ERROR) {
        LOGW("srt_setsockflag(SRTO_PBKEYLEN) falló: %s", srt_getlasterror_str());
        return false;
    }
    if (srt_setsockflag(sock, SRTO_PASSPHRASE, passphrase_.c_str(),
                        static_cast<int>(passphrase_.size())) == SRT_ERROR) {
        LOGW("srt_setsockflag(SRTO_PASSPHRASE) falló: %s", srt_getlasterror_str());
        return false;
    }
    LOGI("SRT-AES ARMADO en socket %d: AES-%d, video cifrado de punta a punta",
         sock, pbkeylen_ * 8);
    return true;
#else
    // Esqueleto sin libsrt: el candado real se cierra cuando el prebuilt aterrice.
    LOGW("libsrt no enlazado: SRT-AES en espera (AES-%d guardado para socket %d)",
         pbkeylen_ * 8, sock);
    return true;
#endif
}

int BondingEngine::AddLink(int bound_fd, LinkKind kind,
                           const std::string& remote_ip, int remote_port) {
    // Resolvemos el destino de ESTE enlace ANTES de tocar el fd: si la IP es
    // basura, no malgastamos un dup.
    sockaddr_storage remote{};
    socklen_t remote_len = 0;
    if (!BuildSockaddr(remote_ip, remote_port, &remote, &remote_len)) {
        LOGW("destino inválido %s:%d — enlace rechazado", remote_ip.c_str(), remote_port);
        return -1;
    }

    // Duplicamos el fd: Kotlin sigue dueño del DatagramSocket; C++ del duplicado.
    const int dup_fd = ::dup(bound_fd);
    if (dup_fd < 0) {
        LOGW("dup() falló para fd=%d", bound_fd);
        return -1;
    }
    auto link = std::make_unique<Link>();
    link->link_id = next_link_id_.fetch_add(1);
    link->fd = dup_fd;
    link->kind = kind;
    link->remote_addr = remote;
    link->remote_len = remote_len;
    link->remote_desc = remote_ip + ":" + std::to_string(remote_port);

    int id;
    {
        std::lock_guard<std::mutex> lk(links_mtx_);
        id = link->link_id;
        LOGI("Enlace ARRIBA id=%d kind=%d (fd %d→%d) → %s total=%zu",
             id, static_cast<int>(kind), bound_fd, dup_fd, link->remote_desc.c_str(),
             links_.size() + 1);
        links_.push_back(std::move(link));
    }

    // En cuanto existe el PRIMER enlace por el que punzar, levantamos la sesión SRT
    // (idempotente vía once_flag). Bajo el esqueleto sin libsrt esto es no-op: el
    // dato sigue saliendo por sendto crudo. La llamada va FUERA del lock para no
    // sostener links_mtx_ mientras StartSrtSession crea sockets y arranca hilos.
    std::call_once(srt_once_, [this] { StartSrtSession(); });
    return id;
}

void BondingEngine::RemoveLink(int link_id) {
    std::lock_guard<std::mutex> lk(links_mtx_);
    for (auto it = links_.begin(); it != links_.end(); ++it) {
        if ((*it)->link_id == link_id) {
            if ((*it)->fd >= 0) ::close((*it)->fd);
            links_.erase(it);
            LOGW("Enlace CAÍDO id=%d — el bonding absorbe sin brinco", link_id);
            return;
        }
    }
}

void BondingEngine::UpdateLinkBandwidth(int link_id, uint32_t kbps) {
    std::lock_guard<std::mutex> lk(links_mtx_);
    for (auto& l : links_) {
        if (l->link_id == link_id) {
            l->up_kbps.store(kbps);
            return;
        }
    }
}

// Round-robin PONDERADO: saltamos enlaces muertos o saturados y favorecemos el
// de mayor caudal. Es el latido del "transición fluida": si una NIC se satura,
// el siguiente datagrama ya elige la otra sin cortar el flujo.
Link* BondingEngine::PickLink(size_t /*datagram_size*/) {
    // Asume links_mtx_ tomado por el llamante.
    const size_t n = links_.size();
    if (n == 0) return nullptr;
    const int64_t t = now_ms();
    Link* best = nullptr;        // mejor candidato SANO
    Link* fallback = nullptr;    // mejor candidato aunque esté degradado
    for (size_t i = 0; i < n; ++i) {
        const size_t idx = (rr_cursor_.fetch_add(1)) % n;
        Link* cand = links_[idx].get();
        if (!cand->alive.load()) continue;
        // Cualquier vivo sirve como red de seguridad si TODO lo demás falla.
        if (!fallback || cand->up_kbps.load() > fallback->up_kbps.load()) fallback = cand;

        // ── Salud para el failover sub-segundo ───────────────────────────────
        // 1) Error de envío reciente (ENETUNREACH/EAGAIN): la NIC está rota AHORA.
        if (cand->send_failed.load()) continue;
        // 2) Envejecido: ya devolvió tráfico del Hub pero lleva >250 ms mudo. La
        //    NIC celular que muere deja de traer ACK/NAK: la detectamos en ms y la
        //    soltamos hacia el Wi-Fi sin esperar al timeout de SRT (que congelaría).
        const int64_t last_rx = cand->last_rx_ms.load();
        if (last_rx != 0 && (t - last_rx) > kLinkStaleMs) continue;
        // 3) Saturado: el inflight supera el presupuesto de banda. Cede el turno.
        if (cand->saturated()) continue;

        if (!best || cand->up_kbps.load() > best->up_kbps.load()) best = cand;
    }
    // Sano > degradado > el primero. Nunca devolvemos null si hay algún vivo: más
    // vale empujar el datagrama por un enlace dudoso que descartar el frame.
    return best ? best : (fallback ? fallback : links_[0].get());
}

bool BondingEngine::SendOn(Link& link, const uint8_t* data, int32_t len) {
    // sendto al destino PROPIO del enlace: el socket no está conectado, así que
    // el remoto es explícito y puede diferir entre enlaces (directo vs TURN). El
    // payload aquí YA es un datagrama SRT (cifrado por libsrt en EgressLoop) o, en
    // el esqueleto sin libsrt, el bloque crudo. SRTLA solo elige la NIC y dispara.
    const ssize_t sent = ::sendto(
        link.fd, data, static_cast<size_t>(len), 0,
        reinterpret_cast<const sockaddr*>(&link.remote_addr), link.remote_len);
    if (sent > 0) {
        link.bytes_inflight.fetch_add(static_cast<uint64_t>(sent));
        // Un envío con éxito rehabilita el enlace: si estaba marcado por un error
        // transitorio (EAGAIN puntual), vuelve al reparto en el siguiente turno.
        link.send_failed.store(false);
        return sent == len;
    }
    // ENETUNREACH (NIC celular caída), EAGAIN (buffer de TX lleno): marca de error
    // que PickLink lee al instante para derivar el peso al otro enlace. Sin esperar.
    if (errno == ENETUNREACH || errno == EAGAIN || errno == EWOULDBLOCK ||
        errno == EHOSTUNREACH || errno == ENOBUFS) {
        link.send_failed.store(true);
        LOGW("send falló en enlace id=%d (%s) — failover instantáneo",
             link.link_id, std::strerror(errno));
    }
    return false;
}

int BondingEngine::InjectRaw(const uint8_t* data, int32_t len) {
    if (!data || len <= 0) return 0;
#ifdef BLUENODE_WITH_LIBSRT
    // Camino REAL: empujamos el media al socket SRT. SRT lo cifra (AES-E2E), le
    // pone su cabecera/secuencia y lo egresa por el loopback; EgressLoop lo reparte
    // sobre las NIC vivas. Así el ARQ/TSBPD de SRT mide el camino REAL Nodo↔Hub.
    if (srt_running_.load()) {
        return SendMediaSrt(data, len);
    }
    // Sin sesión SRT todavía (aún sin enlaces): no hay por dónde sacar. No bloquea.
    return 0;
#else
    // Esqueleto sin libsrt: el bloque sale crudo por el enlace elegido (sendto).
    std::lock_guard<std::mutex> lk(links_mtx_);
    Link* l = PickLink(static_cast<size_t>(len));
    if (!l) return 0;
    return SendOn(*l, data, len) ? len : 0;
#endif
}

int BondingEngine::RelayDatagram(const uint8_t* data, int32_t len) {
    // Passthrough puro: misma política de reparto, sin tocar el contenedor.
    return InjectRaw(data, len);
}

uint32_t BondingEngine::AggregateSafeBitrate() const {
    std::lock_guard<std::mutex> lk(links_mtx_);
    uint64_t sum_kbps = 0;
    for (const auto& l : links_) {
        if (l->alive.load()) sum_kbps += l->up_kbps.load();
    }
    return static_cast<uint32_t>(sum_kbps * 1000.0 * kSafetyHeadroom);  // bps con margen
}

bool BondingEngine::AnyLinkSaturated() const {
    std::lock_guard<std::mutex> lk(links_mtx_);
    for (const auto& l : links_) {
        if (l->alive.load() && l->saturated()) return true;
    }
    return false;
}

uint32_t BondingEngine::LossPerSec() const {
#ifdef BLUENODE_WITH_LIBSRT
    // Señal del HUD: el operador VE si la red celular está perdiendo masivamente.
    // Tomamos el conteo del INTERVALO (clear=1 resetea los contadores tras leer):
    // retransmisiones + pérdidas de envío desde el último muestreo. El HUD sondea a
    // ~1 Hz, así que el conteo del intervalo ≈ pérdidas/seg. Ambos síntomas delatan
    // una NIC sufriendo y, combinados con last_rx_ms, alimentan el failover/telemetría.
    if (srt_sock_ != SRT_INVALID_SOCK) {
        SRT_TRACEBSTATS st{};
        if (srt_bstats(srt_sock_, &st, /*clear=*/1) != SRT_ERROR) {
            const long long lost =
                static_cast<long long>(st.pktRetrans) + static_cast<long long>(st.pktSndLoss);
            return lost < 0 ? 0u : static_cast<uint32_t>(lost);
        }
    }
#endif
    return loss_per_sec_.load();
}

bool BondingEngine::IsConnected() const {
#ifdef BLUENODE_WITH_LIBSRT
    // La verdad del handshake la tiene SRT, no un flag nuestro: CONNECTED solo
    // cuando el socket SRT cerró el saludo contra el Hub (a través del muxer).
    if (srt_sock_ != SRT_INVALID_SOCK) {
        return srt_getsockstate(srt_sock_) == SRTS_CONNECTED;
    }
#endif
    return connected_.load();
}

void BondingEngine::SetCommandSink(std::unique_ptr<CommandSink> sink) {
    command_sink_ = std::move(sink);
}

bool BondingEngine::SendHello(const std::string& hello_json) {
    LOGI("hello → %s", hello_json.c_str());
    // TODO: empujar el Envelope por el canal de control SRT/WS hacia el Hub.
    return true;
}

// ── Sesión SRT + muxer de loopback (modo bonded) ─────────────────────────────
//
// Topología (BELABOX/SRTLA): el socket SRT corre EXTREMO-A-EXTREMO Nodo↔Hub. Para
// que SRTLA elija la NIC SIN que libsrt abra sus propios sockets (lo que tiraría
// los fds que ICE perforó), interponemos un muxer de loopback:
//
//   socket SRT (caller) ──connect──▶ 127.0.0.1:mux_port_  (mux_fd_, UDP)
//        ▲                                   │
//        │ IngressLoop (retorno del Hub)     │ EgressLoop (egreso de SRT)
//        │                                   ▼
//   mux_fd_ ◀── enlaces físicos (fd 5G/Wi-Fi) ──▶ reparto SRTLA hacia el Hub
//
// El socket SRT cree que habla con 127.0.0.1; en realidad cada datagrama SRT (ya
// cifrado AES) se rocía sobre las NIC vivas y el handshake/ARQ/TSBPD de SRT miden
// el camino REAL hasta el Hub, porque reenviamos los datagramas VERBATIM (las
// secuencias SRT se preservan). El Hub funde de vuelta todos los enlaces a un único
// socket SRT receptor → MediaMTX ve UN flujo coherente.

bool BondingEngine::StartSrtSession() {
#ifdef BLUENODE_WITH_LIBSRT
    EnsureSrtStartup();

    // 1) Muxer de loopback: UDP atado a 127.0.0.1:0 → puerto efímero al que el
    //    socket SRT "conectará". Aprendemos el puerto con getsockname.
    mux_fd_ = ::socket(AF_INET, SOCK_DGRAM, 0);
    if (mux_fd_ < 0) {
        LOGW("mux socket falló: %s", std::strerror(errno));
        return false;
    }
    sockaddr_in la{};
    la.sin_family = AF_INET;
    la.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    la.sin_port = 0;
    if (::bind(mux_fd_, reinterpret_cast<sockaddr*>(&la), sizeof(la)) < 0) {
        LOGW("mux bind falló: %s", std::strerror(errno));
        ::close(mux_fd_);
        mux_fd_ = -1;
        return false;
    }
    sockaddr_in bound{};
    socklen_t bl = sizeof(bound);
    ::getsockname(mux_fd_, reinterpret_cast<sockaddr*>(&bound), &bl);
    mux_port_ = ntohs(bound.sin_port);
    LOGI("muxer de loopback en 127.0.0.1:%u", mux_port_);

    // 2) Hilos del muxer ANTES de conectar: el handshake SRT viaja por el túnel, de
    //    modo que egress/ingress deben estar moviendo datagramas cuando srt_connect
    //    dispare la inducción, o el saludo nunca cerraría.
    srt_running_.store(true);
    egress_thread_ = std::thread([this] { EgressLoop(); });
    ingress_thread_ = std::thread([this] { IngressLoop(); });

    // 3) Socket SRT caller, modo LIVE, NO bloqueante, con STREAMID + AES-E2E.
    srt_sock_ = srt_create_socket();
    if (srt_sock_ == SRT_INVALID_SOCK) {
        LOGW("srt_create_socket falló: %s", srt_getlasterror_str());
        StopSrtSession();
        return false;
    }
    int transtype = SRTT_LIVE;
    srt_setsockflag(srt_sock_, SRTO_TRANSTYPE, &transtype, sizeof(transtype));
    int latency = kSrtLatencyMs;
    srt_setsockflag(srt_sock_, SRTO_LATENCY, &latency, sizeof(latency));
    int payload = kSrtPayload;
    srt_setsockflag(srt_sock_, SRTO_PAYLOADSIZE, &payload, sizeof(payload));
    bool msgapi = true;
    srt_setsockflag(srt_sock_, SRTO_MESSAGEAPI, &msgapi, sizeof(msgapi));
    bool nonblock = false;  // SNDSYN/RCVSYN=false → envío y conexión no bloqueantes
    srt_setsockflag(srt_sock_, SRTO_SNDSYN, &nonblock, sizeof(nonblock));
    srt_setsockflag(srt_sock_, SRTO_RCVSYN, &nonblock, sizeof(nonblock));
    if (!stream_id_.empty()) {
        srt_setsockflag(srt_sock_, SRTO_STREAMID, stream_id_.c_str(),
                        static_cast<int>(stream_id_.size()));
    }
    // El candado E2E: SRTO_PBKEYLEN + SRTO_PASSPHRASE derivados de la PSK del QR.
    if (!ApplyEncryption(srt_sock_)) {
        LOGW("cifrado AES falló al armar el socket SRT — abortando sesión");
        StopSrtSession();
        return false;
    }

    // 4) Conectar (no bloqueante) al muxer. El handshake completa contra el Hub a
    //    TRAVÉS del túnel SRTLA; IsConnected() reflejará SRTS_CONNECTED al cerrar.
    sockaddr_in peer{};
    peer.sin_family = AF_INET;
    peer.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    peer.sin_port = htons(mux_port_);
    if (srt_connect(srt_sock_, reinterpret_cast<sockaddr*>(&peer), sizeof(peer)) == SRT_ERROR) {
        LOGW("srt_connect falló: %s", srt_getlasterror_str());
        StopSrtSession();
        return false;
    }
    LOGI("sesión SRT arrancada: caller→127.0.0.1:%u, reparto SRTLA sobre enlaces vivos",
         mux_port_);
    return true;
#else
    LOGI("StartSrtSession: sin libsrt enlazado, el motor opera en modo sendto crudo");
    return true;
#endif
}

void BondingEngine::StopSrtSession() {
    // Señal de parada y DRENAJE de los hilos del muxer ANTES de cerrar fds: ambos
    // lazos tocan mux_fd_ y los fds de enlace, así que joinearlos primero elimina
    // cualquier uso-tras-cierre. Idempotente: seguro llamarlo dos veces (fallo de
    // arranque + destructor).
    srt_running_.store(false);
    if (egress_thread_.joinable()) egress_thread_.join();
    if (ingress_thread_.joinable()) ingress_thread_.join();
#ifdef BLUENODE_WITH_LIBSRT
    if (srt_sock_ != SRT_INVALID_SOCK) {
        srt_close(srt_sock_);
        srt_sock_ = SRT_INVALID_SOCK;
    }
#endif
    if (mux_fd_ >= 0) {
        ::close(mux_fd_);
        mux_fd_ = -1;
    }
    srt_peer_known_.store(false);
}

// Egreso: lo que el socket SRT emite por el loopback se rocía sobre las NIC vivas.
void BondingEngine::EgressLoop() {
#ifdef BLUENODE_WITH_LIBSRT
    std::vector<uint8_t> buf(2048);
    while (srt_running_.load()) {
        pollfd pf{mux_fd_, POLLIN, 0};
        const int r = ::poll(&pf, 1, 200);  // timeout: relee srt_running_ cada 200 ms
        if (r <= 0 || !(pf.revents & POLLIN)) continue;
        sockaddr_storage from{};
        socklen_t fl = sizeof(from);
        const ssize_t n = ::recvfrom(mux_fd_, buf.data(), buf.size(), 0,
                                     reinterpret_cast<sockaddr*>(&from), &fl);
        if (n <= 0) continue;
        // Aprendemos el origen del socket SRT (su puerto local efímero): es el
        // destino al que IngressLoop devolverá el retorno del Hub.
        if (!srt_peer_known_.load()) {
            std::memcpy(&srt_peer_, &from, fl);
            srt_peer_len_ = fl;
            srt_peer_known_.store(true);
        }
        std::lock_guard<std::mutex> lk(links_mtx_);
        Link* l = PickLink(static_cast<size_t>(n));
        if (l) SendOn(*l, buf.data(), static_cast<int32_t>(n));
    }
#endif
}

// Ingreso: el retorno del Hub (ACK/NAK SRT) entra por CUALQUIER enlace y se funde
// hacia el socket SRT a través del muxer. Cada recepción refresca la salud del
// enlace (last_rx_ms) → es el sensor que dispara el failover sub-segundo.
void BondingEngine::IngressLoop() {
#ifdef BLUENODE_WITH_LIBSRT
    std::vector<uint8_t> buf(2048);
    std::vector<pollfd> pfds;
    while (srt_running_.load()) {
        pfds.clear();
        {
            std::lock_guard<std::mutex> lk(links_mtx_);
            for (auto& l : links_) {
                if (l->fd >= 0) pfds.push_back(pollfd{l->fd, POLLIN, 0});
            }
        }
        if (pfds.empty()) {
            ::poll(nullptr, 0, 200);  // sin enlaces aún: cede 200 ms y reintenta
            continue;
        }
        const int r = ::poll(pfds.data(), pfds.size(), 200);
        if (r <= 0) continue;
        for (const auto& pf : pfds) {
            if (!(pf.revents & POLLIN)) continue;
            std::lock_guard<std::mutex> lk(links_mtx_);
            // Re-localizamos el enlace por fd: pudo removerse durante el poll. El
            // lock garantiza que el Link sigue vivo mientras lo tocamos.
            Link* link = nullptr;
            for (auto& l : links_) {
                if (l->fd == pf.fd) { link = l.get(); break; }
            }
            if (!link) continue;
            sockaddr_storage from{};
            socklen_t fl = sizeof(from);
            const ssize_t n = ::recvfrom(pf.fd, buf.data(), buf.size(), 0,
                                         reinterpret_cast<sockaddr*>(&from), &fl);
            if (n <= 0) continue;
            // Este enlace ACABA de traer tráfico del Hub → está vivo AHORA.
            link->last_rx_ms.store(now_ms());
            // Funde el retorno hacia el socket SRT por el loopback.
            if (srt_peer_known_.load() && mux_fd_ >= 0) {
                ::sendto(mux_fd_, buf.data(), static_cast<size_t>(n), 0,
                         reinterpret_cast<const sockaddr*>(&srt_peer_), srt_peer_len_);
            }
        }
    }
#endif
}

// Empuja media al socket SRT, troceado al MTU efectivo. SRT lo cifra, secuencia y
// egresa por el loopback (lo recoge EgressLoop). En directo, backpressure ⇒ soltar
// (no bloquear el hilo del encoder): TLPKTDROP de SRT ya gobierna lo tardío.
int BondingEngine::SendMediaSrt(const uint8_t* data, int32_t len) {
#ifdef BLUENODE_WITH_LIBSRT
    if (srt_sock_ == SRT_INVALID_SOCK || !data || len <= 0) return 0;
    int total = 0;
    int off = 0;
    while (off < len) {
        const int chunk = (len - off > kSrtPayload) ? kSrtPayload : (len - off);
        const int sent = srt_sendmsg2(
            srt_sock_, reinterpret_cast<const char*>(data + off), chunk, nullptr);
        if (sent == SRT_ERROR) {
            const int err = srt_getlasterror(nullptr);
            if (err == SRT_EASYNCSND) {
                // Buffer de envío lleno = congestión real. En vivo: descartar > stallear.
                LOGW("SRT backpressure (EASYNCSND): se descarta chunk de %d B", chunk);
            } else {
                LOGW("srt_sendmsg2 falló: %s", srt_getlasterror_str());
            }
            break;
        }
        total += sent;
        off += chunk;
    }
    return total;
#else
    (void)data;
    (void)len;
    return 0;
#endif
}

// ── Utilidades de traducción JNI ─────────────────────────────────────────────
static inline BondingEngine* Engine(jlong handle) {
    return reinterpret_cast<BondingEngine*>(handle);
}

static LinkKind ParseKind(JNIEnv* env, jstring kind) {
    const char* s = env->GetStringUTFChars(kind, nullptr);
    LinkKind k = LinkKind::kOther;
    if (s) {
        if (std::strcmp(s, "WIFI") == 0) k = LinkKind::kWifi;
        else if (std::strcmp(s, "CELLULAR") == 0) k = LinkKind::kCellular;
        else if (std::strcmp(s, "ETHERNET") == 0) k = LinkKind::kEthernet;
        env->ReleaseStringUTFChars(kind, s);
    }
    return k;
}

}  // namespace bluenode

using namespace bluenode;

// ── Implementación de los exports JNI ────────────────────────────────────────
extern "C" {

JNIEXPORT jlong JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_initBonding(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new BondingEngine());
}

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_setStreamId(
    JNIEnv* env, jobject, jlong handle, jstring stream_id) {
    auto* e = Engine(handle);
    if (!e) return JNI_FALSE;
    const char* sid = env->GetStringUTFChars(stream_id, nullptr);
    const bool ok = e->SetStreamId(sid ? sid : "");
    if (sid) env->ReleaseStringUTFChars(stream_id, sid);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_setPassphrase(
    JNIEnv* env, jobject, jlong handle, jstring passphrase, jint key_len) {
    auto* e = Engine(handle);
    if (!e) return JNI_FALSE;
    const char* p = env->GetStringUTFChars(passphrase, nullptr);
    const bool ok = e->SetPassphrase(p ? p : "", static_cast<int>(key_len));
    if (p) env->ReleaseStringUTFChars(passphrase, p);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_destroy(JNIEnv* env, jobject, jlong handle) {
    auto* e = Engine(handle);
    if (e) {
        e->SetCommandSink(nullptr);  // libera el global ref vía destructor del sink
        delete e;
    }
}

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_addLink(
    JNIEnv* env, jobject, jlong handle, jint bound_fd, jstring kind,
    jstring remote_ip, jint remote_port) {
    auto* e = Engine(handle);
    if (!e) return -1;
    const char* ip = env->GetStringUTFChars(remote_ip, nullptr);
    const int id = e->AddLink(bound_fd, ParseKind(env, kind),
                              ip ? ip : "", remote_port);
    if (ip) env->ReleaseStringUTFChars(remote_ip, ip);
    return id;
}

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_removeLink(
    JNIEnv*, jobject, jlong handle, jint link_id) {
    if (auto* e = Engine(handle)) e->RemoveLink(link_id);
}

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_updateLinkBandwidth(
    JNIEnv*, jobject, jlong handle, jint link_id, jint kbps) {
    if (auto* e = Engine(handle)) e->UpdateLinkBandwidth(link_id, static_cast<uint32_t>(kbps));
}

// Lee el puntero DIRECTO del ByteBuffer: cero copia JNI del payload.
static int InjectFromBuffer(JNIEnv* env, BondingEngine* e, jobject buf, jint offset, jint len,
                            bool relay) {
    if (!e) return 0;
    auto* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(buf));
    if (!base) {
        LOGW("ByteBuffer no es directo: se exige allocateDirect");
        return 0;
    }
    const uint8_t* data = base + offset;
    return relay ? e->RelayDatagram(data, len) : e->InjectRaw(data, len);
}

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_injectRawPacket(
    JNIEnv* env, jobject, jlong handle, jobject buf, jint offset, jint len) {
    return InjectFromBuffer(env, Engine(handle), buf, offset, len, /*relay=*/false);
}

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_relayDatagram(
    JNIEnv* env, jobject, jlong handle, jobject buf, jint offset, jint len) {
    return InjectFromBuffer(env, Engine(handle), buf, offset, len, /*relay=*/true);
}

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_aggregateSafeBitrate(JNIEnv*, jobject, jlong handle) {
    auto* e = Engine(handle);
    return e ? static_cast<jint>(e->AggregateSafeBitrate()) : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_anyLinkSaturated(JNIEnv*, jobject, jlong handle) {
    auto* e = Engine(handle);
    return (e && e->AnyLinkSaturated()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_lossPerSec(JNIEnv*, jobject, jlong handle) {
    auto* e = Engine(handle);
    return e ? static_cast<jint>(e->LossPerSec()) : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_isConnected(JNIEnv*, jobject, jlong handle) {
    auto* e = Engine(handle);
    return (e && e->IsConnected()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_setHubCommandSink(
    JNIEnv* env, jobject, jlong handle, jobject sink) {
    auto* e = Engine(handle);
    if (!e) return;
    if (sink == nullptr) {
        e->SetCommandSink(nullptr);
        return;
    }
    auto cs = std::make_unique<CommandSink>();
    env->GetJavaVM(&cs->vm);
    cs->global_ref = env->NewGlobalRef(sink);
    jclass cls = env->GetObjectClass(sink);
    cs->on_command = env->GetMethodID(cls, "onCommand", "(Ljava/lang/String;)V");
    e->SetCommandSink(std::move(cs));
}

JNIEXPORT jboolean JNICALL
Java_com_bluestudio_bluenode_SrtlaNative_sendHello(
    JNIEnv* env, jobject, jlong handle, jstring hello_json) {
    auto* e = Engine(handle);
    if (!e) return JNI_FALSE;
    const char* j = env->GetStringUTFChars(hello_json, nullptr);
    const bool ok = e->SendHello(j ? j : "");
    if (j) env->ReleaseStringUTFChars(hello_json, j);
    return ok ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
