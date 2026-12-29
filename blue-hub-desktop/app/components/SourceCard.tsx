"use client";

import { AnimatePresence, motion } from "framer-motion";
import { useEffect, useState } from "react";

import { useApp } from "../providers";
import { VIDEO_FORMATS, type Source } from "../lib/types";
import { HealthLight } from "./HealthLight";
import { ReferenceMonitor } from "./ReferenceMonitor";
import { VuMeter } from "./VuMeter";

const CAP_MIN = 800;
const CAP_MAX = 8000;

function Metric({ label, value, unit }: { label: string; value: string | number; unit?: string }) {
  return (
    <div className="flex flex-col">
      <span className="text-[10px] uppercase tracking-wide text-slate-500">{label}</span>
      <span className="font-mono text-sm text-slate-200">
        <motion.span
          key={String(value)}
          initial={{ opacity: 0.4, y: -3 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.25 }}
          className="inline-block"
        >
          {value}
        </motion.span>
        {unit && <span className="text-slate-500"> {unit}</span>}
      </span>
    </div>
  );
}

function Toggle({ on, onChange, disabled }: { on: boolean; onChange: (v: boolean) => void; disabled?: boolean }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={on}
      disabled={disabled}
      onClick={() => onChange(!on)}
      className={`relative h-5 w-9 rounded-full transition-colors disabled:opacity-40 ${
        on ? "bg-accent" : "bg-white/15"
      }`}
    >
      <motion.span
        layout
        transition={{ type: "spring", stiffness: 500, damping: 32 }}
        className="absolute top-0.5 h-4 w-4 rounded-full bg-white shadow"
        style={{ left: on ? "1.125rem" : "0.125rem" }}
      />
    </button>
  );
}

const BORDER: Record<Source["state"], string> = {
  live: "rgba(255,255,255,0.06)",
  unstable: "rgba(251,191,36,0.35)",
  offline: "rgba(255,255,255,0.06)",
};

const NET_LABEL: Record<Source["networkType"], string> = {
  "5g": "5G",
  starlink: "Starlink",
  lte: "LTE",
  wifi: "Wi-Fi",
  ethernet: "Ethernet",
};

/// Iconografía del Tag Táctico. Una cámara propia (internal_lens) lleva el ícono
/// de lente; un Field Relay lleva un puente/mochila y, si la firma lo precisa, el
/// glifo del hardware externo concreto (dron / OBSBOT). Cualquier firma
/// desconocida en modo relay cae en el puente genérico.
type DeviceGlyph = "lens" | "bridge" | "drone" | "ptz";

function DeviceIcon({ glyph, className }: { glyph: DeviceGlyph; className?: string }) {
  const common = { width: 14, height: 14, viewBox: "0 0 16 16", fill: "none", className };
  switch (glyph) {
    case "drone":
      return (
        <svg {...common}>
          <circle cx="3.5" cy="3.5" r="2" stroke="currentColor" strokeWidth="1.2" />
          <circle cx="12.5" cy="3.5" r="2" stroke="currentColor" strokeWidth="1.2" />
          <circle cx="3.5" cy="12.5" r="2" stroke="currentColor" strokeWidth="1.2" />
          <circle cx="12.5" cy="12.5" r="2" stroke="currentColor" strokeWidth="1.2" />
          <rect x="6" y="6" width="4" height="4" rx="1" stroke="currentColor" strokeWidth="1.2" />
          <path d="M5 5 3.5 3.5M11 5l1.5-1.5M5 11l-1.5 1.5M11 11l1.5 1.5" stroke="currentColor" strokeWidth="1.2" />
        </svg>
      );
    case "lens":
      return (
        <svg {...common}>
          <circle cx="8" cy="8" r="5.5" stroke="currentColor" strokeWidth="1.2" />
          <circle cx="8" cy="8" r="2.3" stroke="currentColor" strokeWidth="1.2" />
        </svg>
      );
    case "ptz":
      return (
        <svg {...common}>
          <rect x="2.5" y="5" width="8" height="6" rx="1.2" stroke="currentColor" strokeWidth="1.2" />
          <path d="M10.5 7l3-1.5v5L10.5 9" stroke="currentColor" strokeWidth="1.2" strokeLinejoin="round" />
        </svg>
      );
    default: // bridge / mochila (relay genérico)
      return (
        <svg {...common}>
          <path d="M1.5 11V8a3 3 0 0 1 3-3M14.5 11V8a3 3 0 0 0-3-3" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" />
          <rect x="1" y="11" width="3" height="3.5" rx="0.7" stroke="currentColor" strokeWidth="1.2" />
          <rect x="12" y="11" width="3" height="3.5" rx="0.7" stroke="currentColor" strokeWidth="1.2" />
          <path d="M4.5 5h7" stroke="currentColor" strokeWidth="1.2" strokeLinecap="round" />
        </svg>
      );
  }
}

