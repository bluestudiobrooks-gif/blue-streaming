"use client";

import { useApp } from "../providers";

export function DemoModeToggle() {
  const { demoMode, toggleDemo, backend } = useApp();
  return (
    <button
      onClick={toggleDemo}
      title="Alterna entre datos reales del backend y la maqueta de demostración"
      className={`flex items-center gap-2 rounded-full border px-3 py-1.5 text-xs font-medium transition
        ${
          demoMode
            ? "border-amber-500/40 bg-amber-500/10 text-amber-300 hover:bg-amber-500/20"
            : "border-emerald-500/30 bg-emerald-500/10 text-emerald-300 hover:bg-emerald-500/20"
        }`}
    >
      <span
        className={`h-2 w-2 rounded-full ${demoMode ? "bg-amber-400" : "bg-emerald-400"}`}
      />
      {demoMode ? "Demo Mode" : "Producción"}
      <span className="opacity-50">· {backend.kind}</span>
    </button>
  );
}
