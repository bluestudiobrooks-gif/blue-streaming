"use client";

import { AnimatePresence, motion } from "framer-motion";
import { useState } from "react";

import {
  getNodeSimState,
  nodeSimConnect,
  nodeSimSetQuality,
  type NodeSimQuality,
} from "../lib/demo-adapter";

/// SIMULADOR DE NODO MÓVIL — solo en Demo Mode. Hace de "celular estabilizador"
/// externo: conéctalo a la sala y degrada su red para PROBAR que el Hub domina
/// dispositivos remotos. Sus cambios viajan por el array de fuentes y el poll de
/// 2 s los refleja en el semáforo, la topología 3D y el Escudo de Recursos.

const QUALITIES: { id: NodeSimQuality; label: string; sub: string; tone: string }[] = [
  { id: "good", label: "Red 5G Excelente", sub: "6.2 Mbps · 28 ms · 0 pérdida", tone: "emerald" },
  { id: "bad", label: "Red Inestable", sub: "1.7 Mbps · 165 ms · pérdida alta", tone: "rose" },
];

export function NodeSimulator() {
  const init = getNodeSimState();
  const [open, setOpen] = useState(false);
  const [connected, setConnected] = useState(init.connected);
  const [quality, setQuality] = useState<NodeSimQuality>(init.quality);

  function toggleConnect() {
    const next = !connected;
    setConnected(next);
    nodeSimConnect(next);
  }

  function pickQuality(q: NodeSimQuality) {
    setQuality(q);
    nodeSimSetQuality(q);
  }

  return (
    <div className="fixed bottom-5 left-5 z-50 flex flex-col items-start gap-2">
      <AnimatePresence>
        {open && (
          <motion.div
            initial={{ opacity: 0, y: 12, scale: 0.96 }}
            animate={{ opacity: 1, y: 0, scale: 1 }}
            exit={{ opacity: 0, y: 12, scale: 0.96 }}
            transition={{ duration: 0.3, ease: [0.22, 1, 0.36, 1] }}
            className="w-72 rounded-2xl border border-white/10 bg-ink-800/90 p-4 backdrop-blur-xl shadow-2xl"
          >
            <div className="mb-3 flex items-center justify-between">
              <div className="flex items-center gap-2">
                <span className="text-base">📱</span>
                <span className="text-[10px] font-bold uppercase tracking-widest text-slate-400">
                  Simulador de Nodo Móvil
                </span>
              </div>
              <span
                className={`h-2 w-2 rounded-full ${
                  connected ? "bg-emerald-400 shadow-[0_0_8px_1px_rgba(52,211,153,0.6)]" : "bg-slate-600"
                }`}
              />
            </div>

            <button
              onClick={toggleConnect}
              className={`w-full rounded-xl px-3 py-2 text-xs font-semibold transition ${
                connected
                  ? "border border-rose-500/30 bg-rose-500/10 text-rose-300 hover:bg-rose-500/20"
                  : "bg-accent text-white hover:bg-accent-soft"
              }`}
            >
              {connected ? "Desconectar de la sala" : "Conectar a Sala A"}
            </button>

            <AnimatePresence initial={false}>
              {connected && (
                <motion.div
                  initial={{ opacity: 0, height: 0, marginTop: 0 }}
                  animate={{ opacity: 1, height: "auto", marginTop: 12 }}
                  exit={{ opacity: 0, height: 0, marginTop: 0 }}
                  transition={{ duration: 0.3 }}
                  className="overflow-hidden"
                >
                  <p className="mb-2 text-[10px] uppercase tracking-wide text-slate-500">
                    Calidad del enlace
                  </p>
                  <div className="flex flex-col gap-2">
                    {QUALITIES.map((q) => {
                      const active = quality === q.id;
                      return (
                        <button
                          key={q.id}
                          onClick={() => pickQuality(q.id)}
                          className={`flex items-center justify-between rounded-xl border px-3 py-2 text-left transition ${
                            active
                              ? q.tone === "emerald"
                                ? "border-emerald-500/40 bg-emerald-500/10"
                                : "border-rose-500/40 bg-rose-500/10"
                              : "border-white/10 bg-ink-900/50 hover:bg-white/5"
                          }`}
                        >
                          <div className="min-w-0">
                            <p
                              className={`text-xs font-medium ${
                                active
                                  ? q.tone === "emerald"
                                    ? "text-emerald-300"
                                    : "text-rose-300"
                                  : "text-slate-300"
                              }`}
                            >
                              {q.label}
                            </p>
                            <p className="truncate text-[10px] text-slate-500">{q.sub}</p>
                          </div>
                          {active && (
                            <span
                              className={`ml-2 shrink-0 text-xs ${
                                q.tone === "emerald" ? "text-emerald-400" : "text-rose-400"
                              }`}
                            >
                              ●
                            </span>
                          )}
                        </button>
                      );
                    })}
                  </div>
                  <p className="mt-3 text-[10px] leading-snug text-slate-500">
                    Cambia la calidad y observa cómo el semáforo y la topología 3D
                    del Dashboard reaccionan en vivo.
                  </p>
                </motion.div>
              )}
            </AnimatePresence>
          </motion.div>
        )}
      </AnimatePresence>

      <motion.button
        whileHover={{ scale: 1.05 }}
        whileTap={{ scale: 0.95 }}
        onClick={() => setOpen((v) => !v)}
        className="flex items-center gap-2 rounded-full border border-white/10 bg-ink-800/90 px-3.5 py-2 text-xs font-medium text-slate-200 backdrop-blur transition hover:bg-ink-700"
      >
        <span className="text-sm">📱</span>
        Nodo Móvil
        {connected && (
          <span className="h-1.5 w-1.5 rounded-full bg-emerald-400 shadow-[0_0_6px_1px_rgba(52,211,153,0.6)]" />
        )}
      </motion.button>
    </div>
  );
}