interface DeviceMeta {
  glyph: DeviceGlyph;
  label: string;
}

function deviceMeta(source: Source): DeviceMeta {
  if (source.mode === "camera") {
    return { glyph: "lens", label: "Cámara propia" };
  }
  // Relay: la firma elige el glifo del hardware puenteado.
  switch (source.deviceSignature) {
    case "dji_drone":
      return { glyph: "drone", label: "Dron · Relay" };
    case "obsbot":
      return { glyph: "ptz", label: "OBSBOT · Relay" };
    default:
      return { glyph: "bridge", label: "Field Relay" };
  }
}

/// Umbrales de diagnóstico: el operador ve de un vistazo qué métrica está mal.
function tone(value: number, warn: number, bad: number): string {
  if (value >= bad) return "text-rose-300";
  if (value >= warn) return "text-amber-300";
  return "text-emerald-300";
}

/// Color del drift: ±0 perfecto, hasta ±5 ms limpio, hasta ±20 ms tolerable.
function driftTone(ms: number): string {
  const a = Math.abs(ms);
  if (a > 20) return "text-rose-300";
  if (a > 5) return "text-amber-300";
  return "text-emerald-300";
}

/// Monitor de sincronización: timecode + desfase relativo al reloj del Hub.
/// El director técnico lo vigila para garantizar cortes limpios en OBS.
function SyncMonitor({ timecode, driftMs }: { timecode: string; driftMs: number }) {
  const sign = driftMs > 0 ? "+" : "";
  return (
    <div className="flex items-center justify-between rounded-lg bg-ink-900/40 px-2.5 py-1.5">
      <div className="flex items-center gap-1.5">
        <span className="text-[9px] uppercase tracking-wide text-slate-500">TC</span>
        <span className="font-mono text-xs tabular-nums text-slate-200">{timecode}</span>
      </div>
      <div className="flex items-center gap-1.5">
        <span className="text-[9px] uppercase tracking-wide text-slate-500">Drift</span>
        <span className={`font-mono text-xs tabular-nums ${driftTone(driftMs)}`}>
          {sign}
          {driftMs} ms
        </span>
      </div>
    </div>
  );
}

function Diag({ label, value, unit, color }: { label: string; value: string | number; unit?: string; color: string }) {
  return (
    <div className="flex items-center justify-between rounded-lg bg-ink-900/60 px-2.5 py-1.5">
      <span className="text-[10px] uppercase tracking-wide text-slate-500">{label}</span>
      <span className={`font-mono text-xs ${color}`}>
        {value}
        {unit && <span className="text-slate-500"> {unit}</span>}
      </span>
    </div>
  );
}

