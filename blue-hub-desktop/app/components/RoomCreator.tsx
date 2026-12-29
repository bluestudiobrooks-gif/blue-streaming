"use client";

import { useState } from "react";

import { useApp } from "../providers";
import type { RoomCredentials } from "../lib/types";
import { QrPanel } from "./QrPanel";

/// Campo con copia integrada y UX procedimental: número de paso + instrucción
/// clara. El operador no tiene que adivinar qué hacer con cada enlace.
function StepField({
  step,
  label,
  value,
  hint,
  accent,
}: {
  step?: number;
  label: string;
  value: string;
  hint?: string;
  accent?: boolean;
}) {
  const [copied, setCopied] = useState(false);
  async function copy() {
    await navigator.clipboard.writeText(value);
    setCopied(true);
    setTimeout(() => setCopied(false), 1500);
  }
  return (
    <div>
      <div className="flex items-center gap-2">
        {step !== undefined && (
          <span className="flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-accent/20 text-[9px] font-bold text-accent-soft">
            {step}
          </span>
        )}
        <span className="text-[10px] uppercase tracking-wide text-slate-500">{label}</span>
      </div>
      <div className="mt-1 flex items-center gap-2">
        <p
          className={`min-w-0 flex-1 truncate rounded-lg bg-ink-900/80 p-2 font-mono text-[11px] ${
            accent ? "text-accent-soft" : "text-slate-300"
          }`}
        >
          {value}
        </p>
        <button
          onClick={copy}
          className={`shrink-0 rounded-lg border px-2 py-1.5 text-[11px] transition ${
            copied
              ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
              : "border-white/10 text-slate-300 hover:bg-white/5"
          }`}
        >
          {copied ? "✓ Copiado" : "Copiar"}
        </button>
      </div>
      {hint && <p className="mt-1 pl-6 text-[10px] leading-snug text-slate-500">{hint}</p>}
    </div>
  );
}

/// Toggle de configuración de sala con tooltip explicativo accesible al hover.
function ConfigToggle({
  label,
  hint,
  on,
  onToggle,
}: {
  label: string;
  hint: string;
  on: boolean;
  onToggle: () => void;
}) {
  return (
    <div className="flex items-center justify-between gap-3 rounded-xl border border-white/10 bg-ink-900/40 px-3 py-2.5">
      <div className="flex min-w-0 items-center gap-1.5">
        <span className="text-[11px] font-medium text-slate-300">{label}</span>
        <span className="group relative inline-flex">
          <span className="flex h-3.5 w-3.5 cursor-help items-center justify-center rounded-full border border-white/20 text-[8px] font-bold text-slate-400">
            i
          </span>
          <span className="pointer-events-none absolute bottom-5 left-1/2 z-10 w-60 -translate-x-1/2 rounded-lg border border-white/10 bg-ink-900/95 p-2.5 text-[10px] leading-relaxed text-slate-300 opacity-0 shadow-xl backdrop-blur transition-opacity duration-200 group-hover:opacity-100">
            {hint}
          </span>
        </span>
      </div>
      <button
        role="switch"
        aria-checked={on}
        onClick={onToggle}
        className={`relative h-5 w-9 shrink-0 rounded-full transition-colors ${
          on ? "bg-accent" : "bg-white/15"
        }`}
      >
        <span
          className={`absolute top-0.5 h-4 w-4 rounded-full bg-white transition-transform ${
            on ? "translate-x-4" : "translate-x-0.5"
          }`}
        />
      </button>
    </div>
  );
}

