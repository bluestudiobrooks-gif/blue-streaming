"use client";

import { useEffect, useState } from "react";

import { useApp } from "../providers";
import { IDLE_TUNNEL, type TunnelSnapshot, type TunnelState } from "../lib/types";
import { QrPanel } from "./QrPanel";

const SERVER_KEY = "blue.rendezvous";

const STATE: Record<TunnelState, { label: string; dot: string }> = {
  idle: { label: "Apagado", dot: "bg-slate-600" },
  gathering: { label: "Abriendo…", dot: "bg-amber-400 animate-pulse" },
  listening: { label: "Esperando al nodo", dot: "bg-sky-400 animate-pulse" },
  peerjoined: { label: "Nodo en la sala", dot: "bg-amber-400" },
  punching: { label: "Abriendo camino…", dot: "bg-amber-400 animate-pulse" },
  connected: { label: "Conectado", dot: "bg-emerald-400" },
  failed: { label: "Falló", dot: "bg-rose-400" },
};

/// "Establecer Puente": conecta un teléfono que está en otra red. El progreso lo
/// empuja el backend; aquí solo se pide abrir o cerrar.
export function TunnelPanel() {
  const { backend, demoMode, health } = useApp();
  const [tunnel, setTunnel] = useState<TunnelSnapshot>(IDLE_TUNNEL);
  const [server, setServer] = useState("");
  const [error, setError] = useState<string | null>(null);

  useEffect(() => setServer(localStorage.getItem(SERVER_KEY) ?? ""), []);
  useEffect(() => {
    setTunnel(IDLE_TUNNEL);
    setError(null);
    return backend.subscribeTunnel(setTunnel);
  }, [backend]);

  const active = tunnel.state !== "idle" && tunnel.state !== "failed";
  const ready = health.mediamtx && (demoMode || server.trim() !== "");
  const message = error ?? (tunnel.state === "failed" ? tunnel.detail : null);

  async function open() {
    setError(null);
    try {
      if (!demoMode) localStorage.setItem(SERVER_KEY, server.trim());
      await backend.openTunnel(server);
    } catch (e) {
      setError(String(e));
    }
  }

  async function close() {
    setError(null);
    try {
      await backend.closeTunnel();
    } catch (e) {
      setError(String(e));
    }
  }

  return (
    <div className="rounded-2xl border border-white/5 bg-ink-800/60 p-5 backdrop-blur">
      <div className="mb-3 flex items-center justify-between gap-3">
        <div>
          <h2 className="text-sm font-semibold text-slate-100">Puente remoto</h2>
          <p className="text-[11px] text-slate-500">
            Para un teléfono en otra red, cifrado y sin abrir puertos.
          </p>
        </div>
        <span role="status" className="flex shrink-0 items-center gap-2 text-[11px] text-slate-300">
          <span className={`h-2 w-2 rounded-full ${STATE[tunnel.state].dot}`} />
          {STATE[tunnel.state].label}
        </span>
      </div>

      <form
        className="flex gap-2"
        onSubmit={(e) => {
          e.preventDefault();
          void (active ? close() : open());
        }}
      >
        {!demoMode && (
          <input
            value={server}
            onChange={(e) => setServer(e.target.value)}
            disabled={active}
            aria-label="Servidor de encuentro"
            placeholder="Servidor de encuentro, p. ej. puente.tudominio.com"
            className="min-w-0 flex-1 rounded-md border border-white/10 bg-ink-900 px-2.5 py-1.5 font-mono text-[11px] text-slate-200 outline-none placeholder:text-slate-600 focus:border-accent/50 disabled:opacity-50"
          />
        )}
        <button
          type="submit"
          disabled={tunnel.state === "gathering" || (!active && !ready)}
          className={`shrink-0 rounded-lg px-3 py-1.5 text-xs font-medium transition disabled:cursor-not-allowed disabled:opacity-50 ${
            active
              ? "border border-rose-500/30 bg-rose-500/10 text-rose-300 hover:bg-rose-500/20"
              : "bg-accent text-white hover:bg-accent-soft"
          }`}
        >
          {active ? "Cerrar puente" : "Establecer puente"}
        </button>
      </form>

      {!health.mediamtx && !active && (
        <p className="mt-3 text-[11px] text-slate-500">Enciende el motor de video para usar el puente.</p>
      )}
      {message && (
        <p role="alert" className="mt-3 rounded-lg border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
          {message}
        </p>
      )}

      {active && tunnel.qr_svg && (
        <div className="mt-4 flex flex-col gap-4 sm:flex-row">
          <QrPanel svg={tunnel.qr_svg} />
          <div className="min-w-0 flex-1 text-[11px] text-slate-400">
            <p className="text-[10px] uppercase tracking-wide text-slate-500">Sala</p>
            <p className="mb-3 font-mono text-sm text-slate-200">{tunnel.room}</p>
            <p>{tunnel.detail}</p>
            <p className="mt-3 text-[10px] uppercase tracking-wide text-slate-500">Entrada para OBS</p>
            <p className="select-all truncate rounded-lg bg-ink-900/80 p-2 font-mono text-accent-soft">
              rtmp://127.0.0.1:1935/{tunnel.room}
            </p>
            <p className="mt-3 text-slate-500">
              El QR incluye la llave de cifrado: compártelo solo con quien vaya a transmitir.
            </p>
          </div>
        </div>
      )}
    </div>
  );
}
