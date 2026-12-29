# PLANTILLA — el Supervisor Rust la rellena en cada arranque.
# El usuario final nunca la ve ni la edita. ${...} = inyección dinámica.

logLevel: info
logDestinations: [stdout]

# API local: la consume el Autopiloto de Degradación (lee stats SRT).
api: yes
apiAddress: 127.0.0.1:9997

metrics: yes
metricsAddress: 127.0.0.1:9998

# Auth delegada al control plane Axum embebido (valida llaves efímeras).
authMethod: http
authHTTPAddress: ${AUTH_HTTP_ADDRESS}
authHTTPExclude:
  - action: api
  - action: metrics

# Ingesta SRT. Publicar exige la llave de la sala (o la passphrase del túnel);
# leer solo se permite desde esta máquina (ver auth_hook.rs).
srt: yes
srtAddress: ${SRT_ADDRESS}

rtmp: yes
rtmpAddress: 127.0.0.1:1935

# LL-HLS para el panel; cloudflared lo publica al exterior.
hls: yes
hlsVariant: lowLatency
hlsAddress: 127.0.0.1:8888
webrtc: no
rtsp: no

pathDefaults:
  runOnReady: >
    curl -s -m 2 -X POST http://127.0.0.1:9090/internal/event
    -H 'content-type: application/json'
    -d '{"event":"ready","path":"$MTX_PATH","srtId":"$MTX_SRT_STREAM_ID"}'
  runOnReadyRestart: no
  runOnNotReady: >
    curl -s -m 2 -X POST http://127.0.0.1:9090/internal/event
    -H 'content-type: application/json'
    -d '{"event":"notReady","path":"$MTX_PATH"}'

paths:
  "~^room_[a-z0-9]{8}$":
    source: publisher
  # Master PGM: OBS devuelve aquí el programa final por RTMP en loopback.
  pgm:
    source: publisher
