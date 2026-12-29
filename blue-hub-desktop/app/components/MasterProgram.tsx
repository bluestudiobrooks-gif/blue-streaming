"use client";

import { AnimatePresence, motion } from "framer-motion";
import { useCallback, useEffect, useState } from "react";

import { useApp } from "../providers";
import type { ProgramStatus, RestreamPlatform, RestreamStatus, RestreamTarget } from "../lib/types";

const PLATFORMS: { id: RestreamPlatform; label: string }[] = [
  { id: "youtube", label: "YouTube" },
  { id: "facebook", label: "Facebook" },
  { id: "twitch", label: "Twitch" },
  { id: "custom", label: "Custom" },
];

const STATUS_DOT: Record<RestreamStatus, string> = {
  pushing: "#34d399",
  connecting: "#fbbf24",
  retrying: "#fbbf24",
  error: "#fb7185",
  idle: "#64748b",
};

const STATUS_LABEL: Record<RestreamStatus, string> = {
  pushing: "Al aire",
  connecting: "Conectando",
  retrying: "Reintentando",
  error: "Error",
  idle: "En espera",
};

function maskKey(key: string): string {
  if (key.length <= 4) return "••••";
  return "••••" + key.slice(-4);
}

const EMPTY: ProgramStatus = {
  pgmPath: "pgm",
  pgmIngestUrl: "rtmp://127.0.0.1:1935/pgm",
  pgmConnected: false,
  live: false,
  targets: [],
};

