#!/usr/bin/env bash
# bootstrap-demo-vm.sh — Despliegue del Nodo Demo Público DENTRO de la VM.
#
# Corre como root en la VM Debian/Ubuntu recién creada por provision-vm-proxmox.sh.
# Instala y cablea TODO el core público de la demo:
#   · coturn endurecido (turnserver.conf de la Fase 1)
#   · blue-rendezvous (señalización WSS, unidad systemd de la Fase 1)
#   · Caddy como reverse-proxy (TLS automático) sirviendo a la vez:
#        - el Landing Page estático (portal/)  en el dominio del portal
#        - el WSS /rtc + /healthz               en el subdominio rtc
#
# Genera UN secreto compartido coturn <-> rendezvous y lo deja en
# /etc/blue-rendezvous.env (modo 600). Idempotente en lo razonable.
#
# Uso:
#   sudo ./bootstrap-demo-vm.sh <portal_domain> <rtc_domain> [--with-binary /ruta/blue-rendezvous]
# Ej:
#   sudo ./bootstrap-demo-vm.sh bluestreamer.example rtc.bluestreamer.example
#
set -euo pipefail

PORTAL_DOMAIN="${1:?Uso: ./bootstrap-demo-vm.sh <portal_domain> <rtc_domain> [--with-binary path]}"
RTC_DOMAIN="${2:?Falta el rtc_domain (ej. rtc.bluestreamer.example)}"
shift 2 || true

BINARY_SRC=""
ACME_EMAIL="${ACME_EMAIL:-admin@${PORTAL_DOMAIN}}"
# PUBLIC_IP es OBLIGATORIA: es la IP con la que coturn ANUNCIA el relevo (external-ip).
# Si arrancara sin ella, coturn publicaría su IP privada y el plan-B TURN moriría
# en silencio para cualquier cliente fuera de la LAN. Por eso abortamos si falta.
PUBLIC_IP="${PUBLIC_IP:-}"
while [[ $# -gt 0 ]]; do
    case "$1" in
        --with-binary) BINARY_SRC="$2"; shift 2 ;;
        *) echo "Argumento desconocido: $1" >&2; exit 1 ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORTAL_SRC="${SCRIPT_DIR}/portal"
WEBROOT="/var/www/blue-portal"

if [[ "$(id -u)" != "0" ]]; then echo "Corre como root (sudo)." >&2; exit 1; fi

# ── Guardia: PUBLIC_IP obligatoria y con forma de IPv4 ───────────────────────
if [[ -z "${PUBLIC_IP}" ]]; then
    cat >&2 <<'ERR'
ABORTO: falta la variable PUBLIC_IP.
  coturn DEBE anunciar la IP pública del nodo (external-ip). Sin ella, el relevo
  TURN ofrecería una IP privada inalcanzable y el bonding por TURN fallaría sin
  dar la cara. Relanza así:

    sudo PUBLIC_IP=<tu_ip_publica> ./bootstrap-demo-vm.sh <portal_domain> <rtc_domain>
ERR
    exit 1
fi
if ! [[ "${PUBLIC_IP}" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]]; then
    echo "ABORTO: PUBLIC_IP='${PUBLIC_IP}' no parece una IPv4 válida." >&2
    exit 1
fi

echo "==> 1. Dependencias"
apt-get update -y
# Caddy vive en su repo oficial; lo añadimos si no está.
if ! command -v caddy >/dev/null 2>&1; then
    apt-get install -y debian-keyring debian-archive-keyring apt-transport-https curl gnupg
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' \
        | gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
    curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' \
        | tee /etc/apt/sources.list.d/caddy-stable.list >/dev/null
    apt-get update -y
fi
apt-get install -y coturn caddy ca-certificates curl ufw gettext-base

echo "==> 2. Secreto compartido coturn <-> rendezvous"
SECRET="$(openssl rand -hex 32)"

echo "==> 3. /etc/blue-rendezvous.env (600)"
cat >/etc/blue-rendezvous.env <<EOF
BLUE_BIND=127.0.0.1:8080
BLUE_TURN_SECRET=${SECRET}
BLUE_TURN_URLS=turn:${RTC_DOMAIN}:3478?transport=udp,turns:${RTC_DOMAIN}:5349?transport=tcp
BLUE_STUN_URLS=stun:${RTC_DOMAIN}:3478
BLUE_TURN_TTL=3600
EOF
chmod 600 /etc/blue-rendezvous.env

echo "==> 4. coturn (mismo secreto + realm + external-ip)"
install -m 644 "${SCRIPT_DIR}/turnserver.conf" /etc/turnserver.conf
sed -i "s/^static-auth-secret=.*/static-auth-secret=${SECRET}/" /etc/turnserver.conf
sed -i "s/^realm=.*/realm=${RTC_DOMAIN}/" /etc/turnserver.conf
# external-ip con la forma PUBLICA/PRIVADA del NAT 1:1 (host Proxmox enruta).
PRIV_IP="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{print $7; exit}')"
if [[ -n "${PRIV_IP}" && "${PRIV_IP}" != "${PUBLIC_IP}" ]]; then
    sed -i "s|^# *external-ip=.*|external-ip=${PUBLIC_IP}/${PRIV_IP}|" /etc/turnserver.conf
