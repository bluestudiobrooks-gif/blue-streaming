#!/usr/bin/env bash
# audit.sh — Auditoría "a prueba de balas" del Nodo Demo Público.
# Corre DENTRO de la VM (necesita sudo). Solo LEE: no cambia nada.
# Imprime un veredicto PASS/WARN/FAIL por cada control.
set -uo pipefail

PASS=0; WARN=0; FAIL=0
ok()   { echo "  [PASS] $*"; PASS=$((PASS+1)); }
warn() { echo "  [WARN] $*"; WARN=$((WARN+1)); }
bad()  { echo "  [FAIL] $*"; FAIL=$((FAIL+1)); }
hdr()  { echo; echo "== $* =="; }

RTC_DOMAIN="${RTC_DOMAIN:?Define RTC_DOMAIN, p. ej. rtmp.tudominio.com}"
PORTAL_DOMAIN="${PORTAL_DOMAIN:?Define PORTAL_DOMAIN, p. ej. tudominio.com}"

hdr "1. Servicios systemd (activos y habilitados)"
for svc in caddy coturn blue-rendezvous; do
    act="$(systemctl is-active "$svc" 2>/dev/null)"
    ena="$(systemctl is-enabled "$svc" 2>/dev/null)"
    if [[ "$act" == "active" && "$ena" == "enabled" ]]; then ok "$svc: $act/$ena"
    elif [[ "$act" == "active" ]]; then warn "$svc: $act pero $ena"
    else bad "$svc: $act/$ena"; fi
done

hdr "2. Puertos en escucha"
LISTEN="$(sudo ss -tulnp 2>/dev/null)"
echo "$LISTEN" | grep -q '127.0.0.1:8080' && ok "rendezvous solo en loopback 127.0.0.1:8080" || bad "rendezvous NO está en loopback"
echo "$LISTEN" | grep -qE '(\*|0\.0\.0\.0):443' && ok "Caddy escucha 443" || bad "Caddy no escucha 443"
echo "$LISTEN" | grep -qE '(\*|0\.0\.0\.0):80'  && ok "Caddy escucha 80"  || bad "Caddy no escucha 80"
echo "$LISTEN" | grep -q ':3478' && ok "coturn escucha 3478" || bad "coturn no escucha 3478"
echo "$LISTEN" | grep -q ':5349' && ok "coturn TLS 5349 activo (cert presente)" || warn "5349/TLS inactivo (cert pendiente de ACME)"
# El rendezvous JAMAS debe estar expuesto en 0.0.0.0
if echo "$LISTEN" | grep -qE '(\*|0\.0\.0\.0):8080'; then bad "8080 expuesto a la red — debe ser loopback"; else ok "8080 NO expuesto a la red"; fi

hdr "3. Endurecimiento del proceso rendezvous (systemd)"
SH="$(systemctl show blue-rendezvous 2>/dev/null)"
for prop in "DynamicUser=yes" "NoNewPrivileges=yes" "ProtectSystem=strict" "MemoryDenyWriteExecute=yes"; do
    echo "$SH" | grep -q "$prop" && ok "$prop" || warn "falta $prop"
done
MEMMAX="$(echo "$SH" | sed -n 's/^MemoryMax=//p')"
[[ -n "$MEMMAX" && "$MEMMAX" != "infinity" ]] && ok "MemoryMax fijado ($MEMMAX)" || warn "MemoryMax sin límite"

hdr "4. Salud del rendezvous"
code="$(curl -sS -m 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/healthz 2>/dev/null)"
[[ "$code" == "200" ]] && ok "/healthz -> 200" || bad "/healthz -> $code"

