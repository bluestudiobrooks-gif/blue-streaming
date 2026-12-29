// Espejo de los structs de Rust (serde). Mantener en sync con el backend.

export interface RoomCredentials {
  room: string;
  node_id: string;
  srt_url: string;
  qr_svg: string;
  expires_in_secs: number;
  /// Enlaces limpios de salida LOCAL para el productor (OBS/vMix). El Hub ya
  /// re-publica la ingesta del nodo en loopback, sin saltar a la nube.
  rtmp_local: string; // rtmp://127.0.0.1:1935/<room>
  srt_local: string; // srt://127.0.0.1:8890?streamid=read:<room> (latencia ultra baja)
  hls_local: string; // http://127.0.0.1:8888/<room>/index.m3u8 (monitor web)
}

/// Resultado de encender el motor de video.
export interface EngineInfo {
  /// IP que viaja en el QR directo; null si el equipo no tiene red.
  ingestHost: string | null;
  viaTailscale: boolean;
}

export type TunnelState =
  | "idle"
  | "gathering"
  | "listening"
  | "peerjoined"
  | "punching"
  | "connected"
  | "failed";

/// Foto del puente remoto (evento `tunnel://state`).
export interface TunnelSnapshot {
  state: TunnelState;
  room: string | null;
  deep_link: string | null;
  qr_svg: string | null;
  detail: string | null;
}

export const IDLE_TUNNEL: TunnelSnapshot = {
  state: "idle",
  room: null,
  deep_link: null,
  qr_svg: null,
  detail: null,
};

export interface HealthReport {
  mediamtx: boolean;
  cloudflared: boolean;
  tailscale: boolean;
  /// Telemetría de recursos del host (0-100). Alimenta el Resource Guardrail:
  /// el Supervisor mide CPU/RAM con `sysinfo` y deriva el ancho de banda en uso.
  cpuPercent: number;
  ramPercent: number;
  bandwidthPercent: number;
  /// Derivado en Rust: true si CUALQUIER recurso cruza el umbral del 85 %.
  /// La UI bloquea acciones nuevas (sala/destino) cuando esto es true.
  atCapacity: boolean;
}

/// Umbral del Escudo del Sistema: por encima, el Hub deja de aceptar carga.
export const CAPACITY_THRESHOLD = 85;

export type SourceState = "live" | "unstable" | "offline";

/// Tipo de enlace que reporta el nodo móvil (telemetría de retorno).
export type NetworkKind = "5g" | "starlink" | "lte" | "wifi" | "ethernet";

/// Tag Táctico (espejo de NodeMode en protocol.rs). Define cómo el panel pinta
/// la fuente y qué controles habilita:
///  - camera: la lente del propio teléfono encodea localmente → el operador
///    PUEDE inyectar bitrate/resolución/FPS y el nodo re-negocia su encoder.
///  - relay:  Field Relay (dumb-pipe) que retransmite hardware externo; la
///    inyección de formato puede NO aplicar si el dron/encoder no la soporta.
export type NodeMode = "camera" | "relay";

/// Firma de hardware libre que el nodo declara en el `hello` (deviceSignature).
/// Es texto abierto en el protocolo; estos son los valores que la UI reconoce
/// para elegir iconografía (cualquier otro cae en un ícono de puente genérico).
export type DeviceSignature =
  | "internal_lens"
  | "dji_drone"
  | "obsbot"
  | "field_relay"
  | string;