export function SourceCard({ source }: { source: Source }) {
  const { backend } = useApp();
  const offline = source.state === "offline";

  const [open, setOpen] = useState(false);
  const [preview, setPreview] = useState(false);
  const [autopilot, setAutopilot] = useState(source.autopilotEnabled);
  const [cap, setCap] = useState<number>(source.bitrateCapKbps ?? CAP_MAX);
  const [kicking, setKicking] = useState(false);

  // Mantén las perillas en sync si el backend reporta un cambio externo.
  useEffect(() => setAutopilot(source.autopilotEnabled), [source.autopilotEnabled]);
  useEffect(() => setCap(source.bitrateCapKbps ?? CAP_MAX), [source.bitrateCapKbps]);

  const capped = cap < CAP_MAX;
  const activeFmt = `${source.height}p${source.fps}`;
  const meta = deviceMeta(source);
  const isRelay = source.mode === "relay";

  function push(next: { autopilot?: boolean; cap?: number }) {
    const a = next.autopilot ?? autopilot;
    const c = next.cap ?? cap;
    void backend.updateSourceConfig({
      room: source.room,
      autopilotEnabled: a,
      bitrateCapKbps: c >= CAP_MAX ? null : c,
    });
  }

  function forceFormat(w: number, h: number, fps: number) {
    void backend.setSourceFormat({ room: source.room, width: w, height: h, fps });
  }

  async function kick() {
    setKicking(true);
    try {
      await backend.kickSource(source.room);
    } finally {
      setKicking(false);
    }
  }

  return (
    <motion.div
      layout
      initial={{ opacity: 0, y: 16, scale: 0.97 }}
      animate={{ opacity: offline ? 0.65 : 1, y: 0, scale: 1, borderColor: BORDER[source.state] }}
      exit={{ opacity: 0, y: -12, scale: 0.97 }}
      transition={{ type: "spring", stiffness: 260, damping: 26 }}
      className="overflow-hidden rounded-2xl border bg-ink-800/60 p-4 backdrop-blur"
    >
      {/* Cabecera: clic para abrir el control granular. */}
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="mb-3 flex w-full items-start justify-between gap-3 text-left"
      >
        <div className="min-w-0">
          <h3 className="truncate text-sm font-medium text-slate-100">{source.label}</h3>
          <div className="mt-0.5 flex items-center gap-1.5">
            <span
              className={`inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] ${
                isRelay ? "bg-fuchsia-500/15 text-fuchsia-300" : "bg-sky-500/15 text-sky-300"
              }`}
              title={isRelay ? "Puente de hardware externo (dumb-pipe)" : "Encoder local del nodo"}
            >
              <DeviceIcon glyph={meta.glyph} />
              {meta.label}
            </span>
            <span className="font-mono text-[11px] text-slate-500">{source.room}</span>
          </div>
        </div>
        <div className="flex shrink-0 items-center gap-2">
          <HealthLight state={source.state} />
          <motion.span animate={{ rotate: open ? 180 : 0 }} className="text-slate-500">
            <svg width="12" height="12" viewBox="0 0 12 12" fill="none">
              <path d="M2.5 4.5L6 8l3.5-3.5" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
            </svg>
          </motion.span>
        </div>
      </button>

      <div className="grid grid-cols-4 gap-3">
        <Metric label="Bitrate" value={offline ? "—" : (source.bitrateKbps / 1000).toFixed(1)} unit={offline ? "" : "Mbps"} />
        <Metric label="Jitter" value={offline ? "—" : source.jitterMs} unit={offline ? "" : "ms"} />
        <Metric label="Loss/s" value={offline ? "—" : source.lossPerSec} />
        <Metric label="Temp" value={offline ? "—" : source.tempC} unit={offline ? "" : "°C"} />
      </div>

      {/* Observabilidad de broadcast (siempre visible): sincronización + audio.
          El director valida TC/drift y niveles ANTES de enviar a OBS. */}
      {!offline && (
        <div className="mt-3 grid grid-cols-1 gap-2 sm:grid-cols-2">
          <SyncMonitor timecode={source.timecode} driftMs={source.driftMs} />
          <VuMeter audio={source.audioDb} />
        </div>
      )}

      {/* Indicadores de control activo siempre visibles (estado de un vistazo). */}
      <div className="mt-3 flex flex-wrap items-center gap-2 text-[10px]">
        <span className={`rounded px-1.5 py-0.5 ${autopilot ? "bg-accent/15 text-accent-soft" : "bg-white/5 text-slate-400"}`}>
          {autopilot ? "Autopiloto" : "Manual"}
        </span>
        {capped && (
          <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-amber-300">
            Tope {(cap / 1000).toFixed(1)} Mbps
          </span>
        )}
        {!offline && (
          <span className="rounded bg-white/5 px-1.5 py-0.5 text-slate-400">{activeFmt}</span>
        )}
        {/* Conmutador del Monitor de Referencia. */}
        <button
          type="button"
          onClick={() => setPreview((v) => !v)}
          className={`ml-auto rounded px-1.5 py-0.5 transition ${
            preview ? "bg-accent/20 text-accent-soft" : "bg-white/5 text-slate-400 hover:bg-white/10"
          }`}
        >
          {preview ? "Ocultar monitor" : "Monitor"}
        </button>
      </div>

      {/* Monitor de referencia + Diagnóstico profundo. */}
      <AnimatePresence initial={false}>
        {preview && (
          <motion.div
            key="monitor"
            initial={{ height: 0, opacity: 0 }}
            animate={{ height: "auto", opacity: 1 }}
            exit={{ height: 0, opacity: 0 }}
            transition={{ duration: 0.3, ease: [0.22, 1, 0.36, 1] }}
            className="overflow-hidden"
          >
            <div className="mt-3 space-y-2">
              <ReferenceMonitor source={source} />
              {/* Panel de Diagnóstico Profundo: por qué la señal falla. */}
              <div className="grid grid-cols-2 gap-2">
                <Diag
                  label="Packet Loss"
                  value={offline ? "—" : source.lossPerSec}
                  unit={offline ? "" : "/s"}
                  color={offline ? "text-slate-500" : tone(source.lossPerSec, 20, 60)}
                />
                <Diag
                  label="Latencia"
                  value={offline ? "—" : source.latencyMs}
                  unit={offline ? "" : "ms"}
                  color={offline ? "text-slate-500" : tone(source.latencyMs, 80, 150)}
                />
                <Diag
                  label="Jitter"
                  value={offline ? "—" : source.jitterMs}
                  unit={offline ? "" : "ms"}
                  color={offline ? "text-slate-500" : tone(source.jitterMs, 30, 60)}
                />
                <Diag
                  label="Temp"
                  value={offline ? "—" : source.tempC}
                  unit={offline ? "" : "°C"}
                  color={offline ? "text-slate-500" : tone(source.tempC, 75, 85)}
                />
                <Diag
                  label="Red"
                  value={NET_LABEL[source.networkType]}
                  color="text-sky-300"
                />
                <Diag
                  label="Formato"
                  value={offline ? "—" : activeFmt}
                  color="text-slate-300"
                />
              </div>
            </div>
          </motion.div>
        )}
      </AnimatePresence>

      {/* Panel de configuración granular (Source Settings Panel). */}
      <AnimatePresence initial={false}>
        {open && (
          <motion.div
            key="panel"
            initial={{ height: 0, opacity: 0 }}
            animate={{ height: "auto", opacity: 1 }}
            exit={{ height: 0, opacity: 0 }}
            transition={{ duration: 0.3, ease: [0.22, 1, 0.36, 1] }}
            className="overflow-hidden"
          >
            <div className="mt-4 space-y-4 border-t border-white/5 pt-4">
              {/* Inyección de formato: fuerza resolución + FPS en la cámara. */}
              <div>
                <div className="mb-1.5 flex items-center justify-between">
                  <span className="text-[11px] font-medium text-slate-300">Resolución / FPS remotos</span>
                  <span className="font-mono text-[11px] text-slate-400">{activeFmt}</span>
                </div>
                {/* En modo relay el Hub solo encamina bytes: el hardware externo
                    (dron/encoder) puede ignorar la inyección de formato. Avisamos
                    al operador y marcamos los botones como "mejor esfuerzo". */}
                {isRelay && (
                  <div className="mb-2 flex items-start gap-1.5 rounded-lg border border-amber-500/25 bg-amber-500/10 px-2 py-1.5">
                    <svg width="13" height="13" viewBox="0 0 16 16" fill="none" className="mt-0.5 shrink-0 text-amber-300">
                      <path d="M8 1.5l6.5 11.5h-13L8 1.5z" stroke="currentColor" strokeWidth="1.2" strokeLinejoin="round" />
                      <path d="M8 6.5v3M8 11.3v.2" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" />
                    </svg>
                    <p className="text-[10px] leading-snug text-amber-200/90">
                      Fuente en <b>relay</b>: el formato lo fija el hardware externo. La
                      inyección viaja como sugerencia y puede no aplicarse.
                    </p>
                  </div>
                )}
                <div className="flex flex-wrap gap-1.5">
                  {VIDEO_FORMATS.map((f) => {
                    const active = f.height === source.height && f.fps === source.fps;
                    return (
                      <button
                        key={f.label}
                        type="button"
                        disabled={offline}
                        onClick={() => forceFormat(f.width, f.height, f.fps)}
                        className={`rounded-md px-2 py-1 font-mono text-[11px] transition disabled:opacity-40 ${
                          active
                            ? "bg-accent text-white"
                            : isRelay
                              ? "bg-white/5 text-slate-400 hover:bg-white/10"
                              : "bg-white/5 text-slate-300 hover:bg-white/10"
                        }`}
                      >
                        {f.label}
                      </button>
                    );
                  })}
                </div>
                <p className="mt-1 text-[10px] text-slate-500">
                  {isRelay
                    ? "El nodo retransmite tal cual; el encoder vive en el dispositivo de campo."
                    : "Orden de retorno al dispositivo: re-negocia el encoder en vivo."}
                </p>
              </div>

              {/* Tope de bitrate máximo */}
              <div>
                <div className="mb-1.5 flex items-center justify-between">
                  <span className="text-[11px] font-medium text-slate-300">Tope de bitrate</span>
                  <span className="font-mono text-[11px] text-slate-400">
                    {capped ? `${(cap / 1000).toFixed(1)} Mbps` : "Sin tope"}
                  </span>
                </div>
                <input
                  type="range"
                  min={CAP_MIN}
                  max={CAP_MAX}
                  step={100}
                  value={cap}
                  disabled={offline}
                  onChange={(e) => setCap(Number(e.target.value))}
                  onPointerUp={() => push({ cap })}
                  onKeyUp={() => push({ cap })}
                  className="w-full disabled:opacity-40"
                  style={{ accentColor: capped ? "#fbbf24" : "#3b82f6" }}
                />
                <div className="mt-1 flex justify-between text-[9px] text-slate-600">
                  <span>0.8 Mbps</span>
                  <span>8.0 Mbps (libre)</span>
                </div>
              </div>

              {/* Autopiloto individual */}
              <div className="flex items-center justify-between">
                <div>
                  <span className="text-[11px] font-medium text-slate-300">Piloto automático</span>
                  <p className="text-[10px] text-slate-500">
                    {autopilot ? "Rust ajusta la calidad ante pérdida de red." : "Control manual total del operador."}
                  </p>
                </div>
                <Toggle
                  on={autopilot}
                  disabled={offline}
                  onChange={(v) => {
                    setAutopilot(v);
                    push({ autopilot: v });
                  }}
                />
              </div>

              {/* Palanca de emergencia */}
              <button
                type="button"
                onClick={kick}
                disabled={offline || kicking}
                className="w-full rounded-lg border border-rose-500/30 bg-rose-500/10 py-2 text-xs font-medium text-rose-300 transition hover:bg-rose-500/20 disabled:opacity-40"
              >
                {offline ? "Fuente desconectada" : kicking ? "Expulsando…" : "Drop Stream / Kick"}
              </button>
            </div>
          </motion.div>
        )}
      </AnimatePresence>
    </motion.div>
  );
}