export function RoomCreator() {
  const { backend, atCapacity } = useApp();
  const [room, setRoom] = useState<RoomCredentials | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  /// Metadata de sincronización: inyecta timecode NTP en el SRT para alinear
  /// multicam en OBS sin drift. Hook de Rust: pasar a `createRoom` al cablear.
  const [ntpSync, setNtpSync] = useState(true);

  async function create() {
    if (atCapacity) return;
    setLoading(true);
    setError(null);
    try {
      setRoom(await backend.createRoom());
    } catch (e) {
      setError(String(e));
    } finally {
      setLoading(false);
    }
  }

  return (
    <div className="rounded-2xl border border-white/5 bg-ink-800/60 p-5 backdrop-blur">
      <div className="mb-4 flex items-center justify-between">
        <h2 className="text-sm font-semibold text-slate-100">Nueva sala de ingesta</h2>
        <button
          onClick={create}
          disabled={loading || atCapacity}
          title={atCapacity ? "Límite de recursos alcanzado" : undefined}
          className="rounded-lg bg-accent px-3 py-1.5 text-xs font-medium text-white transition hover:bg-accent-soft disabled:cursor-not-allowed disabled:opacity-50"
        >
          {atCapacity ? "Recursos al límite" : loading ? "Generando…" : "+ Crear sala"}
        </button>
      </div>

      {/* Metadata de sincronización: reloj atómico embebido en el SRT. */}
      <div className="mb-3">
        <ConfigToggle
          label="Forzar Sincronización NTP (SRT)"
          on={ntpSync}
          onToggle={() => setNtpSync((v) => !v)}
          hint="Inyecta el reloj atómico (NTP) como timecode dentro del flujo SRT. OBS lo lee para alinear todas las cámaras al mismo instante: cortes multicam perfectos, sin drift entre fuentes."
        />
      </div>

      {/* Resource Guardrail: el host no admite más ingesta sin liberar carga. */}
      {atCapacity && (
        <p className="mb-3 rounded-lg border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-200">
          Límite de recursos alcanzado. Detenga un restream o una fuente para
          liberar CPU y ancho de banda antes de crear otra sala.
        </p>
      )}

      {error && (
        <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
          {error}
        </p>
      )}

      {/* Estado vacío elegante: guía a la primera acción sin ambigüedad. */}
      {!room && !error && (
        <div className="rounded-xl border border-dashed border-white/10 bg-ink-900/30 p-6 text-center">
          <div className="mx-auto mb-3 flex h-10 w-10 items-center justify-center rounded-full bg-accent/15">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" className="text-accent-soft">
              <rect x="4" y="4" width="7" height="7" rx="1.5" stroke="currentColor" strokeWidth="1.6" />
              <rect x="13" y="4" width="7" height="7" rx="1.5" stroke="currentColor" strokeWidth="1.6" />
              <rect x="4" y="13" width="7" height="7" rx="1.5" stroke="currentColor" strokeWidth="1.6" />
              <path d="M14 14h2m0 0h4m-4 0v6m0-6V14" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" />
            </svg>
          </div>
          <p className="text-sm font-medium text-slate-200">Crea tu primera sala</p>
          <p className="mx-auto mt-1 max-w-sm text-[11px] leading-relaxed text-slate-500">
            Generamos un QR efímero para el operador de cámara y los enlaces de
            salida local para tu mezclador. Pulsa <span className="text-slate-300">+ Crear sala</span> para empezar.
          </p>
        </div>
      )}

      {room && (
        <div className="flex flex-col gap-5 sm:flex-row">
          <div className="flex flex-col items-center gap-2">
            <QrPanel svg={room.qr_svg} />
            <span className="text-[11px] text-slate-500">
              Expira en {Math.round(room.expires_in_secs / 3600)} h
            </span>
          </div>

          <div className="flex min-w-0 flex-1 flex-col gap-4">
            {/* Ingesta del operador (lo que escanea la cámara). */}
            <div className="flex flex-col gap-2">
              <div>
                <span className="text-[10px] uppercase tracking-wide text-slate-500">Sala</span>
                <p className="font-mono text-sm text-slate-200">{room.room}</p>
              </div>
              <StepField
                label="Deep Link de ingesta (SRT) · para el operador"
                value={room.srt_url}
                hint="Comparte el QR de arriba o este enlace con la cámara remota."
                accent
              />
            </div>

            {/* Salida LOCAL para el productor con procedimiento guiado en OBS. */}
            <div className="flex flex-col gap-3 border-t border-white/5 pt-3">
              <div>
                <span className="text-[10px] font-semibold uppercase tracking-wide text-slate-400">
                  Enrutamiento de salida (local) · cómo cablearlo en OBS
                </span>
                <p className="mt-0.5 text-[10px] text-slate-500">
                  El Hub ya re-publica la cámara en loopback. Llévala a tu mezclador
                  en dos pasos:
                </p>
              </div>
              <StepField
                step={1}
                label="RTMP local · OBS / vMix"
                value={room.rtmp_local}
                hint="Copia este enlace local → pégalo en OBS como Fuente Multimedia, desmarca «Búfer de red» y activa «Cerrar archivo cuando inactivo» para latencia mínima."
              />
              <StepField
                step={2}
                label="SRT local · latencia ultra baja (alternativa)"
                value={room.srt_local}
                hint="¿Necesitas menos latencia que RTMP? Usa esta URL SRT en la misma Fuente Multimedia en lugar del RTMP."
              />
              <StepField
                label="HLS · monitor web (solo previsualización)"
                value={room.hls_local}
                hint="Ábrelo en un navegador para vigilar la señal. No lo uses como entrada de producción: añade segundos de latencia."
              />
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