export interface Source {
  id: string;
  label: string;
  room: string;
  state: SourceState;
  /// Tag Táctico declarado por el nodo en el `hello`. Determina iconografía y si
  /// los controles de inyección de formato aplican (camera) o solo advierten (relay).
  mode: NodeMode;
  /// Firma del hardware tras la fuente (dji_drone / obsbot / internal_lens / …).
  deviceSignature: DeviceSignature;
  bitrateKbps: number;
  jitterMs: number;
  lossPerSec: number;
  tempC: number;
  /// Perillas del operador (Source Settings Panel).
  bitrateCapKbps: number | null;
  autopilotEnabled: boolean;
  /// Diagnóstico profundo: telemetría de retorno del dispositivo remoto.
  networkType: NetworkKind;
  latencyMs: number; // RTT del nodo al Hub
  /// Formato de video activo en la cámara remota.
  width: number;
  height: number;
  fps: number;
  /// Monitor de referencia (BAJA resolución/bitrate). null si no hay preview.
  previewUrl: string | null;
  /// Observabilidad de broadcast: niveles de audio de retorno (peak dBFS por
  /// canal, rango -60..0). null si la fuente no transporta audio.
  audioDb: { l: number; r: number } | null;
  /// Timecode de sincronización (HH:MM:SS:FF) leído del SRT/NTP del nodo.
  timecode: string;
  /// Desfase relativo al reloj maestro del Hub (ms). El director lo vigila para
  /// garantizar cortes limpios en OBS: ±0 = perfectamente sincronizado.
  driftMs: number;
}

/// Cambio de config que el Stream Manager envía al backend para una fuente.
export interface SourceConfigUpdate {
  room: string;
  bitrateCapKbps: number | null;
  autopilotEnabled: boolean;
}

/// Inyección de formato: fuerza resolución + FPS en la cámara remota.
export interface SourceFormatUpdate {
  room: string;
  width: number;
  height: number;
  fps: number;
}

/// Presets de formato que el operador puede forzar desde el panel.
export interface VideoFormat {
  label: string;
  width: number;
  height: number;
  fps: number;
}

export const VIDEO_FORMATS: VideoFormat[] = [
  { label: "1080p60", width: 1920, height: 1080, fps: 60 },
  { label: "1080p30", width: 1920, height: 1080, fps: 30 },
  { label: "720p60", width: 1280, height: 720, fps: 60 },
  { label: "720p30", width: 1280, height: 720, fps: 30 },
  { label: "480p30", width: 854, height: 480, fps: 30 },
];

/// Motor de Restream (Simulcast): destino RTMP al que el Hub empuja el programa.
export type RestreamPlatform = "youtube" | "facebook" | "twitch" | "custom";

export type RestreamStatus = "idle" | "connecting" | "pushing" | "retrying" | "error";

export interface RestreamTarget {
  id: string;
  platform: RestreamPlatform;
  label: string;
  /// Endpoint RTMP de ingesta de la plataforma (sin la llave).
  url: string;
  /// Stream Key del productor. NUNCA se muestra completa en la UI.
  streamKey: string;
  enabled: boolean;
  status: RestreamStatus;
}

/// Lo mínimo que el operador pega para dar de alta un destino.
export interface RestreamInput {
  platform: RestreamPlatform;
  streamKey: string;
  /// Solo para "custom": el RTMP base. Para plataformas conocidas lo infiere Rust.
  url?: string;
}

/// Estado del Módulo Master PGM (El Flujo Pro). OBS produce el programa y lo
/// devuelve al Hub por RTMP; el Hub lo multiplica (Fan-Out) a cada destino.
export interface ProgramStatus {
  pgmPath: string;
  /// Dónde publica OBS su salida final (Master PGM).
  pgmIngestUrl: string;
  /// ¿OBS está enviando realmente el programa?
  pgmConnected: boolean;
  /// Master arm del Fan-Out (GO LIVE).
  live: boolean;
  targets: RestreamTarget[];
}

export type WizardPhase =
  | "welcome"
  | "preparing"
  | "network"
  | "syncing"
  | "launchpad"
  | "ready";

/// Modo de operación elegido en el Launchpad (La Navaja Suiza). Define qué
/// secciones del Dashboard se montan, manteniendo la UI hiper-limpia.
///  - studio:   Flujo Completo (ingesta de campo + restream/Fan-Out).
///  - ingest:   Solo Router (recibe cámaras para un OBS local; sin restream).
///  - restream: Solo Distribuidor (recibe el PGM de OBS y lo empuja a redes).
export type Workflow = "studio" | "ingest" | "restream";
