"use client";

import { AnimatePresence, motion } from "framer-motion";

import { CAPACITY_THRESHOLD, type HealthReport } from "../lib/types";

/// Color de la barra según headroom respecto al umbral del Escudo (85 %).
function barColor(pct: number): string {
  if (pct >= CAPACITY_THRESHOLD) return "#fb7185";
  if (pct >= CAPACITY_THRESHOLD - 15) return "#fbbf24";
  return "#34d399";
}

function Gauge({ label, pct }: { label: string; pct: number }) {
  return (
    <div className="flex min-w-0 flex-1 flex-col gap-1">
      <div className="flex items-center justify-between">
        <span className="text-[10px] uppercase tracking-wide text-slate-500">{label}</span>
        <span className="font-mono text-[11px] tabular-nums text-slate-300">{pct}%</span>
      </div>
      <div className="relative h-1.5 overflow-hidden rounded-full bg-ink-900">
        <motion.div
          className="absolute inset-y-0 left-0 rounded-full"
          animate={{ width: `${pct}%`, backgroundColor: barColor(pct) }}
          transition={{ duration: 0.4, ease: "easeOut" }}
        />
        {/* Marca del umbral del Escudo (85 %). */}
        <span
          className="absolute inset-y-0 w-px bg-white/30"
          style={{ left: `${CAPACITY_THRESHOLD}%` }}
        />
      </div>
    </div>
  );
}

export function ResourceGauge({
  health,
  atCapacity,
}: {
  health: HealthReport;
  atCapacity: boolean;
}) {
  return (
    <motion.section
      layout
      animate={{
        borderColor: atCapacity ? "rgba(251,191,36,0.45)" : "rgba(255,255,255,0.06)",
      }}
      className="mb-8 rounded-2xl border bg-ink-800/60 p-4 backdrop-blur"
    >
      <div className="mb-3 flex items-center justify-between">
        <div className="flex items-center gap-2">
          <span className="rounded-md bg-white/5 px-2 py-1 text-[10px] font-bold uppercase tracking-widest text-slate-400">
            Escudo del sistema
          </span>
          <span className="text-[11px] text-slate-500">Recursos del host · umbral {CAPACITY_THRESHOLD}%</span>
        </div>
        <AnimatePresence>
          {atCapacity && (
            <motion.span
              initial={{ opacity: 0, scale: 0.85 }}
              animate={{ opacity: 1, scale: 1 }}
              exit={{ opacity: 0, scale: 0.85 }}
              className="rounded-full bg-amber-500/15 px-2.5 py-1 text-[11px] font-medium text-amber-300"
            >
              Límite alcanzado
            </motion.span>
          )}
        </AnimatePresence>
      </div>

      <div className="flex flex-col gap-3 sm:flex-row sm:gap-6">
        <Gauge label="CPU" pct={health.cpuPercent} />
        <Gauge label="RAM" pct={health.ramPercent} />
        <Gauge label="Subida" pct={health.bandwidthPercent} />
      </div>

      <AnimatePresence initial={false}>
        {atCapacity && (
          <motion.p
            initial={{ height: 0, opacity: 0, marginTop: 0 }}
            animate={{ height: "auto", opacity: 1, marginTop: 12 }}
            exit={{ height: 0, opacity: 0, marginTop: 0 }}
            className="overflow-hidden rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-[11px] leading-snug text-amber-200"
          >
            Límite de recursos alcanzado. Detenga un restream para liberar ancho
            de banda. Las acciones «+ Crear sala» y «+ Destino» quedan bloqueadas
            hasta que la carga baje del {CAPACITY_THRESHOLD}%.
          </motion.p>
        )}
      </AnimatePresence>
    </motion.section>
  );
}
