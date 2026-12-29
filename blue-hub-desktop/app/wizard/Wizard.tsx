"use client";

import { AnimatePresence, motion } from "framer-motion";
import { useEffect, useState } from "react";

import { DemoModeToggle } from "../components/DemoModeToggle";
import { useApp } from "../providers";
import type { WizardPhase } from "../lib/types";

interface Step {
  phase: WizardPhase;
  title: string;
  caption: string;
  /** Pasos automáticos muestran spinner y avanzan solos. */
  auto?: boolean;
}

const STEPS: Step[] = [
  { phase: "welcome", title: "Bienvenido a Blue Hub", caption: "Vamos a preparar tu estudio." },
  { phase: "preparing", title: "Preparando tu estudio…", caption: "Encendiendo el motor de video.", auto: true },
  { phase: "network", title: "Detectando tu red…", caption: "Buscando la dirección por la que entrarán las cámaras.", auto: true },
  { phase: "syncing", title: "Comprobando el motor…", caption: "Últimas verificaciones antes de empezar.", auto: true },
];

const ORDER: WizardPhase[] = ["welcome", "preparing", "network", "syncing", "launchpad", "ready"];

const EASE = [0.22, 1, 0.36, 1] as const;

/// Zero-Touch: el productor NO configura IPs ni pega tokens. Estas filas le
/// muestran VISUALMENTE que el Hub está negociando las credenciales de la
/// tailnet (Tailscale) y del túnel de salida (Cloudflare) por él. Cada credencial
/// se marca como sincronizada según avanza el wizard.
interface Credential {
  id: string;
  label: string;
  detail: string;
  /// Fase a partir de la cual esta credencial ya está sincronizada (verde).
  readyAt: WizardPhase;
}

const CREDENTIALS: Credential[] = [
  { id: "ts", label: "Identidad de la tailnet", detail: "Tailscale · clave de nodo efímera", readyAt: "network" },
  { id: "cf", label: "Túnel de salida cifrado", detail: "Cloudflare · token rotado automáticamente", readyAt: "syncing" },
  { id: "srt", label: "Relay SRT del estudio", detail: "Handshake AES-128 · sin puertos abiertos", readyAt: "syncing" },
];

const PHASE_RANK: Record<WizardPhase, number> = {
  welcome: 0,
  preparing: 1,
  network: 2,
  syncing: 3,
  launchpad: 4,
  ready: 5,
};

function CredentialSync({ phase }: { phase: WizardPhase }) {
  const rank = PHASE_RANK[phase];
  return (
    <div className="mt-7 w-full rounded-2xl border border-white/5 bg-ink-900/40 p-4">
      <div className="mb-3 flex items-center gap-2">
        <svg width="13" height="13" viewBox="0 0 24 24" fill="none" className="text-accent-soft">
          <rect x="4" y="10" width="16" height="11" rx="2" stroke="currentColor" strokeWidth="1.8" />
          <path d="M8 10V7a4 4 0 0 1 8 0v3" stroke="currentColor" strokeWidth="1.8" />
        </svg>
        <span className="text-[10px] font-semibold uppercase tracking-widest text-slate-400">
          Sincronización de credenciales seguras
        </span>
      </div>
      <ul className="flex flex-col gap-2.5">
        {CREDENTIALS.map((c, i) => {
          const done = rank >= PHASE_RANK[c.readyAt];
          const active = !done && rank >= PHASE_RANK[c.readyAt] - 1;
          return (
            <motion.li
              key={c.id}
              initial={{ opacity: 0, x: -8 }}
              animate={{ opacity: 1, x: 0 }}
              transition={{ delay: 0.08 * i, duration: 0.35, ease: EASE }}
              className="flex items-center gap-3"
            >
              <span className="relative flex h-5 w-5 shrink-0 items-center justify-center">
                {done ? (
                  <motion.svg
                    initial={{ scale: 0.4, opacity: 0 }}
                    animate={{ scale: 1, opacity: 1 }}
                    transition={{ type: "spring", stiffness: 420, damping: 18 }}
                    width="18" height="18" viewBox="0 0 24 24" fill="none"
                    className="text-emerald-400"
                  >
                    <circle cx="12" cy="12" r="10" fill="rgba(52,211,153,0.15)" />
                    <path d="M7.5 12.5l3 3 6-6.5" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
                  </motion.svg>
                ) : active ? (
                  <span className="h-3.5 w-3.5 animate-spin rounded-full border-[1.5px] border-accent/30 border-t-accent" />
                ) : (
                  <span className="h-2 w-2 rounded-full bg-white/15" />
                )}
              </span>
              <div className="min-w-0 flex-1 text-left">
                <p className={`text-xs font-medium ${done ? "text-slate-200" : "text-slate-400"}`}>{c.label}</p>
                <p className="truncate text-[10px] text-slate-500">{c.detail}</p>
              </div>
              <span
                className={`shrink-0 text-[9px] font-semibold uppercase tracking-wide ${
                  done ? "text-emerald-400" : active ? "text-accent-soft" : "text-slate-600"
                }`}
              >
                {done ? "Sincronizado" : active ? "Negociando…" : "En espera"}
              </span>
            </motion.li>
          );
        })}
      </ul>
    </div>
  );
}

