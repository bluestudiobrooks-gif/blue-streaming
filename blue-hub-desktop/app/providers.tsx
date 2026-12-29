"use client";

import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from "react";

import type { Backend } from "./lib/backend";
import { demoBackend } from "./lib/demo-adapter";
import { isTauri } from "./lib/env";
import { tauriBackend } from "./lib/tauri-adapter";
import {
  CAPACITY_THRESHOLD,
  type HealthReport,
  type WizardPhase,
  type Workflow,
} from "./lib/types";

interface AppState {
  demoMode: boolean;
  toggleDemo: () => void;
  backend: Backend;
  phase: WizardPhase;
  setPhase: (p: WizardPhase) => void;
  /// Modo de operación elegido en el Launchpad. Decide qué secciones del
  /// Dashboard se montan (estudio completo / solo router / solo distribuidor).
  workflow: Workflow;
  setWorkflow: (w: Workflow) => void;
  /// Salud del host EMPUJADA por el backend (fuente única de verdad).
  health: HealthReport;
  /// Derivado del Resource Guardrail: bloquea acciones nuevas si true.
  atCapacity: boolean;
}

const INITIAL_HEALTH: HealthReport = {
  mediamtx: false,
  cloudflared: false,
  tailscale: false,
  cpuPercent: 0,
  ramPercent: 0,
  bandwidthPercent: 0,
  atCapacity: false,
};

const Ctx = createContext<AppState | null>(null);

export function Providers({ children }: { children: ReactNode }) {
  // En navegador (sin Tauri) arrancamos en Demo; dentro de la app, producción.
  const [demoMode, setDemoMode] = useState<boolean>(!isTauri);
  // El HTML estático se genera sin saber si correrá en Tauri. No pintamos hasta
  // montar: así React no hereda la versión demo dentro de la app real.
  const [mounted, setMounted] = useState(false);
  useEffect(() => setMounted(true), []);
  const [phase, setPhase] = useState<WizardPhase>("welcome");
  const [workflow, setWorkflow] = useState<Workflow>("studio");
  const [health, setHealth] = useState<HealthReport>(INITIAL_HEALTH);

  // Cambiar el adaptador NO toca la lógica de UI: solo intercambia la fuente.
  const backend = useMemo<Backend>(
    () => (demoMode ? demoBackend : tauriBackend),
    [demoMode]
  );

  // Suscripción ÚNICA a la salud: el backend la empuja, no hacemos poll.
  // Centralizarla aquí evita suscripciones duplicadas y da una verdad común
  // al Semáforo, al Escudo de Recursos y a cada panel.
  useEffect(() => backend.subscribeHealth(setHealth), [backend]);

  // El backend ya deriva atCapacity, pero recalculamos por si un adaptador
  // antiguo no lo trae: el Guardrail nunca debe quedar ciego.
  const atCapacity =
    health.atCapacity ||
    health.cpuPercent >= CAPACITY_THRESHOLD ||
    health.ramPercent >= CAPACITY_THRESHOLD ||
    health.bandwidthPercent >= CAPACITY_THRESHOLD;

  const value = useMemo<AppState>(
    () => ({
      demoMode,
      toggleDemo: () => setDemoMode((v) => !v),
      backend,
      phase,
      setPhase,
      workflow,
      setWorkflow,
      health,
      atCapacity,
    }),
    [demoMode, backend, phase, workflow, health, atCapacity]
  );

  return <Ctx.Provider value={value}>{mounted ? children : null}</Ctx.Provider>;
}

export function useApp(): AppState {
  const c = useContext(Ctx);
  if (!c) throw new Error("useApp debe usarse dentro de <Providers>");
  return c;
}
