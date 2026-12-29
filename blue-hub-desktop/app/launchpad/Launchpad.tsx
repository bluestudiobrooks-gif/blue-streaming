"use client";

import { AnimatePresence, motion } from "framer-motion";
import { useEffect, useState } from "react";

import { DemoModeToggle } from "../components/DemoModeToggle";
import { useApp } from "../providers";
import { CAPACITY_THRESHOLD, type HealthReport, type Workflow } from "../lib/types";

const EASE = [0.22, 1, 0.36, 1] as const;

/// Métricas auditadas en el arranque. El % sale de la salud REAL del host
/// (en demo, del modelo de carga sintético). headroom = cuánto margen queda.
interface AuditMetric {
  id: string;
  label: string;
  pct: number;
}

function metricsFromHealth(h: HealthReport): AuditMetric[] {
  return [
    { id: "cpu", label: "CPU", pct: h.cpuPercent },
    { id: "ram", label: "Memoria", pct: h.ramPercent },
    { id: "net", label: "Red de subida", pct: h.bandwidthPercent },
  ];
}

function barColor(pct: number): string {
  if (pct >= CAPACITY_THRESHOLD) return "#fb7185";
  if (pct >= CAPACITY_THRESHOLD - 20) return "#fbbf24";
  return "#34d399";
}

function AuditBar({ metric, run }: { metric: AuditMetric; run: boolean }) {
  return (
    <div className="flex flex-col gap-1.5">
      <div className="flex items-center justify-between">
        <span className="text-[11px] uppercase tracking-wide text-slate-400">{metric.label}</span>
        <motion.span
          className="font-mono text-[11px] tabular-nums text-slate-300"
          initial={{ opacity: 0 }}
          animate={{ opacity: run ? 1 : 0 }}
          transition={{ delay: 0.9 }}
        >
          {run ? `${metric.pct}%` : "—"}
        </motion.span>
      </div>
      <div className="relative h-2 overflow-hidden rounded-full bg-ink-900">
        <motion.div
          className="absolute inset-y-0 left-0 rounded-full"
          initial={{ width: "0%" }}
          animate={{ width: run ? `${metric.pct}%` : "0%", backgroundColor: barColor(metric.pct) }}
          transition={{ duration: 1.1, ease: EASE }}
        />
        <span
          className="absolute inset-y-0 w-px bg-white/25"
          style={{ left: `${CAPACITY_THRESHOLD}%` }}
        />
      </div>
    </div>
  );
}

/// Tarjeta de un flujo de trabajo (La Navaja Suiza).
interface WorkflowOption {
  id: Workflow;
  title: string;
  tag: string;
  desc: string;
  enables: string;
  icon: JSX.Element;
}

const WORKFLOWS: WorkflowOption[] = [
  {
    id: "studio",
    title: "Flujo Completo",
    tag: "Estudio",
    desc: "Recibe cámaras de campo y, además, multiplica tu programa a todas las redes.",
    enables: "Ingesta + Topología + Master PGM / Restream",
    icon: (
      <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
        <rect x="3" y="5" width="18" height="14" rx="2" stroke="currentColor" strokeWidth="1.7" />
        <path d="M3 9h18M8 5v14" stroke="currentColor" strokeWidth="1.7" />
      </svg>
    ),
  },
  {
    id: "ingest",
    title: "Solo Ingesta",
    tag: "Router",
    desc: "Solo recibe cámaras y las re-publica en loopback para tu OBS local. Sin restream.",
    enables: "Ingesta + Topología",
    icon: (
      <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
        <path d="M12 3v6m0 0l-3-3m3 3l3-3" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" />
        <rect x="4" y="13" width="16" height="8" rx="2" stroke="currentColor" strokeWidth="1.7" />
        <circle cx="8" cy="17" r="1" fill="currentColor" />
      </svg>
    ),
  },
  {
    id: "restream",
    title: "Solo Restream",
    tag: "Distribuidor",
    desc: "Recibe el programa de OBS y lo empuja con Fan-Out a YouTube, Facebook y más.",
    enables: "Master PGM / Restream",
    icon: (
      <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
        <circle cx="6" cy="12" r="2.4" stroke="currentColor" strokeWidth="1.7" />
        <circle cx="18" cy="6" r="2.4" stroke="currentColor" strokeWidth="1.7" />
        <circle cx="18" cy="18" r="2.4" stroke="currentColor" strokeWidth="1.7" />
        <path d="M8 11l8-4M8 13l8 4" stroke="currentColor" strokeWidth="1.7" />
      </svg>
    ),
  },
];

