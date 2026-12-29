import QRCode from "qrcode";

import type { Backend } from "./backend";
import { IDLE_TUNNEL } from "./types";
import type {
  HealthReport,
  ProgramStatus,
  RestreamInput,
  RestreamPlatform,
  RestreamStatus,
  RestreamTarget,
  RoomCredentials,
  Source,
  TunnelSnapshot,
} from "./types";

/// Adaptador DEMO. TODO el dato sintético vive AQUÍ y solo aquí, para que el
/// adaptador de producción quede limpio. Se activa con el toggle de Demo Mode.

const DEMO_HOST = "100.92.14.3";

// Estado MUTABLE: las perillas del operador deben persistir entre polls.
const demoSources: Source[] = [
  {
    id: "cam-1",
    label: "OBSBOT Tail Air — Principal",
    room: "room_a1b2c3d4",
    state: "live",
    mode: "relay",
    deviceSignature: "obsbot",
    bitrateKbps: 5800,
    jitterMs: 12,
    lossPerSec: 0,
    tempC: 64,
    bitrateCapKbps: null,
    autopilotEnabled: true,
    networkType: "5g",
    latencyMs: 38,
    width: 1920,
    height: 1080,
    fps: 60,
    previewUrl: null,
    audioDb: { l: -14, r: -16 },
    timecode: "00:00:00:00",
    driftMs: 2,
  },
  {
    id: "cam-2",
    label: "Dron — Aérea",
    room: "room_e5f6a7b8",
    state: "unstable",
    mode: "relay",
    deviceSignature: "dji_drone",
    bitrateKbps: 2600,
    jitterMs: 48,
    lossPerSec: 70,
    tempC: 71,
    bitrateCapKbps: null,
    autopilotEnabled: true,
    networkType: "starlink",
    latencyMs: 96,
    width: 1280,
    height: 720,
    fps: 60,
    previewUrl: null,
    audioDb: { l: -22, r: -9 },
    timecode: "00:00:00:00",
    driftMs: 18,
  },
  {
    id: "cam-3",
    label: "PTZ — Escenario",
    room: "room_99c0d1e2",
    state: "offline",
    mode: "camera",
    deviceSignature: "internal_lens",
    bitrateKbps: 0,
    jitterMs: 0,
    lossPerSec: 0,
    tempC: 0,
    bitrateCapKbps: null,
    autopilotEnabled: true,
    networkType: "ethernet",
    latencyMs: 0,
    width: 1920,
    height: 1080,
    fps: 30,
    previewUrl: null,
    audioDb: null,
    timecode: "00:00:00:00",
    driftMs: 0,
  },
];

// ── Simulador de Nodo Móvil (el celular estabilizador) ─────────────────────
/// Demuestra que el Hub DOMINA dispositivos externos: el panel inyecta un nodo
/// remoto cuya calidad de red controla el usuario. Al conectarlo o degradar su
/// enlace, la fuente entra/sale del array vivo → el poll de 2 s propaga el
/// cambio al semáforo, a la topología 3D y al Escudo de Recursos en tiempo real.
export type NodeSimQuality = "good" | "bad";

interface NodeSimState {
  connected: boolean;
  quality: NodeSimQuality;
  room: string;
}

const nodeSim: NodeSimState = { connected: false, quality: "good", room: "room_a1b2c3d4" };

/// Construye (o re-perfila) la fuente del nodo simulado según la calidad de red.
function buildSimSource(): Source {
  const good = nodeSim.quality === "good";
  return {
    id: "node-sim",
    label: "Nodo Móvil (Simulador)",
    room: nodeSim.room,
    state: good ? "live" : "unstable",
    mode: "relay",
    deviceSignature: "field_relay",
    bitrateKbps: good ? 6200 : 1700,
    jitterMs: good ? 9 : 78,
    lossPerSec: good ? 0 : 130,
    tempC: good ? 41 : 58,
    bitrateCapKbps: null,
    autopilotEnabled: true,
    networkType: good ? "5g" : "lte",
    latencyMs: good ? 28 : 165,
    width: 1920,
    height: 1080,
    fps: good ? 60 : 30,
    previewUrl: null,
    audioDb: good ? { l: -15, r: -15 } : { l: -28, r: -31 },
    timecode: "00:00:00:00",
    driftMs: good ? 3 : 42,
  };
}

