"use client";

import { motion } from "framer-motion";

import type { SourceState } from "../lib/types";

const MAP: Record<SourceState, { dot: string; rgb: string; label: string; pulse: boolean }> = {
  live: { dot: "bg-emerald-400", rgb: "52,211,153", label: "En vivo", pulse: true },
  unstable: { dot: "bg-amber-400", rgb: "251,191,36", label: "Inestable", pulse: true },
  offline: { dot: "bg-rose-500", rgb: "244,63,94", label: "Sin señal", pulse: false },
};

export function HealthLight({ state, label }: { state: SourceState; label?: string }) {
  const m = MAP[state];
  return (
    <span className="inline-flex items-center gap-2 text-xs">
      <span className="relative inline-flex h-2.5 w-2.5">
        {m.pulse && (
          <motion.span
            className={`absolute inline-flex h-full w-full rounded-full ${m.dot}`}
            initial={{ opacity: 0.55, scale: 1 }}
            animate={{ opacity: 0, scale: 2.6 }}
            transition={{ duration: state === "unstable" ? 1.1 : 1.8, repeat: Infinity, ease: "easeOut" }}
          />
        )}
        <motion.span
          layout
          className={`relative inline-flex h-2.5 w-2.5 rounded-full ${m.dot}`}
          animate={{ boxShadow: `0 0 12px 2px rgba(${m.rgb},0.55)` }}
          transition={{ duration: 0.4 }}
        />
      </span>
      <motion.span
        key={m.label}
        initial={{ opacity: 0, y: 2 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.3 }}
        className="text-slate-400"
      >
        {label ?? m.label}
      </motion.span>
    </span>
  );
}
