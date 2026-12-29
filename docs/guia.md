# Guía de uso

[← Volver al README](../README.md)

1. [Instalar](#1-instalar)
2. [Primera transmisión en tu red](#2-primera-transmisión-en-tu-red)
3. [Enviar el programa a tus plataformas](#3-enviar-el-programa-a-tus-plataformas)
4. [Cámara en otra red: puente remoto](#4-cámara-en-otra-red-puente-remoto)
5. [Problemas frecuentes](#5-problemas-frecuentes)

## 1. Instalar

Todavía no hay instaladores: la app se compila desde el código. Se ha probado en macOS con Apple Silicon; Windows y Linux están sin probar.

Necesitas:

| Programa | Para qué |
|---|---|
| [Node.js](https://nodejs.org) | Compilar la interfaz |
| [Rust](https://rustup.rs) y los [requisitos de Tauri 2](https://v2.tauri.app/start/prerequisites/) | Compilar la app |
| [MediaMTX](https://github.com/bluenviron/mediamtx/releases) | Motor de video (probado con la v1.23.0) |
| [FFmpeg](https://ffmpeg.org) en el `PATH` | Enviar a YouTube, Facebook, Twitch… |
| [OBS Studio](https://obsproject.com) | Producir el programa |

**Coloca MediaMTX.** Descarga la versión de tu sistema, comprueba su SHA-256 con el `checksums.sha256` de la misma página y copia el ejecutable en `blue-hub-desktop/src-tauri/binaries/` con el nombre de tu plataforma:

| Sistema | Nombre del archivo |
|---|---|
| Mac Apple Silicon | `mediamtx-aarch64-apple-darwin` |
| Mac Intel | `mediamtx-x86_64-apple-darwin` |
| Linux x64 | `mediamtx-x86_64-unknown-linux-gnu` |
| Windows x64 | `mediamtx-x86_64-pc-windows-msvc.exe` |

**Compila y abre la app:**

```bash
cd blue-hub-desktop
npm ci
npm run build
cd src-tauri
cargo run --features custom-protocol
```

Pulsa **Preparar mi estudio**. El asistente enciende el motor y detecta la IP por la que entrarán las cámaras: la de Tailscale si la tienes; si no, la de tu red local.

## 2. Primera transmisión en tu red

1. Elige **Flujo Completo** y pulsa **+ Crear sala**.
2. Copia el enlace `srt://…` o escanea su QR con la cámara o app que vaya a transmitir. Sirve cualquiera que envíe SRT en modo *caller*. La llave caduca en 2 horas.
3. En OBS añade una **Fuente multimedia**, desmarca *Archivo local* y pega el enlace RTMP local de la sala: `rtmp://127.0.0.1:1935/room_…`

Sin cámara a mano, puedes enviar una señal de prueba si tu FFmpeg incluye SRT (`ffmpeg -protocols` debe listar `srt`):

```bash
ffmpeg -re -f lavfi -i testsrc2=s=1280x720:r=30 -f lavfi -i sine=440 \
  -c:v libx264 -preset veryfast -tune zerolatency -g 60 -pix_fmt yuv420p \
  -c:a aac -f mpegts "PEGA_AQUÍ_EL_ENLACE_SRT"
```

> La sala directa **no cifra el video**. Úsala por Tailscale o en una red de confianza.

## 3. Enviar el programa a tus plataformas

1. En OBS, **Ajustes → Emisión → Personalizado**, servidor `rtmp://127.0.0.1:1935/pgm` y clave vacía. Inicia la transmisión.
2. En Blue Hub espera a ver **programa recibido**.
3. Elige la plataforma, pega tu clave de transmisión y pulsa **+ Destino**. Repite con cada una.
4. Pulsa **GO LIVE**. Para cortar, **DETENER**.

Usa H.264 y AAC en OBS: el Hub reenvía sin recodificar. Tu clave de transmisión es secreta: no la muestres en pantalla ni la pegues en un issue.

## 4. Cámara en otra red: puente remoto

Conecta directamente el Hub con un nodo remoto, con video cifrado (AES-256) y sin abrir puertos en el router. Necesita un **servidor de encuentro** tuyo que presente a las dos partes; el video no pasa por él.

> La app Android que haría de nodo **todavía no se compila**. Esta parte es útil hoy para quien quiera desarrollar.

**Servidor:** en un Debian o Ubuntu con un dominio apuntando a su IP, compila el binario, cópialo y ejecuta el script como root:

```bash
cd blue-rendezvous
cargo build --release
sudo install -m 755 target/release/blue-rendezvous /usr/local/bin/
sudo ./deploy/provision-lxc.sh puente.tudominio.com
```

El script instala coturn y Caddy, genera un secreto propio en `/etc/blue-rendezvous.env` y muestra los puertos que hay que abrir. **Sobrescribe la configuración de Caddy y coturn**: úsalo en una máquina dedicada. Aún no hay límites de conexiones por IP, así que no lo ofrezcas como servicio público.

**Hub:** en **Puente remoto** escribe `puente.tudominio.com` y pulsa **Establecer puente**. El QR incluye la llave de cifrado: compártelo solo con quien vaya a transmitir.

### Variables de entorno

| Variable | Dónde | Uso |
|---|---|---|
| `BLUE_STUN_URLS` | Hub | Servidor STUN; por defecto, el de Google |
| `BLUE_CLOUDFLARED_TOKEN` | Hub | Publica el monitor HLS por un túnel de Cloudflare (requiere `cloudflared`) |
| `BLUE_BIND` | Servidor | Dirección de escucha |
| `BLUE_TURN_SECRET` | Servidor | Secreto compartido con coturn; obligatorio en producción |

## 5. Problemas frecuentes

| Síntoma | Qué revisar |
|---|---|
| «El motor de video está apagado» | Pulsa **Encender motor**; el mensaje indica la causa. Suele faltar el binario de MediaMTX o estar ocupado un puerto (1935, 8888, 8890, 9090, 9997) |
| La cámara no conecta | Que esté en la misma red o tailnet, que la llave no haya caducado y que el cortafuegos permita UDP 8890 a MediaMTX |
| El puente se queda en «Abriendo camino…» | El cortafuegos puede bloquear a Blue Hub. En redes muy restrictivas no conectará: el Hub aún no usa TURN |
| Un destino se reconecta sin parar | Clave de transmisión caducada, o `ffmpeg` sin TLS si es Facebook |