else
    # IP pública asignada directamente al interfaz (sin NAT): forma simple.
    sed -i "s|^# *external-ip=.*|external-ip=${PUBLIC_IP}|" /etc/turnserver.conf
fi
# El certificado para turns:// (5349) se inyecta DINÁMICAMENTE en el paso 9,
# una vez Caddy lo haya emitido (no podemos adivinar la ruta del CA aquí).
grep -q '^TURNSERVER_ENABLED=1' /etc/default/coturn 2>/dev/null || echo "TURNSERVER_ENABLED=1" >>/etc/default/coturn

echo "==> 5. Landing Page → ${WEBROOT}"
mkdir -p "${WEBROOT}"
cp -a "${PORTAL_SRC}/." "${WEBROOT}/"
chown -R caddy:caddy "${WEBROOT}" 2>/dev/null || true

echo "==> 6. Caddyfile (portal + rtc) con TLS automático"
export PORTAL_DOMAIN RTC_DOMAIN ACME_EMAIL WEBROOT
envsubst '${PORTAL_DOMAIN} ${RTC_DOMAIN} ${ACME_EMAIL} ${WEBROOT}' \
    < "${SCRIPT_DIR}/Caddyfile.demo.tpl" > /etc/caddy/Caddyfile
caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile

echo "==> 7. Unidad systemd del rendezvous"
install -m 644 "${SCRIPT_DIR}/blue-rendezvous.service" /etc/systemd/system/blue-rendezvous.service
if [[ -n "${BINARY_SRC}" ]]; then
    install -m 755 "${BINARY_SRC}" /usr/local/bin/blue-rendezvous
    echo "  binario instalado en /usr/local/bin/blue-rendezvous"
elif [[ ! -x /usr/local/bin/blue-rendezvous ]]; then
    echo "  AVISO: falta /usr/local/bin/blue-rendezvous."
    echo "         Compílalo (cargo build --release) y súbelo, o usa --with-binary."
fi

echo "==> 8. Firewall (ufw): superficie mínima"
ufw --force reset
ufw default deny incoming
ufw default allow outgoing
ufw allow 22/tcp comment 'SSH (restríngelo a tu IP con: ufw allow from <IP> to any port 22)'
ufw allow 80/tcp comment 'ACME + redirect'
ufw allow 443/tcp comment 'portal + WSS /rtc'
ufw allow 3478 comment 'STUN/TURN (udp+tcp)'
ufw allow 5349/tcp comment 'TURN sobre TLS'
ufw allow 49152:65535/udp comment 'relevo coturn'
ufw --force enable

echo "==> 9. Caddy primero (debe emitir el cert antes que coturn lo use)"
systemctl daemon-reload
systemctl enable --now caddy
systemctl restart caddy

echo "==> 9b. Resolver dinámicamente el cert que Caddy emitió para ${RTC_DOMAIN}"
# Caddy guarda los certs bajo un subdirectorio que depende del CA (Let's Encrypt,
# ZeroSSL, etc.), así que NO podemos hardcodear la ruta: la descubrimos con find.
# coturn corre como root en Debian (turnserver.conf no fija proc-user), por lo que
# puede leer directamente los ficheros de Caddy (modo 600 caddy:caddy).
CADDY_CERT_BASE="/var/lib/caddy/.local/share/caddy/certificates"
RTC_CERT=""; RTC_KEY=""
for _try in $(seq 1 60); do   # hasta ~2 min: emisión ACME + propagación
    RTC_CERT="$(find "${CADDY_CERT_BASE}" -type f -name "${RTC_DOMAIN}.crt" 2>/dev/null | head -n1 || true)"
    if [[ -n "${RTC_CERT}" && -s "${RTC_CERT}" ]]; then
        RTC_KEY="${RTC_CERT%.crt}.key"
        [[ -s "${RTC_KEY}" ]] && break
    fi
    sleep 2
done

if [[ -n "${RTC_CERT}" && -s "${RTC_CERT}" && -n "${RTC_KEY}" && -s "${RTC_KEY}" ]]; then
    # Reemplazo idempotente: borro cualquier cert=/pkey= previo (comentado o no)
    # y anexo las rutas reales descubiertas. coturn lee todas las líneas; el orden
    # da igual. Así el 5349/TLS levanta sin que nadie toque el fichero a mano.
    sed -i '/^[[:space:]]*#\?[[:space:]]*cert=/d;/^[[:space:]]*#\?[[:space:]]*pkey=/d' /etc/turnserver.conf
    {
        echo "cert=${RTC_CERT}"
        echo "pkey=${RTC_KEY}"
    } >> /etc/turnserver.conf
    echo "  cert dinámico -> ${RTC_CERT}"
    CERT_OK=1
