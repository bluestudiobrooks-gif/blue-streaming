# Blue Streamer

Ingesta de cámaras de campo por SRT y distribución del directo a varias plataformas, sin que el usuario final configure su red.

[![Video de demostración](docs/demo.jpg)](docs/demo.mp4)

**[Ver la demo (1 min)](docs/demo.mp4)**. Está grabada en *Demo Mode*: la interfaz es la real, los datos son simulados.

> **Estado: prototipo.** El Hub recibe video real y lo reenvía, probado en una sola Mac con un nodo simulado. Falta probarlo con un teléfono real y entre redes distintas. Ver [Estado](#estado).

*Open-source SRT camera ingest and multi-platform restreaming, by Blue Studio. Docs are in Spanish; issues in English are welcome.*

**Empieza aquí:** [probar la demo](#probar-la-demo) · [guía de uso](docs/guia.md) · [qué funciona hoy](#estado) · [cómo dar crédito](#licencia-y-créditos)

## Componentes

| Carpeta | Qué es | Tecnología |
|---|---|---|
| [`blue-hub-desktop`](blue-hub-desktop) | App de escritorio: salas, monitoreo de fuentes y restream | Tauri 2 (Rust) + Next.js 14 |
| [`blue-node-android`](blue-node-android) | App del teléfono: cámara o relay, con Wi-Fi y 5G combinados | Kotlin + C++ (JNI) |
| [`blue-rendezvous`](blue-rendezvous) | Servidor de señalización: presenta Hub y Nodo; no ve el video | Rust (axum) |

```
 Nodo Android ──WSS──▶ Rendezvous ◀──WSS── Hub
      │                                     │
      └────── SRT (directo por UDP) ───────▶│ MediaMTX ──▶ OBS
                                            │                │
         YouTube / Facebook / Twitch ◀──ffmpeg◀── RTMP "pgm" ┘
```

Protocolo de salas y modelo de seguridad: [`PROTOCOL.md`](blue-rendezvous/PROTOCOL.md).

## Probar la demo

Solo necesitas [Node.js](https://nodejs.org). Los datos son simulados:

```bash
git clone https://github.com/bluestudiobrooks-gif/blue-streaming.git
cd blue-streaming/blue-hub-desktop
npm ci
npm run dev
```

Abre <http://localhost:3000>.

## Usarlo con video real

La [guía de uso](docs/guia.md) explica cómo instalar el Hub, conectar una cámara, llevarla a OBS, salir a tus plataformas y montar el servidor de encuentro.

## Estado

| Parte | Situación |
|---|---|
| Interfaz (Demo Mode) | Compila; recorrido completo verificado |
| Rendezvous | Compila; salas, señalización, errores y credenciales TURN verificados con clientes reales |
| Hub: motor y sala directa | Verificado en la app con video H.264/AAC: llaves, lectura por RTMP, caída y recuperación del motor |
| Hub: puente remoto | Verificado con cifrado AES-256 y un nodo simulado, por loopback |
| Hub: restream | Verificado contra un servidor RTMP local; no contra YouTube, Facebook ni Twitch |
| Android | **Sin compilar.** Verificada solo la correspondencia Kotlin ↔ C++ |

### Pendiente para producción

- **La lista de fuentes está vacía en producción**: falta exponerla desde Rust.
- **El interruptor NTP** de las salas es solo visual: aún no sincroniza las cámaras.
- **El Hub no usa TURN**: recibe las credenciales, pero no las aprovecha.
- **Android**: faltan `settings.gradle.kts`, el wrapper de Gradle y `proguard-rules.pro`. La sala inicial y la IP del Hub están fijas en `NodeService.kt`.
- **La sala directa no cifra**: úsala por Tailscale o en una red de confianza. El puente remoto sí cifra.
- **Rendezvous sin límites** de conexiones ni de intentos por IP; añadirlos antes de abrirlo al público.
- **Next.js 14** tiene avisos de seguridad que solo se resuelven subiendo a la versión 16. El Hub usa una exportación estática, sin servidor Next en ejecución.
- **Portal de descargas**: los instaladores aún no existen.

## Contribuir

Los issues y pull requests son bienvenidos. Lo que más ayuda ahora es compilar la app Android y probar entre redes distintas. Antes de enviar un cambio:

```bash
cd blue-hub-desktop && npm ci && npm run build
cd src-tauri
TAURI_CONFIG='{"bundle":{"externalBin":[]}}' cargo test --features custom-protocol
```

No incluyas claves de transmisión, enlaces de sala ni códigos QR reales en issues o capturas.

## Licencia y créditos

Creado por **Blue Studio**. Licencia [Apache 2.0](LICENSE): puedes usarlo, modificarlo y venderlo.

Si lo redistribuyes, con o sin cambios, la licencia exige conservar los avisos de autoría, incluir el archivo [`NOTICE`](NOTICE) y señalar los archivos que modificaste.

Si lo usas en una transmisión, un producto o un servicio, te pedimos además este crédito visible:

> Hecho con [Blue Streamer](https://github.com/bluestudiobrooks-gif/blue-streaming), de Blue Studio

Blue Streamer funciona con [MediaMTX](https://github.com/bluenviron/mediamtx), [FFmpeg](https://ffmpeg.org), [SRT](https://github.com/Haivision/srt), [Tauri](https://tauri.app), [Next.js](https://nextjs.org), [coturn](https://github.com/coturn/coturn) y [Caddy](https://caddyserver.com), cada uno con su propia licencia.
