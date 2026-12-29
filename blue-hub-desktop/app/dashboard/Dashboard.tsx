"use client";

import { AnimatePresence, motion } from "framer-motion";
import dynamic from "next/dynamic";
import { useEffect, useState } from "react";

import { DemoModeToggle } from "../components/DemoModeToggle";
import { EngineButton } from "../components/EngineButton";
import { MasterProgram } from "../components/MasterProgram";
import { NodeSimulator } from "../components/NodeSimulator";
import { PixelMascot } from "../components/PixelMascot";
import { ResourceGauge } from "../components/ResourceGauge";
import { RoomCreator } from "../components/RoomCreator";
import { SourceCard } from "../components/SourceCard";
import { TunnelPanel } from "../components/TunnelPanel";
import { useApp } from "../providers";
import type { Source } from "../lib/types";

// La escena 3D usa WebGL: nunca debe renderizarse en el servidor (export estático).
const NetworkTopology3D = dynamic(() => import("../components/NetworkTopology3D"), {
  ssr: false,
  loading: () => <div className="h-full w-full animate-pulse rounded-2xl bg-white/5" />,
});

function EngineLight({ ok, label }: { ok: boolean; label: string }) {
  return (
    <span className="inline-flex items-center gap-2 text-xs">
      <motion.span
        className="h-2 w-2 rounded-full"
        animate={{
          backgroundColor: ok ? "#34d399" : "#475569",
          boxShadow: ok ? "0 0 10px 1px rgba(52,211,153,0.55)" : "0 0 0 0 rgba(0,0,0,0)",
        }}
        transition={{ duration: 0.4 }}
      />
      <span className="text-slate-400">{label}</span>
    </span>
  );
}

export function Dashboard() {
  const { backend, demoMode, health, atCapacity, workflow } = useApp();
  const [sources, setSources] = useState<Source[]>([]);

  // Gating por flujo de trabajo (elegido en el Launchpad): la UI solo monta lo
  // que el productor necesita, manteniéndola hiper-limpia.
  const showIngest = workflow !== "restream"; // router + estudio
  const showRestream = workflow !== "ingest"; // distribuidor + estudio
  const showTopology = showIngest; // la topología vive de los nodos de campo
  const showSeparator = showIngest && showRestream; // solo el flujo completo

  // Fuentes: poll de 2s (en producción el backend aún no emite la lista).
  useEffect(() => {
    let alive = true;
    const tick = async () => {
      try {
        const s = await backend.listSources();
        if (alive) setSources(s);
      } catch {
        /* sin backend: la UI muestra estado vacío */
      }
    };
    tick();
    const id = setInterval(tick, 2000);
    return () => {
      alive = false;
      clearInterval(id);
    };
  }, [backend]);

  return (
    <main className="mx-auto min-h-screen max-w-6xl px-6 py-6">
      {/* Barra superior */}
      <header className="mb-8 flex items-center justify-between">
        <div className="flex items-center gap-3">
          <div className="h-8 w-8 rounded-lg bg-accent/20 ring-1 ring-accent/40" />
          <div>
            <h1 className="text-sm font-semibold text-slate-100">Blue Hub</h1>
            <p className="text-[11px] text-slate-500">Stream Manager</p>
          </div>
        </div>
        <div className="flex items-center gap-5">
          <EngineLight ok={health.mediamtx} label="MediaMTX" />
          <EngineLight ok={health.cloudflared} label="Cloudflare" />
          <EngineLight ok={health.tailscale} label="Tailscale" />
          <DemoModeToggle />
        </div>
      </header>

      <EngineButton />

      {/* Escudo del Sistema: telemetría de recursos del host (CPU/RAM/Subida). */}
      <ResourceGauge health={health} atCapacity={atCapacity} />

      {/* Topología de red en 3D interactiva */}
      {showTopology && (
      <section className="mb-8">
        <div className="mb-3 flex items-center justify-between">
          <h2 className="text-xs font-semibold uppercase tracking-wide text-slate-500">
            Topología de red
          </h2>
          <span className="text-[10px] text-slate-600">Arrastra para orbitar · rueda para acercar</span>
        </div>
        <motion.div
          initial={{ opacity: 0, y: 18 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.6, ease: [0.22, 1, 0.36, 1] }}
          className="relative h-72 overflow-hidden rounded-2xl border border-white/5 bg-gradient-to-b from-ink-800/60 to-ink-900/40 backdrop-blur"
        >
          <NetworkTopology3D sources={sources} />
        </motion.div>
      </section>
      )}

      {/* ───────────── ZONA 1 · Fuentes de Campo (Ingesta) ───────────── */}
      {showIngest && (
      <section className="mb-4">
        <div className="mb-3 flex items-center gap-2.5">
          <span className="rounded-md bg-sky-500/15 px-2 py-1 text-[10px] font-bold uppercase tracking-widest text-sky-300">
            Ingesta
          </span>
          <div>
            <h2 className="text-sm font-semibold text-slate-100">Fuentes de campo</h2>
            <p className="text-[11px] text-slate-500">
              Cámaras → SRT estabilizado → el Hub re-publica en loopback para tu OBS.
            </p>
          </div>
        </div>

        <div className="mb-6 flex flex-col gap-4">
          <RoomCreator />
          <TunnelPanel />
        </div>

        {sources.length === 0 ? (
          <div className="rounded-2xl border border-dashed border-white/10 p-10 text-center">
            <p className="text-sm text-slate-400">Esperando señales…</p>
            <p className="mt-1 text-xs text-slate-600">
              Crea una sala y comparte el QR con el operador de cámara.
            </p>
          </div>
        ) : (
          <motion.div layout className="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3">
            <AnimatePresence mode="popLayout">
              {sources.map((s) => (
                <SourceCard key={s.id} source={s} />
              ))}
            </AnimatePresence>
          </motion.div>
        )}
      </section>
      )}

      {/* Separador de flujo: la producción ocurre FUERA del Hub (OBS/vMix). */}
      {showSeparator && (
      <div className="my-8 flex items-center gap-3" aria-hidden>
        <div className="h-px flex-1 bg-gradient-to-r from-transparent via-white/10 to-white/10" />
        <span className="flex items-center gap-1.5 rounded-full border border-white/10 bg-ink-900/60 px-3 py-1 text-[10px] uppercase tracking-wide text-slate-500">
          Producción en OBS · vMix
          <span className="text-slate-600">↓ devuelve el programa</span>
        </span>
        <div className="h-px flex-1 bg-gradient-to-l from-transparent via-white/10 to-white/10" />
      </div>
      )}

      {/* ───────────── ZONA 2 · Módulo Master PGM (El Flujo Pro) ───────────── */}
      {showRestream && (
        <section>
          <MasterProgram />
        </section>
      )}

      {/* Simulador de Nodo Móvil: solo en Demo Mode y cuando hay ingesta. */}
      {demoMode && showIngest && <NodeSimulator />}

      {/* Easter egg: solo en Demo Mode. */}
      {demoMode && <PixelMascot sources={sources} />}
    </main>
  );
}