/// Refleja el estado del simulador dentro del array de fuentes vivas, de modo
/// que `listSources` y `resourceLoad` lo recojan sin lógica especial aguas abajo.
function syncSimSource() {
  const i = demoSources.findIndex((s) => s.id === "node-sim");
  if (nodeSim.connected) {
    const src = buildSimSource();
    if (i >= 0) demoSources[i] = src;
    else demoSources.push(src);
  } else if (i >= 0) {
    demoSources.splice(i, 1);
  }
}

export function nodeSimConnect(connected: boolean) {
  nodeSim.connected = connected;
  syncSimSource();
}

export function nodeSimSetQuality(quality: NodeSimQuality) {
  nodeSim.quality = quality;
  syncSimSource();
}

export function getNodeSimState(): NodeSimState {
  return { ...nodeSim };
}

// Módulo Master PGM (El Flujo Pro). Estado mutable, simulado.
const PGM_PATH = "pgm";
const demoTargets: RestreamTarget[] = [];
// En demo asumimos que OBS ya devuelve el programa al Hub (PGM conectado).
let demoLive = false;

/// Estado derivado de cada destino según el master live y su toggle.
function targetStatus(enabled: boolean): RestreamStatus {
  if (!demoLive || !enabled) return "idle";
  return "pushing";
}

const PLATFORM_INGEST: Record<RestreamPlatform, { label: string; url: string }> = {
  youtube: { label: "YouTube Live", url: "rtmp://a.rtmp.youtube.com/live2" },
  facebook: { label: "Facebook Live", url: "rtmps://live-api-s.facebook.com:443/rtmp" },
  twitch: { label: "Twitch", url: "rtmp://live.twitch.tv/app" },
  custom: { label: "RTMP personalizado", url: "" },
};

function fakeKey(): string {
  return Array.from({ length: 32 }, () =>
    Math.floor(Math.random() * 16).toString(16)
  ).join("");
}

// ── Observabilidad de broadcast (sincronización + audio) ───────────────────
const DEMO_EPOCH = Date.now();

/// Timecode HH:MM:SS:FF derivado del reloj de pared y los fps de la fuente.
/// En producción lo emite el nodo (SRT timecode / NTP); aquí lo simulamos.
function frameTimecode(fps: number, driftMs: number): string {
  const elapsed = Date.now() - DEMO_EPOCH + driftMs;
  const totalFrames = Math.floor((elapsed / 1000) * fps);
  const ff = totalFrames % fps;
  const totalSecs = Math.floor(elapsed / 1000);
  const ss = totalSecs % 60;
  const mm = Math.floor(totalSecs / 60) % 60;
  const hh = Math.floor(totalSecs / 3600);
  const p = (n: number) => String(n).padStart(2, "0");
  return `${p(hh)}:${p(mm)}:${p(ss)}:${p(ff)}`;
}

/// Peak dBFS con caída/variación natural alrededor de un nivel base.
function jitterDb(base: number): number {
  const v = base + (Math.random() - 0.45) * 6;
  return Math.max(-60, Math.min(0, Math.round(v)));
}

// ── Gestión dinámica de recursos (El Escudo del Sistema) ───────────────────
/// Modelo honesto: el host se carga al ingerir fuentes y al multiplicar el
/// Fan-Out. Cada destino activo consume CPU (remux) y ancho de banda de subida.
/// Así el Resource Guardrail es DEMOSTRABLE: añade destinos y verás subir la
/// carga hasta bloquear acciones nuevas al cruzar el 85 %.
function resourceLoad(): { cpu: number; ram: number; bw: number } {
  const liveSources = demoSources.filter((s) => s.state !== "offline").length;
  const activeTargets = demoLive
    ? demoTargets.filter((t) => t.enabled).length
    : 0;
  const jit = () => (Math.random() - 0.5) * 4;
  const clamp = (n: number) => Math.max(3, Math.min(99, Math.round(n)));
  const cpu = clamp(28 + liveSources * 7 + activeTargets * 11 + jit());
  const ram = clamp(36 + liveSources * 4 + activeTargets * 5 + jit());
  const bw = clamp(14 + liveSources * 9 + activeTargets * 19 + jit());
  return { cpu, ram, bw };
}

