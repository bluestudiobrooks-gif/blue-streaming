# Blue Streamer — Runbook de Build, Firma y Publicación

Tres artefactos, tres plataformas. Cada uno tiene **dos modos**:

- **Prueba (sin firmar):** para empezar a probar HOY entre tu equipo y tu teléfono.
  Funciona igual; solo verás avisos de "editor desconocido" / Gatekeeper.
- **Release (firmado):** para distribuir al público sin fricción ni alarmas.

Al final, los tres se publican con `publish-release.sh` (versionado + checksums + Novedades).

> Regla de oro: **una versión publicada es inmutable.** Si te equivocas, sube `vX.Y.(Z+1)`.
> Las llaves/certificados de firma son TUYOS y nunca viven en este repo.

---

## 0. Versionado (semver con prefijo `v`)

`vMAYOR.MENOR.PARCHE` → ej. `v0.1.0`.
- **PARCHE**: arreglos. **MENOR**: features compatibles. **MAYOR**: rupturas.
- Marca el commit: `git tag v0.1.0 && git push --tags`.
- El mismo número va en `tauri.conf.json` (version), `build.gradle` (versionName/versionCode) y al llamar a `publish-release.sh`.

---

## 1. Hub — Windows (`BlueStreamer-Hub-Setup.exe`)

**Build (en Windows, o cross desde CI):**
```powershell
cd blue-hub-desktop
npm ci
npm run tauri build           # genera el instalador en src-tauri/target/release/bundle/nsis/
```

**Prueba sin firmar:** usa ese `.exe` tal cual. Windows mostrará SmartScreen ("Más
información → Ejecutar de todos modos"). Sirve para validar.

**Firma (Authenticode) — evita SmartScreen:**
Necesitas un certificado **OV o (mejor) EV** de Code Signing (DigiCert, Sectigo…).
```powershell
# Con certificado en almacén/USB token (EV) o .pfx (OV):
signtool sign /fd SHA256 /tr http://timestamp.digicert.com /td SHA256 ^
  /n "Tu Empresa S.L." "BlueStreamer-Hub-Setup.exe"
signtool verify /pa /v "BlueStreamer-Hub-Setup.exe"
```
> EV reduce SmartScreen al instante; OV gana reputación tras varias descargas.

---

## 2. Hub — macOS (`BlueStreamer-Hub.dmg`)

**Build (en macOS):**
```bash
cd blue-hub-desktop
npm ci
npm run tauri build           # genera el .dmg en src-tauri/target/release/bundle/dmg/
```

**Prueba sin firmar:** el usuario abre con clic derecho → Abrir (saltando Gatekeeper).

**Firma + notarización Apple — evita Gatekeeper (requiere Apple Developer, 99 USD/año):**
```bash
# 1. Firma con tu "Developer ID Application"
codesign --deep --force --options runtime --timestamp \
  --sign "Developer ID Application: Tu Nombre (TEAMID)" \
  "BlueStreamer-Hub.app"

# 2. Empaqueta el .dmg (Tauri ya lo hace) y notariza
xcrun notarytool submit "BlueStreamer-Hub.dmg" \
  --apple-id "tu@appleid.com" --team-id "TEAMID" \
  --password "app-specific-password" --wait

# 3. Grapa el ticket al .dmg
xcrun stapler staple "BlueStreamer-Hub.dmg"
spctl -a -t open --context context:primary-signature -v "BlueStreamer-Hub.dmg"
```
> Tauri puede firmar/notarizar solo si exportas `APPLE_SIGNING_IDENTITY`,
> `APPLE_ID`, `APPLE_PASSWORD`, `APPLE_TEAM_ID` antes de `tauri build`.

---

## 3. Nodo — Android (`blue-node.apk`)

**Crear keystore (UNA vez, guárdalo a buen recaudo):**
```bash
keytool -genkey -v -keystore blue-release.keystore \
  -alias blue -keyalg RSA -keysize 4096 -validity 10000
```

**Build release:**
```bash
cd blue-node-android
./gradlew assembleRelease       # app/build/outputs/apk/release/app-release-unsigned.apk
```

**Prueba sin firmar:** instala con `adb install -r app-release-unsigned.apk`
(activa "orígenes desconocidos"). Sirve para validar en tu propio teléfono.

**Firma de release (keystore propio):**
```bash
# Alinea y firma
zipalign -v -p 4 app-release-unsigned.apk blue-node-aligned.apk
apksigner sign --ks blue-release.keystore --ks-key-alias blue \
  --out blue-node.apk blue-node-aligned.apk
apksigner verify --print-certs blue-node.apk
```
> Guarda `blue-release.keystore` + contraseñas. Si los pierdes, NUNCA podrás
> publicar una actualización del mismo APK (Android lo rechazará).

---

## 4. Publicar la versión en el portal

Sube los tres firmados a la VM y ejecuta:
```bash
# en la VM, dentro de deploy/release/
sudo ./publish-release.sh v0.1.0 \
  ./BlueStreamer-Hub-Setup.exe \
  ./BlueStreamer-Hub.dmg \
  ./blue-node.apk \
  ./notas-0.1.0.txt          # una línea por viñeta del changelog (opcional)
```
Esto deja:
- `downloads/v0.1.0/` (inmutable) con los 3 + `CHECKSUMS.txt`.
- Los alias estables que enlaza el hero del portal, apuntando a la última.
- `releases.json` actualizado → la sección **Novedades** muestra la versión, fecha,
  notas, tamaño y SHA-256, con botones de descarga.

---

## 5. Checklist por release

- [ ] Versión bump en `tauri.conf.json` + `build.gradle` + tag git.
- [ ] 3 builds compilan limpio.
- [ ] `.exe` firmado (Authenticode) y verificado.
- [ ] `.dmg` firmado + notarizado + stapled y verificado.
- [ ] `.apk` firmado con el keystore correcto y verificado.
- [ ] `notas-vX.Y.Z.txt` escrito (qué cambió).
- [ ] `publish-release.sh` ejecutado sin error.
- [ ] Portal: la versión aparece en **Novedades** y los botones descargan bien.
- [ ] `CHECKSUMS.txt` coincide con el hash anunciado.
