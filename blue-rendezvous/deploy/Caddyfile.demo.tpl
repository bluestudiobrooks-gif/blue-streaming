# Caddyfile.demo.tpl — reverse-proxy + portal estático del Nodo Demo Público.
# bootstrap-demo-vm.sh lo rellena con envsubst (${...}) y lo deja en /etc/caddy/Caddyfile.
#
# Caddy obtiene y RENUEVA los certificados solo (Let's Encrypt, HTTP-01).
# Necesita el puerto 80 abierto para el reto ACME y 443 para servir.

{
    email ${ACME_EMAIL}
    # Endurecimiento: no anunciamos versión ni admitimos protocolos viejos.
    servers {
        protocols h1 h2 h3
    }
}

# ── Portal público (Landing Page ultrarrápido, estático) ─────────────────────
${PORTAL_DOMAIN}, www.${PORTAL_DOMAIN} {
    root * ${WEBROOT}
    encode zstd gzip
    file_server

    # Cabeceras de seguridad (sin romper un sitio estático simple).
    header {
        Strict-Transport-Security "max-age=31536000; includeSubDomains; preload"
        X-Content-Type-Options    "nosniff"
        X-Frame-Options           "DENY"
        Referrer-Policy           "strict-origin-when-cross-origin"
        Permissions-Policy        "geolocation=(), microphone=(), camera=()"
        -Server
    }

    # Las descargas se cachean y se sirven como adjunto.
    @downloads path /downloads/*
    header @downloads {
        Cache-Control "public, max-age=3600"
        Content-Disposition "attachment"
    }
}

# ── Señalización WSS (el corazón del túnel) ──────────────────────────────────
# SOLO exponemos /rtc y /healthz; cualquier otra ruta devuelve 404.
${RTC_DOMAIN} {
    header -Server

    handle /rtc {
        reverse_proxy 127.0.0.1:8080
    }
    handle /healthz {
        reverse_proxy 127.0.0.1:8080
    }
    handle {
        respond "not found" 404
    }
}