export function Wizard() {
  const { phase, setPhase, backend, demoMode } = useApp();
  const idx = ORDER.indexOf(phase);
  const step = STEPS.find((s) => s.phase === phase);
  const [statusLine, setStatusLine] = useState<string>("");
  const [engineError, setEngineError] = useState<string | null>(null);
  const [host, setHost] = useState<string>("");

  // Pasos automáticos: el primero enciende el motor de verdad y, si falla, el
  // asistente se detiene ahí con el motivo en vez de fingir que avanzó.
  useEffect(() => {
    if (!step?.auto || engineError) return;
    let alive = true;
    let timer: ReturnType<typeof setTimeout> | undefined;

    (async () => {
      try {
        if (phase === "preparing") {
          const e = await backend.startEngine();
          if (!alive) return;
          setHost(
            e.ingestHost
              ? `${e.viaTailscale ? "Tailscale" : "Red local"} · ${e.ingestHost}`
              : "Sin red: solo funcionará el restream local"
          );
          setStatusLine("Motor de video encendido");
        }
        if (phase === "network") setStatusLine(host);
        if (phase === "syncing") {
          const h = await backend.getHealth();
          if (!alive) return;
          setStatusLine(h.mediamtx ? "MediaMTX responde" : "MediaMTX no responde");
        }
      } catch (e) {
        if (alive) setEngineError(String(e));
        return;
      }
      // Avanza tras un beat para que se vea el progreso.
      timer = setTimeout(() => setPhase(ORDER[ORDER.indexOf(phase) + 1]), 1100);
    })();

    return () => {
      alive = false;
      clearTimeout(timer);
    };
  }, [phase, step, backend, setPhase, engineError, host]);

  return (
    <main className="flex min-h-screen flex-col items-center justify-center px-6">
      <div className="absolute right-5 top-5">
        <DemoModeToggle />
      </div>

      <motion.div
        layout
        className="w-full max-w-md rounded-3xl border border-white/5 bg-ink-800/50 p-8 backdrop-blur-xl"
        transition={{ layout: { duration: 0.5, ease: EASE } }}
      >
        {/* Barra de progreso por pasos */}
        <div className="mb-8 flex gap-1.5">
          {ORDER.slice(0, 4).map((p, i) => (
            <div key={p} className="h-1 flex-1 overflow-hidden rounded-full bg-white/10">
              <motion.div
                className="h-full rounded-full bg-accent"
                initial={false}
                animate={{ scaleX: i <= idx ? 1 : 0 }}
                style={{ originX: 0 }}
                transition={{ duration: 0.5, ease: EASE }}
              />
            </div>
          ))}
        </div>

        <div className="flex flex-col items-center text-center">
          <AnimatePresence mode="wait">
            <motion.div
              key={phase}
              initial={{ opacity: 0, y: 14, filter: "blur(6px)" }}
              animate={{ opacity: 1, y: 0, filter: "blur(0px)" }}
              exit={{ opacity: 0, y: -14, filter: "blur(6px)" }}
              transition={{ duration: 0.4, ease: EASE }}
              className="flex flex-col items-center"
            >
              {step?.auto && !engineError && (
                <div className="mb-5 h-10 w-10 animate-spin rounded-full border-2 border-accent/30 border-t-accent" />
              )}

              <h1 className="text-xl font-semibold text-slate-50">{step?.title}</h1>
              <p className="mt-2 text-sm text-slate-400">{step?.caption}</p>
            </motion.div>
          </AnimatePresence>

          <AnimatePresence>
            {statusLine && (
              <motion.p
                key={statusLine}
                initial={{ opacity: 0, y: 6 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, y: -6 }}
                transition={{ duration: 0.3 }}
                className="mt-4 font-mono text-xs text-accent-soft"
              >
                {statusLine}
              </motion.p>
            )}
          </AnimatePresence>

          <AnimatePresence>
            {demoMode && (phase === "network" || phase === "syncing") && (
              <motion.div
                key="cred-sync"
                initial={{ opacity: 0, height: 0 }}
                animate={{ opacity: 1, height: "auto" }}
                exit={{ opacity: 0, height: 0 }}
                transition={{ duration: 0.4, ease: EASE }}
                className="w-full overflow-hidden"
              >
                <CredentialSync phase={phase} />
              </motion.div>
            )}
          </AnimatePresence>

          {engineError && (
            <div role="alert" className="mt-5 w-full">
              <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
                {engineError}
              </p>
              <div className="mt-3 flex gap-2">
                <button
                  onClick={() => setEngineError(null)}
                  className="flex-1 rounded-xl bg-accent py-2 text-sm font-medium text-white transition hover:bg-accent-soft"
                >
                  Reintentar
                </button>
                <button
                  onClick={() => setPhase("launchpad")}
                  className="flex-1 rounded-xl border border-white/10 py-2 text-sm text-slate-300 transition hover:bg-white/5"
                >
                  Entrar sin motor
                </button>
              </div>
            </div>
          )}

          <AnimatePresence>
            {phase === "welcome" && (
              <motion.div
                initial={{ opacity: 0, y: 12 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, y: -8 }}
                transition={{ duration: 0.45, ease: EASE, delay: 0.1 }}
                className="mt-8 flex w-full flex-col gap-3"
              >
                <motion.button
                  whileHover={{ scale: 1.02 }}
                  whileTap={{ scale: 0.98 }}
                  onClick={() => setPhase("preparing")}
                  className="w-full rounded-xl bg-white py-2.5 text-sm font-medium text-ink-900 transition hover:bg-slate-200"
                >
                  Preparar mi estudio
                </motion.button>
              </motion.div>
            )}
          </AnimatePresence>
        </div>
      </motion.div>

      <p className="mt-6 text-xs text-slate-600">Blue Hub · ingesta híbrida SRT/RTMP</p>
    </main>
  );
}
