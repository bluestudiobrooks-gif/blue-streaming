# Carpeta de artefactos de descarga

Caddy sirve esta carpeta como `/downloads/`. Sube aquí los binarios **firmados**
con EXACTAMENTE estos nombres (los enlaza `index.html`):

| Archivo                       | Origen del build                                  | Firma requerida                       |
|-------------------------------|---------------------------------------------------|---------------------------------------|
| `BlueStreamer-Hub-Setup.exe`  | `blue-hub-desktop` (Tauri, target Windows)        | Authenticode (EV/OV) → evita SmartScreen |
| `BlueStreamer-Hub.dmg`        | `blue-hub-desktop` (Tauri, target macOS universal)| Firma + notarización Apple → evita Gatekeeper |
| `blue-node.apk`               | `blue-node-android` (APK release, arm64-v8a)      | Firma de release (keystore propio)    |

Tras subirlos, **regenera** `CHECKSUMS.txt`:

```
cd /var/www/blue-portal/downloads
sha256sum BlueStreamer-Hub-Setup.exe BlueStreamer-Hub.dmg blue-node.apk > CHECKSUMS.txt
```

> Nota honesta: sin firma, Windows mostrará "editor desconocido" y macOS
> bloqueará el `.dmg`. La firma/notarización es responsabilidad del operador y
> NO está automatizada en estos scripts.
