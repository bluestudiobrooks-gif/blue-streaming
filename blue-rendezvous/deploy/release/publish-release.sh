#!/usr/bin/env bash
# publish-release.sh — Publica una versión de Blue Streamer en el portal.
#
# Corre en la VM (o donde viva /var/www/blue-portal). Hace 4 cosas:
#   1. Copia los 3 binarios firmados a downloads/<version>/ (carpeta INMUTABLE).
#   2. Genera el CHECKSUMS.txt de esa versión (SHA-256).
#   3. Actualiza los alias ESTABLES en downloads/ (lo que enlaza el hero del portal).
#   4. Inserta la versión al frente de releases.json (lo que muestra "Novedades").
#
# Así llevamos un orden de versiones limpio y un historial de actualizaciones.
#
# Uso:
#   sudo ./publish-release.sh <version> <hub.exe> <hub.dmg> <node.apk> [notas.txt]
# Ej:
#   sudo ./publish-release.sh v0.1.0 \
#        ~/build/BlueStreamer-Hub-Setup.exe \
#        ~/build/BlueStreamer-Hub.dmg \
#        ~/build/blue-node.apk \
#        ~/build/notas-0.1.0.txt
#
# La <version> debe tener forma vX.Y.Z (semver con prefijo v).
set -euo pipefail

VERSION="${1:?Uso: publish-release.sh <vX.Y.Z> <exe> <dmg> <apk> [notas.txt]}"
EXE="${2:?Falta la ruta del .exe firmado}"
DMG="${3:?Falta la ruta del .dmg firmado y notarizado}"
APK="${4:?Falta la ruta del .apk firmado}"
NOTES_FILE="${5:-}"

WEBROOT="${WEBROOT:-/var/www/blue-portal}"
DL="${WEBROOT}/downloads"

# Nombres canónicos (estables) que enlaza el portal.
NAME_EXE="BlueStreamer-Hub-Setup.exe"
NAME_DMG="BlueStreamer-Hub.dmg"
NAME_APK="blue-node.apk"

if ! [[ "${VERSION}" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "ABORTO: versión '${VERSION}' no es semver vX.Y.Z (ej. v0.1.0)." >&2; exit 1
fi
for f in "${EXE}" "${DMG}" "${APK}"; do
    [[ -s "${f}" ]] || { echo "ABORTO: no existe o está vacío: ${f}" >&2; exit 1; }
done

VDIR="${DL}/${VERSION}"
if [[ -d "${VDIR}" ]]; then
    echo "ABORTO: ${VDIR} ya existe. Una versión publicada es inmutable; sube vX.Y.(Z+1)." >&2; exit 1
fi

echo "==> 1. Carpeta inmutable ${VDIR}"
install -d "${VDIR}"
install -m 644 "${EXE}" "${VDIR}/${NAME_EXE}"
install -m 644 "${DMG}" "${VDIR}/${NAME_DMG}"
install -m 644 "${APK}" "${VDIR}/${NAME_APK}"

echo "==> 2. CHECKSUMS.txt de ${VERSION}"
( cd "${VDIR}" && sha256sum "${NAME_EXE}" "${NAME_DMG}" "${NAME_APK}" > CHECKSUMS.txt )

echo "==> 3. Alias estables en ${DL} (lo que enlaza el portal)"
install -m 644 "${VDIR}/${NAME_EXE}" "${DL}/${NAME_EXE}"
install -m 644 "${VDIR}/${NAME_DMG}" "${DL}/${NAME_DMG}"
install -m 644 "${VDIR}/${NAME_APK}" "${DL}/${NAME_APK}"
install -m 644 "${VDIR}/CHECKSUMS.txt" "${DL}/CHECKSUMS.txt"

echo "==> 4. Actualizar releases.json"
# Tamaños legibles y hashes para el manifiesto.
SZ_EXE="$(du -h "${VDIR}/${NAME_EXE}" | cut -f1)"
SZ_DMG="$(du -h "${VDIR}/${NAME_DMG}" | cut -f1)"
SZ_APK="$(du -h "${VDIR}/${NAME_APK}" | cut -f1)"
H_EXE="$(sha256sum "${VDIR}/${NAME_EXE}" | cut -d' ' -f1)"
H_DMG="$(sha256sum "${VDIR}/${NAME_DMG}" | cut -d' ' -f1)"
H_APK="$(sha256sum "${VDIR}/${NAME_APK}" | cut -d' ' -f1)"
DATE="$(date +%Y-%m-%d)"
NOTES_RAW=""
[[ -n "${NOTES_FILE}" && -s "${NOTES_FILE}" ]] && NOTES_RAW="$(cat "${NOTES_FILE}")"

REL_JSON="${DL}/releases.json"
[[ -f "${REL_JSON}" ]] || echo '{"product":"Blue Streamer","channel":"demo","current":null,"releases":[]}' > "${REL_JSON}"

# Python3 (presente en la VM) edita el JSON con seguridad: sin romper comillas.
VERSION="${VERSION}" DATE="${DATE}" \
NAME_EXE="${NAME_EXE}" NAME_DMG="${NAME_DMG}" NAME_APK="${NAME_APK}" \
SZ_EXE="${SZ_EXE}" SZ_DMG="${SZ_DMG}" SZ_APK="${SZ_APK}" \
H_EXE="${H_EXE}" H_DMG="${H_DMG}" H_APK="${H_APK}" \
NOTES_RAW="${NOTES_RAW}" REL_JSON="${REL_JSON}" \
python3 - <<'PY'
import json, os
p = os.environ["REL_JSON"]
with open(p) as f:
    data = json.load(f)
notes = [l.strip() for l in os.environ.get("NOTES_RAW","").splitlines() if l.strip()]
entry = {
    "version": os.environ["VERSION"],
    "date": os.environ["DATE"],
    "notes": notes,
    "files": [
        {"name": os.environ["NAME_EXE"], "size": os.environ["SZ_EXE"], "sha256": os.environ["H_EXE"]},
        {"name": os.environ["NAME_DMG"], "size": os.environ["SZ_DMG"], "sha256": os.environ["H_DMG"]},
        {"name": os.environ["NAME_APK"], "size": os.environ["SZ_APK"], "sha256": os.environ["H_APK"]},
    ],
}
data.setdefault("releases", [])
# Quita cualquier entrada previa con la misma versión (no debería haber) y antepone.
data["releases"] = [r for r in data["releases"] if r.get("version") != entry["version"]]
data["releases"].insert(0, entry)
data["current"] = entry["version"]
with open(p, "w") as f:
    json.dump(data, f, ensure_ascii=False, indent=2)
print("releases.json actualizado:", entry["version"])
PY

# Permisos para que Caddy sirva todo.
chown -R caddy:caddy "${DL}" 2>/dev/null || true

cat <<EOF

═══════════════════════════════════════════════════════════════════════
 Publicada ${VERSION}
   · Inmutable:  ${VDIR}/
   · Estables:   ${DL}/${NAME_EXE} · ${NAME_DMG} · ${NAME_APK}
   · Checksums:  ${DL}/CHECKSUMS.txt
   · Manifiesto: ${REL_JSON}  (aparece en la sección Novedades)
═══════════════════════════════════════════════════════════════════════
EOF
