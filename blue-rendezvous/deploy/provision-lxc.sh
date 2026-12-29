#!/usr/bin/env bash
# provision-lxc.sh — Levanta la capa de red soberana dentro de un LXC Debian/Ubuntu.
#
# Ejecuta DENTRO del contenedor LXC como root. Instala coturn + el binario del
# Rendezvous + Caddy (termina TLS/WSS automáticamente con Let's Encrypt) y genera
# UN secreto compartido entre coturn y el Rendezvous.
#
# Regla de oro: el operador corre esto UNA vez en su infraestructura. El usuario
# final (Stream Manager) nunca ve nada de esto.
set -euo pipefail

DOMAIN="${1:?Uso: ./provision-lxc.sh turn.midominio.example}"

echo "==> Instalando dependencias"
apt-get update -y
apt-get install -y coturn caddy ca-certificates curl

echo "==> Generando secreto compartido coturn <-> rendezvous"
SECRET="$(openssl rand -hex 32)"

echo "==> Escribiendo /etc/blue-rendezvous.env (modo 600)"
cat >/etc/blue-rendezvous.env <<EOF
BLUE_BIND=127.0.0.1:8080
BLUE_TURN_SECRET=${SECRET}
BLUE_TURN_URLS=turn:${DOMAIN}:3478?transport=udp,turns:${DOMAIN}:5349?transport=tcp
BLUE_STUN_URLS=stun:${DOMAIN}:3478
BLUE_TURN_TTL=3600
EOF
chmod 600 /etc/blue-rendezvous.env

echo "==> Configurando coturn (inyectando el mismo secreto)"
install -m 644 "$(dirname "$0")/turnserver.conf" /etc/turnserver.conf
sed -i "s/^static-auth-secret=.*/static-auth-secret=${SECRET}/" /etc/turnserver.conf
sed -i "s/^realm=.*/realm=${DOMAIN}/" /etc/turnserver.conf
# Habilita el daemon de coturn en Debian.
sed -i 's/^#TURNSERVER_ENABLED=1/TURNSERVER_ENABLED=1/' /etc/default/coturn || true
echo "TURNSERVER_ENABLED=1" >>/etc/default/coturn

echo "==> Caddy: termina TLS y reversa el WSS al Rendezvous (HTTP interno 8080)"
cat >/etc/caddy/Caddyfile <<EOF
${DOMAIN} {
    # Caddy obtiene y renueva el certificado solo (Let's Encrypt).
    reverse_proxy /rtc 127.0.0.1:8080
    reverse_proxy /healthz 127.0.0.1:8080
    # coturn usará el MISMO cert para turns:// (apúntalo en turnserver.conf).
}
EOF

echo "==> Instalando la unidad systemd del Rendezvous"
install -m 644 "$(dirname "$0")/blue-rendezvous.service" /etc/systemd/system/blue-rendezvous.service

echo "==> NOTA: copia el binario release a /usr/local/bin/blue-rendezvous"
echo "        cargo build --release  &&  scp target/release/blue-rendezvous lxc:/usr/local/bin/"

echo "==> Habilitando servicios"
systemctl daemon-reload
systemctl enable --now coturn caddy blue-rendezvous || true

cat <<EOF

==============================================================================
 LISTO. Capa de red soberana arriba.
   · Señalización:  wss://${DOMAIN}/rtc      (443, saliente para los clientes)
   · STUN/TURN:     ${DOMAIN}:3478 (UDP) / 5349 (TLS)
   · Secreto TURN compartido (guárdalo, ya está en /etc/blue-rendezvous.env)

 FIREWALL DEL HOST — abrir SOLO:
   443/tcp        (Caddy / WSS)
   3478/udp+tcp   (STUN/TURN)
   5349/tcp       (TURN sobre TLS)
   49152-65535/udp (rango de relevo de coturn)
==============================================================================
EOF
