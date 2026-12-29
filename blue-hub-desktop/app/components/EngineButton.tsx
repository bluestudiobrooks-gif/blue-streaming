"use client";

import { useState } from "react";

import { useApp } from "../providers";

/// Aviso con botón cuando el motor está apagado: si el asistente falló o si
/// MediaMTX se cayó, el operador lo recupera sin reiniciar la app.
export function EngineButton() {
  const { backend, health } = useApp();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  if (health.mediamtx) return null;

  async function start() {
    setBusy(true);
    setError(null);
    try {
      await backend.startEngine();
    } catch (e) {
      setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div
      role="alert"
      className="mb-6 flex items-center justify-between gap-4 rounded-2xl border border-amber-500/30 bg-amber-500/10 p-4"
    >
      <p className="min-w-0 text-xs text-amber-200">
        {error ?? "El motor de video está apagado: no se pueden recibir ni enviar señales."}
      </p>
      <button
        onClick={start}
        disabled={busy}
        className="shrink-0 rounded-lg bg-accent px-3 py-1.5 text-xs font-medium text-white transition hover:bg-accent-soft disabled:opacity-50"
      >
        {busy ? "Encendiendo…" : "Encender motor"}
      </button>
    </div>
  );
}
