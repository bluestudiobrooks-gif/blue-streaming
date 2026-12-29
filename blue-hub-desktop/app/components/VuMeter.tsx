"use client";

import { motion } from "framer-motion";

/// Vúmetro de broadcast: rango -60 dB → 0 dB con zona verde/ámbar/roja.
/// El director comprueba el audio de retorno ANTES de mandar la fuente a OBS.

const DB_MIN = -60;
const DB_MAX = 0;

/// Normaliza dBFS a 0..1 para el ancho de la barra.
function norm(db: number): number {
  const clamped = Math.max(DB_MIN, Math.min(DB_MAX, db));
  return (clamped - DB_MIN) / (DB_MAX - DB_MIN);
}

/// Color del pico según headroom: verde sano, ámbar caliente, rojo clip.
function peakColor(db: number): string {
  if (db >= -3) return "#fb7185"; // riesgo de clip
  if (db >= -12) return "#fbbf24"; // caliente
  return "#34d399"; // sano
}

function Channel({ label, db }: { label: string; db: number }) {
  const pct = norm(db) * 100;
  return (
    <div className="flex items-center gap-1.5">
      <span className="w-2 shrink-0 text-[9px] font-medium text-slate-500">{label}</span>
      <div className="relative h-1.5 flex-1 overflow-hidden rounded-full bg-ink-900">
        {/* Gradiente de fondo (verde→ámbar→rojo) revelado por la barra. */}
        <motion.div
          className="absolute inset-y-0 left-0 rounded-full"
          style={{
            background:
              "linear-gradient(90deg,#34d399 0%,#34d399 60%,#fbbf24 80%,#fb7185 100%)",
            width: "100%",
            clipPath: `inset(0 ${100 - pct}% 0 0)`,
          }}
          animate={{ clipPath: `inset(0 ${100 - pct}% 0 0)` }}
          transition={{ duration: 0.12, ease: "linear" }}
        />
        {/* Marcador de pico. */}
        <motion.span
          className="absolute top-0 h-full w-0.5"
          style={{ backgroundColor: peakColor(db) }}
          animate={{ left: `${pct}%` }}
          transition={{ duration: 0.12, ease: "linear" }}
        />
      </div>
      <span className="w-8 shrink-0 text-right font-mono text-[9px] tabular-nums text-slate-400">
        {db <= DB_MIN ? "-∞" : db}
      </span>
    </div>
  );
}

export function VuMeter({ audio }: { audio: { l: number; r: number } | null }) {
  if (!audio) {
    return (
      <div className="flex items-center gap-2 rounded-lg bg-ink-900/40 px-2.5 py-1.5">
        <span className="text-[9px] uppercase tracking-wide text-slate-600">Audio</span>
        <span className="text-[10px] text-slate-600">Sin pista de audio</span>
      </div>
    );
  }
  return (
    <div className="flex flex-col gap-1 rounded-lg bg-ink-900/40 px-2.5 py-1.5">
      <div className="flex items-center justify-between">
        <span className="text-[9px] uppercase tracking-wide text-slate-500">Audio · dBFS</span>
        <span className="text-[8px] text-slate-600">-60 · -12 · 0</span>
      </div>
      <Channel label="L" db={audio.l} />
      <Channel label="R" db={audio.r} />
    </div>
  );
}
