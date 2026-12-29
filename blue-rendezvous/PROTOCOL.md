# Protocolo de Salas — Capa de Red Soberana de Blue Streamer

> Regla de oro: **cero configuración de red del usuario final.** Todo lo de aquí
> lo despliega el operador UNA vez en su infraestructura (LXC). El Stream Manager
> instala el `.exe`/`.dmg`, el reportero abre la app, y el túnel se arma solo.

## 1. Por qué nadie abre puertos

El problema clásico (Master en casa tras NAT + Nodo en CGNAT celular) se resuelve
con una sola idea: **ambos extremos MARCAN HACIA AFUERA.**

- El Master (Tauri) y el Nodo (móvil/drone) abren un **WebSocket saliente** al
  Rendezvous por `wss://.../rtc` (443). El router doméstico permite salientes sin
  tocar nada. El Rendezvous **nunca** inicia conexiones entrantes.
- Para el *media*, cada extremo descubre sus direcciones con **STUN** y prueba un
  camino **directo (hole punching UDP)**. Si el NAT es simétrico (CGNAT), cae al
  **relevo TURN** — también saliente desde ambos lados hacia la IP pública del TURN.

Resultado: **ni un solo puerto entrante** en la PC del usuario ni en el celular.

## 2. Piezas

| Pieza | Dónde corre | Rol |
|-------|-------------|-----|
| **Rendezvous** | LXC (1 vCPU/128 MB) | Casamentero ciego. Presenta extremos, reenvía ICE/SDP, acuña credenciales TURN efímeras. No ve media. |
| **coturn (STUN/TURN)** | mismo LXC | STUN para punzar NAT; TURN como relevo cifrado cuando el directo falla. |
| **Caddy** | mismo LXC | Termina TLS/WSS automático (Let's Encrypt) y reversa al Rendezvous. |
| **Hub (Master)** | Tauri desktop | Crea la sala, muestra el QR, corre ICE por cada enlace, escucha SRT. |
| **Nodo** | APK Android | Escanea QR, se une, corre ICE por cada NIC, emite SRT/SRTLA. |

## 3. El handshake, paso a paso

```
  MASTER (Hub/Tauri)         RENDEZVOUS (LXC)            NODO (APK)
        │                          │                         │
        │── wss /rtc ─────────────▶│                         │
        │── {t:create_room} ──────▶│                         │
        │◀─ {t:room_created,       │                         │
        │     room:"K7P2QX",       │                         │
        │     self_id, ice:{stun,  │   (acuña cred TURN       │
        │     turn:efímera,ttl}} ──│    efímera por HMAC)     │
        │                          │                         │
   [muestra QR:                    │                         │
    bluehub://HOST/K7P2QX?psk=…]   │                         │
        │                          │      [escanea QR]       │
        │                          │◀──── wss /rtc ──────────│
        │                          │◀── {t:join_room,        │
        │                          │     room:"K7P2QX"} ─────│
        │◀─ {t:peer_joined,        │── {t:joined, self_id,   │
        │     peer:"c42"} ─────────│     ice:{…}} ──────────▶│
        │                          │                         │
        │── {t:signal,to:"c42",    │                         │
        │     data:OFFER+cands} ──▶│── {t:signal,from:host,  │
        │                          │     data:OFFER} ───────▶│
        │◀─ {t:signal,from:"c42",  │◀── {t:signal,           │
        │     data:ANSWER+cands} ──│     data:ANSWER} ───────│
        │                          │                         │
        │   ░░ trickle de candidatos ICE en ambos sentidos ░░ │
        │                          │                         │
        │◀════════ STUN connectivity checks (UDP) ══════════▶│
        │                                                    │
        │  ¿directo OK?  → media P2P                          │
        │  ¿simétrico?   → ambos relevan por TURN (cifrado)   │
        │                                                    │
        │◀═══════ SRT handshake (passphrase = PSK) ═════════▶│
        │◀═══════ SRTLA bonding: +1 enlace (5G) ════════════▶│
        │                          │                         │
        │   (el Rendezvous queda como canal de control fino   │
        │    para renegociar candidatos si la red móvil salta)│
```

## 4. Formato del QR (compatible con `QrScannerActivity`)

```
bluehub://<rendezvous-host>/<ROOM>?psk=<base64url-32B>
```

- `QrScannerActivity` ya acepta el esquema `bluehub://`. El Nodo extrae host,
  sala y PSK sin que el usuario teclee nada.
- La **PSK** (32 bytes aleatorios que el Master genera al crear la sala) **nunca
  pasa por el Rendezvous**. Sirve para dos cosas a la vez:
  1. Autenticar Master↔Nodo entre sí (el Rendezvous es ciego a quién es quién).
  2. Derivar la **passphrase AES de SRT** → el media va **cifrado extremo a
     extremo**, así que incluso si pasa por TURN, el relevo solo ve ciphertext.

## 5. Credenciales TURN efímeras (sin base de datos)

`use-auth-secret` de coturn: Rendezvous y coturn comparten UN secreto estático.

```
username   = "<expiración_unix>:<sala>"
credential = base64( HMAC_SHA1(secret, username) )
```

coturn recalcula el HMAC y valida sin conocer al usuario de antemano. Si el QR se
filtra, las credenciales ya caducaron (`ttl`, def. 1 h). Cero estado, cero fuga
permanente.

## 6. Cómo se ABRAZA con SRT/UDP y el bonding SRTLA

La clave: **ICE corre por CADA enlace físico, y SRTLA agrega los caminos.**

```
   Wi-Fi   ─[ICE]→ camino A (directo o TURN) ─┐
                                              ├─▶ SRTLA bonding ─▶ SRT listener (Master)
   5G/LTE  ─[ICE]→ camino B (directo o TURN) ─┘
```

1. El Nodo ya ata un `DatagramSocket` por cada `Network` (Wi-Fi, celular) — eso
   ya existe en `SrtlaUplink.addLink(network, kind)`.
2. **Nuevo**: antes de entregar el fd al motor nativo, ese socket corre ICE para
   ESE enlace y obtiene su **endpoint remoto** (la dirección reflexiva del Master
   si hubo punch directo, o la dirección de la *allocation* TURN si no).
3. Se entrega al C++ el par **(fd ya atado a la NIC, sockaddr remoto del enlace)**.
   El `BondingEngine` sigue siendo un repartidor de bytes tonto y veloz: empuja
   datagramas SRT al `sockaddr` que le dieron. No sabe ni le importa si es directo
   o relevado.
4. SRT cifra con la passphrase derivada de la PSK. SRTLA reparte y recupera
   pérdidas entre los caminos. El "botón Establecer Puente" del Master = confirmar
   la sesión SRT y fijar el `latency` buffer del bonding.

**División de responsabilidades (honesta):** el ICE/STUN/TURN vive en el plano de
control (Kotlin/Rust), NO en C++. C++ solo recibe fd + sockaddr y reparte bytes.
Así no reimplementamos la pila de red de Android ni la de WebRTC dentro del motor.

### Cambio de contrato necesario en la base existente

`SrtlaNative.addLink(handle, boundFd, kind)` evoluciona a llevar también el
endpoint remoto resuelto por ICE:

```kotlin
// antes:  addLink(handle, fd, kind)
// después: addLink(handle, fd, kind, remoteIp, remotePort)
```

y `setHubEndpoint` deja de ser global: cada enlace puede tener un remoto distinto
(uno directo, otro por TURN). Es el único ajuste estructural en C++/JNI; el resto
del `BondingEngine` no cambia.

## 7. Seguridad — resumen

- **WSS (TLS) obligatorio** para la señalización (Caddy + Let's Encrypt).
- **Media cifrado E2E** con SRT-AES; la PSK nunca toca el servidor.
- **TURN efímero** firmado por HMAC; caduca en minutos/horas.
- **coturn endurecido**: deniega relevar hacia rangos privados/loopback (anti-SSRF),
  cuotas por usuario y totales, sin CLI, sin TLS viejo.
- **Rendezvous sin estado y sin disco**: nada que robar en reposo; reinicio limpio.

## 8. Consumo de recursos (objetivo)

- Rendezvous: binario `opt-level=z`+LTO+strip, `MemoryMax=128M`, sin DB. Maneja
  miles de salas inactivas porque solo guarda Senders en un HashMap.
- coturn: solo entra en juego en NAT simétrico; el caso común (directo) no lo toca.
- El media NUNCA pasa por el Rendezvous: el cuello de botella de banda es TURN, y
  solo cuando es inevitable.
```