function demoHealth(): HealthReport {
  const { cpu, ram, bw } = resourceLoad();
  return {
    mediamtx: true,
    cloudflared: true,
    tailscale: true,
    cpuPercent: cpu,
    ramPercent: ram,
    bandwidthPercent: bw,
    atCapacity: cpu >= 85 || ram >= 85 || bw >= 85,
  };
}

// ── Puente remoto simulado ─────────────────────────────────────────────────
let demoTunnel: TunnelSnapshot = IDLE_TUNNEL;
let tunnelTimers: ReturnType<typeof setTimeout>[] = [];
const tunnelListeners = new Set<(t: TunnelSnapshot) => void>();

function setDemoTunnel(patch: Partial<TunnelSnapshot>) {
  demoTunnel = { ...demoTunnel, ...patch };
  tunnelListeners.forEach((cb) => cb(demoTunnel));
}

export const demoBackend: Backend = {
  kind: "demo",

  startEngine: async () => ({ ingestHost: DEMO_HOST, viaTailscale: true }),

  openTunnel: async () => {
    const room = "DEMO42";
    const deep_link = `bluehub://puente.ejemplo.com/${room}?psk=${fakeKey()}${fakeKey()}`;
    const qr_svg = await QRCode.toString(deep_link, {
      type: "svg",
      margin: 1,
      color: { dark: "#0b1320", light: "#ffffff" },
    });
    setDemoTunnel({ state: "listening", room, deep_link, qr_svg, detail: "escanea el QR con el Nodo" });
    tunnelTimers = [
      setTimeout(() => setDemoTunnel({ state: "punching", detail: "2 candidatos remotos" }), 3000),
      setTimeout(() => setDemoTunnel({ state: "connected", detail: "camino directo (simulado)" }), 5000),
    ];
  },

  closeTunnel: async () => {
    tunnelTimers.forEach(clearTimeout);
    setDemoTunnel(IDLE_TUNNEL);
  },

  subscribeTunnel: (cb) => {
    tunnelListeners.add(cb);
    cb(demoTunnel);
    return () => tunnelListeners.delete(cb);
  },

  createRoom: async (nodeId = "node_demo_01"): Promise<RoomCredentials> => {
    const room = "room_" + Math.random().toString(16).slice(2, 10).padEnd(8, "0");
    const key = fakeKey();
    const srt_url = `srt://${DEMO_HOST}:8890?streamid=publish:${room}:${nodeId}:${key}`;
    // En demo NO hay backend Rust; generamos el QR como SVG en el cliente con
    // la lib ligera `qrcode`. Misma forma (SVG) que devuelve producción.
    const qr_svg = await QRCode.toString(srt_url, {
      type: "svg",
      margin: 1,
      color: { dark: "#0b1320", light: "#ffffff" },
    });
    return {
      room,
      node_id: nodeId,
      srt_url,
      qr_svg,
      expires_in_secs: 7200,
      // Enlaces de salida local que el Hub re-publica en loopback.
      rtmp_local: `rtmp://127.0.0.1:1935/${room}`,
      srt_local: `srt://127.0.0.1:8890?streamid=read:${room}`,
      hls_local: `http://127.0.0.1:8888/${room}/index.m3u8`,
    };
  },

  getHealth: async (): Promise<HealthReport> => demoHealth(),

  // En demo no hay backend que empuje: simulamos el push con un latido local.
  // Recalculamos la carga en cada tick para que el Resource Guardrail reaccione
  // en vivo a cuántas fuentes/destinos están activos.
  subscribeHealth: (cb): (() => void) => {
    cb(demoHealth());
    const id = setInterval(() => cb(demoHealth()), 2000);
    return () => clearInterval(id);
  },

  // Jitter/loss con pequeña variación para que el semáforo se sienta vivo.
  // Respetamos el tope manual: el bitrate efectivo nunca supera el cap.
  listSources: async (): Promise<Source[]> =>
    demoSources.map((s) => {
      if (s.state === "offline") return { ...s };
      const ceil = s.bitrateCapKbps ?? Infinity;
      const liveBitrate = Math.min(s.bitrateKbps, ceil);
      return {
        ...s,
        bitrateKbps: liveBitrate,
        jitterMs: Math.max(4, s.jitterMs + Math.round((Math.random() - 0.5) * 8)),
        lossPerSec: Math.max(0, s.lossPerSec + Math.round((Math.random() - 0.5) * 20)),
        latencyMs: Math.max(8, s.latencyMs + Math.round((Math.random() - 0.5) * 14)),
        tempC: Math.max(40, s.tempC + Math.round((Math.random() - 0.5) * 3)),
        // Audio de retorno: VU vivo alrededor del nivel base de la fuente.
        audioDb: s.audioDb
          ? { l: jitterDb(s.audioDb.l), r: jitterDb(s.audioDb.r) }
          : null,
        // Timecode avanzando + drift con micro-variación (el director vigila esto).
        timecode: frameTimecode(s.fps, s.driftMs),
        driftMs: s.driftMs + Math.round((Math.random() - 0.5) * 2),
      };
    }),

  // Aplica las perillas del operador sobre el estado simulado.
  updateSourceConfig: async (cfg): Promise<void> => {
    const s = demoSources.find((x) => x.room === cfg.room);
    if (!s) return;
    s.autopilotEnabled = cfg.autopilotEnabled;
    s.bitrateCapKbps = cfg.bitrateCapKbps;
  },

  // Inyección de formato: la cámara remota cambia de resolución/FPS en vivo.
  setSourceFormat: async (cfg): Promise<void> => {
    const s = demoSources.find((x) => x.room === cfg.room);
    if (!s) return;
    s.width = cfg.width;
    s.height = cfg.height;
    s.fps = cfg.fps;
    // El bitrate base "ideal" escala con el área×fps (simulación honesta).
    const ref = (cfg.width * cfg.height * cfg.fps) / (1920 * 1080 * 60);
    s.bitrateKbps = Math.round(5800 * ref);
  },

  // Drop Stream / Kick: la fuente cae a "sin señal" como en producción.
  kickSource: async (room): Promise<boolean> => {
    const s = demoSources.find((x) => x.room === room);
    if (!s) return false;
    s.state = "offline";
    s.bitrateKbps = 0;
    s.jitterMs = 0;
    s.lossPerSec = 0;
    s.tempC = 0;
    s.latencyMs = 0;
    return true;
  },

  // ── Motor de Fan-Out (El Flujo Pro) ───────────────────────────────────────
  getProgramStatus: async (): Promise<ProgramStatus> => ({
    pgmPath: PGM_PATH,
    pgmIngestUrl: `rtmp://127.0.0.1:1935/${PGM_PATH}`,
    pgmConnected: true, // demo: OBS ya devuelve el programa al Hub
    live: demoLive,
    targets: demoTargets.map((t) => ({ ...t, status: targetStatus(t.enabled) })),
  }),

  restreamGoLive: async (live: boolean): Promise<void> => {
    demoLive = live;
  },

  addRestreamTarget: async (input: RestreamInput): Promise<RestreamTarget> => {
    const meta = PLATFORM_INGEST[input.platform];
    const target: RestreamTarget = {
      id: "rt_" + Math.random().toString(16).slice(2, 8),
      platform: input.platform,
      label: meta.label,
      url: input.url || meta.url,
      streamKey: input.streamKey,
      enabled: true,
      status: "idle",
    };
    target.status = targetStatus(target.enabled);
    demoTargets.push(target);
    return { ...target };
  },

  removeRestreamTarget: async (id: string): Promise<void> => {
    const i = demoTargets.findIndex((t) => t.id === id);
    if (i >= 0) demoTargets.splice(i, 1);
  },

  toggleRestreamTarget: async (id: string, enabled: boolean): Promise<void> => {
    const t = demoTargets.find((x) => x.id === id);
    if (!t) return;
    t.enabled = enabled;
    t.status = targetStatus(enabled);
  },
};
