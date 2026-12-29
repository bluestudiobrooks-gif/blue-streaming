"use client";

import { motion } from "framer-motion";

import type { Source } from "../lib/types";

/// Monitor de REFERENCIA. Énfasis deliberado: baja resolución y bitrate, pensado
/// para vigilar encuadre/continuidad SIN saturar CPU del Hub ni la red. En
/// producción aquí va el render HLS de baja del MediaMTX (source.previewUrl);
/// en demo pintamos una señal sintética con la "estética" del enlace.
const NET_LABEL: Record<string, string> = {
  "5g": "5G",
  starlink: "STARLINK",
  lte: "LTE",
  wifi: "WI-FI",
  ethernet: "ETHERNET",
};

export function ReferenceMonitor({ source }: { source: Source }) {
  const offline = source.state === "offline";
  const unstable = source.state === "unstable";
  // Resolución del monitor de referencia (siempre baja, no la de la cámara).
  const refKbps = 400;

  if (offline) {
    return (
      <div className="relative aspect-video w-full overflow-hidden rounded-lg border border-white/5 bg-ink-900">
        <div className="absolute inset-0 flex items-center justify-center">
          <span className="font-mono text-[11px] uppercase tracking-widest text-slate-600">
            sin señal
          </span>
        </div>
        <Scanlines />
      </div>
    );
  }

  // Si producción entrega un previewUrl real, lo usamos; si no, señal sintética.
  if (source.previewUrl) {
    return (
      <div className="relative aspect-video w-full overflow-hidden rounded-lg border border-white/5 bg-black">
        {/* eslint-disable-next-line jsx-a11y/media-has-caption */}
        <video
          src={source.previewUrl}
          autoPlay
          muted
          playsInline
          className="h-full w-full object-cover"
        />
        <MonitorChrome source={source} refKbps={refKbps} />
      </div>
    );
  }

  return (
    <div className="relative aspect-video w-full overflow-hidden rounded-lg border border-white/5 bg-ink-900">
      {/* Señal sintética: gradiente que "respira" como una cámara en vivo. */}
      <motion.div
        className="absolute inset-0"
        style={{
          background:
            "radial-gradient(120% 90% at 30% 20%, #1e3a5f 0%, #0f1e33 45%, #0a1424 100%)",
          // Bloques gruesos: vende la baja resolución del monitor de referencia.
          imageRendering: "pixelated",
        }}
        animate={{ backgroundPosition: ["0% 0%", "100% 100%", "0% 0%"] }}
        transition={{ duration: 14, repeat: Infinity, ease: "linear" }}
      />
      {/* Highlight que recorre la escena (simula movimiento del encuadre). */}
      <motion.div
        className="absolute -inset-10 opacity-40 blur-2xl"
        style={{ background: "radial-gradient(40% 40% at 50% 50%, #38bdf8 0%, transparent 70%)" }}
        animate={{ x: ["-20%", "30%", "-10%"], y: ["10%", "-15%", "10%"] }}
        transition={{ duration: 9, repeat: Infinity, ease: "easeInOut" }}
      />
      {/* Glitch de pérdida: en "unstable" la imagen "salta" como con packet loss. */}
      {unstable && (
        <motion.div
          className="absolute inset-x-0 h-6 bg-white/5 mix-blend-overlay"
          animate={{ y: ["0%", "1400%"], opacity: [0, 0.6, 0] }}
          transition={{ duration: 1.1, repeat: Infinity, ease: "linear", repeatDelay: 0.6 }}
        />
      )}
      <Scanlines />
      <MonitorChrome source={source} refKbps={refKbps} />
    </div>
  );
}

function MonitorChrome({ source, refKbps }: { source: Source; refKbps: number }) {
  return (
    <>
      {/* Esquina superior: red + resolución NATIVA de la cámara. */}
      <div className="absolute left-2 top-2 flex items-center gap-1.5">
        <span className="rounded bg-black/50 px-1.5 py-0.5 font-mono text-[9px] tracking-wider text-emerald-300 backdrop-blur">
          {NET_LABEL[source.networkType] ?? source.networkType.toUpperCase()}
        </span>
        <span className="rounded bg-black/50 px-1.5 py-0.5 font-mono text-[9px] text-slate-300 backdrop-blur">
          {source.height}p{source.fps}
        </span>
      </div>
      {/* Sello de referencia: deja claro que NO es el master. */}
      <div className="absolute bottom-2 left-2 right-2 flex items-center justify-between">
        <span className="rounded bg-amber-500/20 px-1.5 py-0.5 font-mono text-[9px] uppercase tracking-wider text-amber-200 backdrop-blur">
          ref · baja · ~{refKbps} kbps
        </span>
        <motion.span
          className="h-1.5 w-1.5 rounded-full bg-rose-400"
          animate={{ opacity: [1, 0.2, 1] }}
          transition={{ duration: 1.6, repeat: Infinity }}
        />
      </div>
    </>
  );
}

function Scanlines() {
  return (
    <div
      className="pointer-events-none absolute inset-0 opacity-[0.07]"
      style={{
        backgroundImage:
          "repeating-linear-gradient(0deg, #fff 0px, #fff 1px, transparent 1px, transparent 3px)",
      }}
    />
  );
}