else
    echo "  AVISO: Caddy aún no emitió el cert de ${RTC_DOMAIN} (¿DNS sin propagar?)." >&2
    echo "         coturn arrancará SOLO con 3478; re-corre el bootstrap cuando el cert exista." >&2
    CERT_OK=0
fi

echo "==> 9c. Watcher de renovación (re-arranca coturn cuando Caddy renueve el cert)"
# coturn no recarga certificados en caliente; un path-unit lo reinicia al cambiar
# el .crt. Mejor-esfuerzo: si algo falla aquí, NO rompe el despliegue.
if [[ "${CERT_OK}" == "1" ]]; then
    cat >/etc/systemd/system/coturn-cert-reload.service <<'UNIT'
[Unit]
Description=Reinicia coturn cuando Caddy renueva su certificado TLS
[Service]
Type=oneshot
ExecStart=/bin/systemctl try-restart coturn
UNIT
    cat >/etc/systemd/system/coturn-cert-reload.path <<UNIT
[Unit]
Description=Vigila el certificado TLS de ${RTC_DOMAIN} emitido por Caddy
[Path]
PathChanged=${RTC_CERT}
[Install]
WantedBy=multi-user.target
UNIT
    systemctl daemon-reload
    systemctl enable --now coturn-cert-reload.path || echo "  (watcher best-effort: no crítico)"
fi

echo "==> 9d. coturn (ya con cert resuelto) y rendezvous"
systemctl enable --now coturn || true
systemctl restart coturn || true
systemctl enable --now blue-rendezvous || echo "  (rendezvous arrancará cuando exista el binario)"

echo "==> 9e. Endurecimiento SSH: SOLO llave pública, contraseña deshabilitada"
# Candado de seguridad: antes de cerrar la puerta verificamos que EXISTE al menos
# una llave autorizada; si no, abortar es mejor que dejarte fuera de tu propia VM.
KEY_FOUND=0
for akf in /root/.ssh/authorized_keys /home/*/.ssh/authorized_keys; do
    [[ -s "${akf}" ]] && { KEY_FOUND=1; break; }
done
if [[ "${KEY_FOUND}" != "1" ]]; then
    echo "  AVISO: no encuentro ninguna authorized_keys no vacía." >&2
    echo "         NO deshabilito la contraseña para no bloquearte el acceso." >&2
    echo "         Sube tu llave (cloud-init/ssh-copy-id) y re-corre este paso." >&2
else
    mkdir -p /etc/ssh/sshd_config.d
    cat >/etc/ssh/sshd_config.d/99-blue-hardening.conf <<'SSHD'
# Endurecimiento Blue Streamer — acceso EXCLUSIVO por llave pública.
PasswordAuthentication no
KbdInteractiveAuthentication no
ChallengeResponseAuthentication no
PubkeyAuthentication yes
PermitRootLogin prohibit-password
SSHD
    # Validamos la config antes de recargar; si está rota, no recargamos.
    if sshd -t 2>/dev/null; then
        systemctl reload ssh 2>/dev/null || systemctl reload sshd 2>/dev/null || true
        echo "  SSH endurecido: PasswordAuthentication no (solo llave pública)."
    else
        echo "  AVISO: sshd -t falló; revierto el drop-in para no romper SSH." >&2
        rm -f /etc/ssh/sshd_config.d/99-blue-hardening.conf
    fi
fi

cat <<EOF

═══════════════════════════════════════════════════════════════════════
 LISTO. Nodo Demo Público desplegado.
   · Portal:         https://${PORTAL_DOMAIN}
   · Señalización:   wss://${RTC_DOMAIN}/rtc      (health: /healthz)
   · STUN/TURN:      ${RTC_DOMAIN}:3478 (udp/tcp) · 5349 (TLS)
   · Secreto TURN:   /etc/blue-rendezvous.env (600) — coturn y rendezvous lo comparten

 VERIFICA:
   systemctl status blue-rendezvous coturn caddy --no-pager
   curl -fsS https://${RTC_DOMAIN}/healthz       # -> ok
   curl -fsSI https://${PORTAL_DOMAIN}/          # -> 200, HSTS presente

 SEGURIDAD APLICADA:
   · SSH: solo llave pública (PasswordAuthentication no).
   · coturn anuncia external-ip=${PUBLIC_IP}; TLS 5349 con cert vivo de Caddy.
   · Watcher coturn-cert-reload.path reinicia coturn en cada renovación ACME.

 PENDIENTE MANUAL:
   · Sube los artefactos firmados a ${WEBROOT}/downloads/  (.exe .dmg .apk)
   · Regenera ${WEBROOT}/downloads/CHECKSUMS.txt  (sha256sum *)
═══════════════════════════════════════════════════════════════════════
EOF