export function MasterProgram() {
  const { backend, atCapacity } = useApp();
  const [pgm, setPgm] = useState<ProgramStatus>(EMPTY);
  const [platform, setPlatform] = useState<RestreamPlatform>("youtube");
  const [streamKey, setStreamKey] = useState("");
  const [url, setUrl] = useState("");
  const [busy, setBusy] = useState(false);
  const [copied, setCopied] = useState(false);

  const refresh = useCallback(async () => {
    try {
      setPgm(await backend.getProgramStatus());
    } catch {
      setPgm(EMPTY);
    }
  }, [backend]);

  // El estado del Master PGM se sondea (incluye si OBS está enviando programa).
  useEffect(() => {
    void refresh();
    const id = setInterval(refresh, 2000);
    return () => clearInterval(id);
  }, [refresh]);

  async function copyPgm() {
    await navigator.clipboard.writeText(pgm.pgmIngestUrl);
    setCopied(true);
    setTimeout(() => setCopied(false), 1500);
  }

  async function goLive() {
    await backend.restreamGoLive(!pgm.live);
    await refresh();
  }

  async function add() {
    if (atCapacity) return;
    if (!streamKey.trim()) return;
    if (platform === "custom" && !url.trim()) return;
    setBusy(true);
    try {
      await backend.addRestreamTarget({
        platform,
        streamKey: streamKey.trim(),
        url: platform === "custom" ? url.trim() : undefined,
      });
      setStreamKey("");
      setUrl("");
      await refresh();
    } finally {
      setBusy(false);
    }
  }

  async function toggle(t: RestreamTarget) {
    await backend.toggleRestreamTarget(t.id, !t.enabled);
    await refresh();
  }

  async function remove(t: RestreamTarget) {
    await backend.removeRestreamTarget(t.id);
    await refresh();
  }

  const onAir = pgm.targets.filter((t) => t.status === "pushing").length;

  return (
    <motion.div
      layout
      animate={{
        borderColor: pgm.live ? "rgba(52,211,153,0.45)" : "rgba(255,255,255,0.06)",
        boxShadow: pgm.live
          ? "0 0 40px -8px rgba(52,211,153,0.25)"
          : "0 0 0 0 rgba(0,0,0,0)",
      }}
      className="rounded-2xl border bg-ink-800/60 p-5 backdrop-blur"
    >
      <div className="mb-4 flex items-center justify-between">
        <div className="flex items-center gap-2.5">
          <span className="rounded-md bg-accent/15 px-2 py-1 text-[10px] font-bold uppercase tracking-widest text-accent-soft">
            PGM
          </span>
          <div>
            <h2 className="text-sm font-semibold text-slate-100">Master · Programa</h2>
            <p className="text-[11px] text-slate-500">
              OBS produce → el Hub multiplica a cada destino (Fan-Out, sin recodificar).
            </p>
          </div>
        </div>
        <AnimatePresence>
          {pgm.live && (
            <motion.span
              initial={{ opacity: 0, scale: 0.8 }}
              animate={{ opacity: 1, scale: 1 }}
              exit={{ opacity: 0, scale: 0.8 }}
              className="flex items-center gap-1.5 rounded-full bg-rose-500/15 px-2.5 py-1 text-[11px] font-medium text-rose-300"
            >
              <motion.span
                className="h-1.5 w-1.5 rounded-full bg-rose-400"
                animate={{ opacity: [1, 0.2, 1] }}
                transition={{ duration: 1.2, repeat: Infinity }}
              />
              EN VIVO · {onAir} destino{onAir === 1 ? "" : "s"}
            </motion.span>
          )}
        </AnimatePresence>
      </div>

      {/* Entrada de OBS + GO LIVE */}
      <div className="mb-4 flex flex-col gap-3 rounded-xl bg-ink-900/50 p-3 sm:flex-row sm:items-center">
        <div className="min-w-0 flex-1">
          <div className="mb-1 flex items-center gap-2">
            <motion.span
              className="h-2 w-2 rounded-full"
              animate={{
                backgroundColor: pgm.pgmConnected ? "#34d399" : "#64748b",
                boxShadow: pgm.pgmConnected ? "0 0 8px 1px rgba(52,211,153,0.6)" : "none",
              }}
            />
            <span className="text-[10px] uppercase tracking-wide text-slate-500">
              Entrada de OBS · {pgm.pgmConnected ? "programa recibido" : "esperando programa"}
            </span>
          </div>
          <div className="flex items-center gap-2">
            <p className="min-w-0 flex-1 truncate rounded-lg bg-ink-900 p-2 font-mono text-[11px] text-accent-soft">
              {pgm.pgmIngestUrl}
            </p>
            <button
              onClick={copyPgm}
              className="shrink-0 rounded-lg border border-white/10 px-2 py-1.5 text-[11px] text-slate-300 transition hover:bg-white/5"
            >
              {copied ? "✓" : "Copiar"}
            </button>
          </div>
        </div>
        <button
          type="button"
          onClick={goLive}
          disabled={!pgm.pgmConnected && !pgm.live}
          className={`shrink-0 rounded-xl px-5 py-3 text-sm font-bold tracking-wide transition disabled:cursor-not-allowed disabled:opacity-40 ${
            pgm.live
              ? "bg-rose-500/90 text-white hover:bg-rose-500"
              : "bg-emerald-500 text-ink-900 hover:bg-emerald-400"
          }`}
        >
          {pgm.live ? "DETENER" : "GO LIVE"}
        </button>
      </div>

      {/* Alta de destino */}
      <div className="mb-3 flex flex-col gap-2 sm:flex-row sm:items-center">
        <div className="flex shrink-0 gap-1">
          {PLATFORMS.map((p) => (
            <button
              key={p.id}
              type="button"
              onClick={() => setPlatform(p.id)}
              className={`rounded-md px-2 py-1.5 text-[11px] transition ${
                platform === p.id ? "bg-accent text-white" : "bg-white/5 text-slate-300 hover:bg-white/10"
              }`}
            >
              {p.label}
            </button>
          ))}
        </div>
        <div className="flex min-w-0 flex-1 flex-col gap-2 sm:flex-row">
          {platform === "custom" && (
            <input
              value={url}
              onChange={(e) => setUrl(e.target.value)}
              placeholder="rtmp://servidor/app"
              className="min-w-0 flex-1 rounded-md border border-white/10 bg-ink-900 px-2.5 py-1.5 font-mono text-[11px] text-slate-200 outline-none placeholder:text-slate-600 focus:border-accent/50"
            />
          )}
          <input
            value={streamKey}
            onChange={(e) => setStreamKey(e.target.value)}
            placeholder="Pega tu Stream Key…"
            type="password"
            className="min-w-0 flex-1 rounded-md border border-white/10 bg-ink-900 px-2.5 py-1.5 font-mono text-[11px] text-slate-200 outline-none placeholder:text-slate-600 focus:border-accent/50"
          />
          <button
            type="button"
            onClick={add}
            disabled={busy || !streamKey.trim() || atCapacity}
            title={atCapacity ? "Límite de recursos alcanzado" : undefined}
            className="shrink-0 rounded-md bg-accent px-3 py-1.5 text-[11px] font-medium text-white transition hover:bg-accent-soft disabled:cursor-not-allowed disabled:opacity-40"
          >
            {atCapacity ? "Recursos al límite" : "+ Destino"}
          </button>
        </div>
      </div>

      {/* Resource Guardrail: no se admiten más destinos sin liberar ancho de banda. */}
      {atCapacity && (
        <p className="mb-3 rounded-lg border border-amber-500/30 bg-amber-500/10 p-3 text-[11px] text-amber-200">
          Límite de recursos alcanzado. Detenga un restream para liberar ancho
          de banda antes de añadir otro destino.
        </p>
      )}

      {/* Destinos del Fan-Out */}
      {pgm.targets.length === 0 ? (
        <p className="text-xs text-slate-600">
          Sin destinos. Pega una Stream Key de YouTube o Facebook y pulsa GO LIVE.
        </p>
      ) : (
        <ul className="flex flex-col gap-2">
          <AnimatePresence initial={false}>
            {pgm.targets.map((t) => (
              <motion.li
                key={t.id}
                layout
                initial={{ opacity: 0, y: 8 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, x: -10 }}
                transition={{ type: "spring", stiffness: 300, damping: 28 }}
                className="flex items-center gap-3 rounded-xl border border-white/5 bg-ink-900/40 px-3 py-2.5"
              >
                <motion.span
                  className="h-2 w-2 shrink-0 rounded-full"
                  animate={{
                    backgroundColor: STATUS_DOT[t.status],
                    boxShadow:
                      t.status === "pushing"
                        ? "0 0 8px 1px rgba(52,211,153,0.6)"
                        : "0 0 0 0 transparent",
                  }}
                />
                <div className="min-w-0 flex-1">
                  <p className="truncate text-xs font-medium text-slate-200">{t.label}</p>
                  <p className="truncate font-mono text-[10px] text-slate-500">
                    {t.url} · {maskKey(t.streamKey)}
                  </p>
                </div>
                <span className="shrink-0 text-[10px] text-slate-400">{STATUS_LABEL[t.status]}</span>
                <button
                  type="button"
                  onClick={() => toggle(t)}
                  className={`shrink-0 rounded-md px-2 py-1 text-[10px] transition ${
                    t.enabled
                      ? "bg-emerald-500/15 text-emerald-300 hover:bg-emerald-500/25"
                      : "bg-white/5 text-slate-400 hover:bg-white/10"
                  }`}
                >
                  {t.enabled ? "Activo" : "Pausado"}
                </button>
                <button
                  type="button"
                  onClick={() => remove(t)}
                  className="shrink-0 rounded-md px-1.5 py-1 text-[10px] text-slate-500 transition hover:text-rose-300"
                  aria-label="Eliminar destino"
                >
                  ✕
                </button>
              </motion.li>
            ))}
          </AnimatePresence>
        </ul>
      )}
    </motion.div>
  );
}