export function Launchpad() {
  const { backend, setWorkflow, setPhase } = useApp();
  const [health, setHealth] = useState<HealthReport | null>(null);
  const [auditDone, setAuditDone] = useState(false);

  // Auditoría: una sola lectura de salud y revelado tras la animación.
  useEffect(() => {
    let alive = true;
    backend.getHealth().then((h) => {
      if (alive) setHealth(h);
    });
    const t = setTimeout(() => {
      if (alive) setAuditDone(true);
    }, 2200);
    return () => {
      alive = false;
      clearTimeout(t);
    };
  }, [backend]);

  const metrics = health ? metricsFromHealth(health) : [];
  const optimal = health ? !health.atCapacity && metrics.every((m) => m.pct < CAPACITY_THRESHOLD) : true;

  function choose(w: Workflow) {
    setWorkflow(w);
    setPhase("ready");
  }

  return (
    <main className="flex min-h-screen flex-col items-center justify-center px-6 py-10">
      <div className="absolute right-5 top-5">
        <DemoModeToggle />
      </div>

      <motion.div
        layout
        transition={{ layout: { duration: 0.5, ease: EASE } }}
        className="w-full max-w-3xl"
      >
        {/* ── Auditoría del sistema ── */}
        <motion.section
          layout
          className="rounded-3xl border border-white/5 bg-ink-800/50 p-6 backdrop-blur-xl"
        >
          <div className="mb-5 flex items-center justify-between">
            <div className="flex items-center gap-2.5">
              <span className="rounded-md bg-white/5 px-2 py-1 text-[10px] font-bold uppercase tracking-widest text-slate-400">
                Auditoría del sistema
              </span>
              {!auditDone && (
                <span className="h-3.5 w-3.5 animate-spin rounded-full border-[1.5px] border-accent/30 border-t-accent" />
              )}
            </div>
            <AnimatePresence>
              {auditDone && health && (
                <motion.span
                  initial={{ opacity: 0, scale: 0.85 }}
                  animate={{ opacity: 1, scale: 1 }}
                  className={`rounded-full px-3 py-1 text-[11px] font-semibold ${
                    optimal
                      ? "bg-emerald-500/15 text-emerald-300"
                      : "bg-amber-500/15 text-amber-300"
                  }`}
                >
                  {optimal ? "● Óptimo" : "▲ Limitado"}
                </motion.span>
              )}
            </AnimatePresence>
          </div>

          <div className="flex flex-col gap-4 sm:flex-row sm:gap-8">
            {(metrics.length ? metrics : metricsFromHealth({
              mediamtx: false, cloudflared: false, tailscale: false,
              cpuPercent: 0, ramPercent: 0, bandwidthPercent: 0, atCapacity: false,
            })).map((m) => (
              <div key={m.id} className="flex-1">
                <AuditBar metric={m} run={!!health} />
              </div>
            ))}
          </div>

          <p className="mt-4 text-[11px] leading-snug text-slate-500">
            {auditDone
              ? optimal
                ? "El host tiene margen de sobra. Todos los flujos de trabajo están disponibles."
                : "Recursos ajustados. Puedes operar, pero el Escudo del Sistema podría limitar carga nueva."
              : "Midiendo CPU, memoria y ancho de banda de subida del host…"}
          </p>
        </motion.section>

        {/* ── Selector de flujo de trabajo (La Navaja Suiza) ── */}
        <AnimatePresence>
          {auditDone && (
            <motion.section
              key="selector"
              initial={{ opacity: 0, y: 16 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ duration: 0.5, ease: EASE, delay: 0.1 }}
              className="mt-6"
            >
              <div className="mb-4 text-center">
                <h1 className="text-lg font-semibold text-slate-50">¿Qué vas a hacer hoy?</h1>
                <p className="mt-1 text-xs text-slate-500">
                  Elige un flujo. El Dashboard se adapta y oculta lo que no necesites.
                </p>
              </div>

              <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
                {WORKFLOWS.map((w, i) => (
                  <motion.button
                    key={w.id}
                    initial={{ opacity: 0, y: 12 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ delay: 0.12 + i * 0.08, duration: 0.4, ease: EASE }}
                    whileHover={{ y: -4, scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                    onClick={() => choose(w.id)}
                    className="group flex flex-col items-start gap-3 rounded-2xl border border-white/10 bg-ink-800/60 p-5 text-left transition hover:border-accent/40 hover:bg-ink-800"
                  >
                    <span className="flex h-11 w-11 items-center justify-center rounded-xl bg-accent/15 text-accent-soft transition group-hover:bg-accent/25">
                      {w.icon}
                    </span>
                    <div>
                      <span className="text-[9px] font-bold uppercase tracking-widest text-slate-500">
                        {w.tag}
                      </span>
                      <h2 className="text-sm font-semibold text-slate-100">{w.title}</h2>
                    </div>
                    <p className="text-[11px] leading-relaxed text-slate-400">{w.desc}</p>
                    <span className="mt-auto inline-flex items-center gap-1 rounded-md bg-white/5 px-2 py-1 text-[9px] font-medium uppercase tracking-wide text-slate-500">
                      {w.enables}
                    </span>
                  </motion.button>
                ))}
              </div>
            </motion.section>
          )}
        </AnimatePresence>
      </motion.div>

      <p className="mt-6 text-xs text-slate-600">Blue Hub · ingesta híbrida SRT/RTMP</p>
    </main>
  );
}