hdr "5. coturn: configuración"
sudo turnadmin -h >/dev/null 2>&1 || true
grep -q '^use-auth-secret' /etc/turnserver.conf && ok "use-auth-secret activo" || bad "falta use-auth-secret"
grep -qE '^static-auth-secret=.{32,}' /etc/turnserver.conf && ok "static-auth-secret presente (>=32)" || bad "secret débil o ausente"
grep -qE "^realm=${RTC_DOMAIN}" /etc/turnserver.conf && ok "realm=$RTC_DOMAIN" || warn "realm distinto del esperado"
grep -qE '^external-ip=' /etc/turnserver.conf && ok "external-ip fijada ($(grep '^external-ip=' /etc/turnserver.conf | head -1))" || bad "external-ip ausente"
grep -q '^no-cli' /etc/turnserver.conf && ok "no-cli (sin puerto admin)" || warn "no-cli ausente"
DENY=$(grep -c '^denied-peer-ip=' /etc/turnserver.conf)
[[ "$DENY" -ge 7 ]] && ok "anti-SSRF: $DENY rangos denied-peer-ip" || warn "pocos denied-peer-ip ($DENY)"
# El secreto de coturn y el del rendezvous DEBEN coincidir.
S_TURN="$(grep '^static-auth-secret=' /etc/turnserver.conf | cut -d= -f2)"
S_ENV="$(sudo grep '^BLUE_TURN_SECRET=' /etc/blue-rendezvous.env 2>/dev/null | cut -d= -f2)"
if [[ -n "$S_TURN" && "$S_TURN" == "$S_ENV" ]]; then ok "secreto coturn == secreto rendezvous"; else bad "secreto coturn != rendezvous (TURN no validaría)"; fi

hdr "6. Caddy: config válida"
sudo caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile >/dev/null 2>&1 && ok "Caddyfile valida" || bad "Caddyfile inválido"

hdr "7. Variables de entorno (permisos)"
PERM="$(stat -c '%a' /etc/blue-rendezvous.env 2>/dev/null)"
[[ "$PERM" == "600" ]] && ok "/etc/blue-rendezvous.env modo 600" || warn "/etc/blue-rendezvous.env modo $PERM (esperado 600)"

hdr "8. Firewall ufw"
UFW="$(sudo ufw status verbose 2>/dev/null)"
echo "$UFW" | grep -q 'Status: active' && ok "ufw activo" || bad "ufw inactivo"
echo "$UFW" | grep -q 'deny (incoming)' && ok "política entrante: deny" || warn "política entrante no es deny"
for p in 22 80 443 3478 5349; do echo "$UFW" | grep -q "$p" && ok "puerto $p permitido" || warn "puerto $p no aparece en ufw"; done
echo "$UFW" | grep -q '49152:65535' && ok "rango relay 49152:65535 permitido" || warn "rango relay no aparece"

hdr "9. Endurecimiento SSH"
SSHD="$(sudo sshd -T 2>/dev/null)"
echo "$SSHD" | grep -qi '^passwordauthentication no' && ok "PasswordAuthentication no" || bad "password SSH habilitado"
echo "$SSHD" | grep -qi '^pubkeyauthentication yes' && ok "PubkeyAuthentication yes" || warn "pubkey no confirmado"
# sshd normaliza 'prohibit-password' a 'without-password' en la salida de -T; ambos = solo-llave.
echo "$SSHD" | grep -qiE '^permitrootlogin (no|prohibit-password|without-password)' && ok "PermitRootLogin endurecido (solo-llave)" || warn "root login no endurecido"

hdr "10. Portal en disco"
[[ -s /var/www/blue-portal/index.html ]] && ok "index.html presente" || bad "index.html ausente"
grep -qi 'elephant.svg' /var/www/blue-portal/index.html && ok "branding elefante referenciado" || warn "elefante no referenciado"
[[ -d /var/www/blue-portal/downloads ]] && ok "carpeta downloads presente" || warn "downloads ausente"

hdr "11. Recursos del sistema"
MEMFREE="$(free -m | awk '/^Mem:/{print $7}')"
DISKUSE="$(df -h / | awk 'NR==2{print $5}')"
ok "RAM disponible: ${MEMFREE} MB · disco usado: ${DISKUSE}"

echo
echo "═══════════════════════════════════════════════════════════════════════"
echo " VEREDICTO:  PASS=$PASS  WARN=$WARN  FAIL=$FAIL"
if [[ "$FAIL" -eq 0 ]]; then
    echo " -> Núcleo A PRUEBA DE BALAS. (Los WARN son esperables hasta abrir el NAT.)"
else
    echo " -> Hay FAIL que revisar antes de exponer al público."
fi
echo "═══════════════════════════════════════════════════════════════════════"
exit 0
