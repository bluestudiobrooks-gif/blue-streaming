import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";

import type { Backend } from "./backend";
import type {
  EngineInfo,
  HealthReport,
  ProgramStatus,
  RestreamInput,
  RestreamTarget,
  RoomCredentials,
  Source,
  SourceConfigUpdate,
  SourceFormatUpdate,
  TunnelSnapshot,
} from "./types";

/// Escucha un evento y pide además el estado inicial (el evento solo llega cuando
/// algo cambia). El listener se registra ANTES de pedirlo para no perder cambios.
function subscribe<T>(event: string, initial: string, cb: (v: T) => void): () => void {
  let unlisten: UnlistenFn | undefined;
  let cancelled = false;
  let pushed = false;

  listen<T>(event, (e) => {
    pushed = true;
    if (!cancelled) cb(e.payload);
  })
    .then(async (u) => {
      if (cancelled) return u();
      unlisten = u;
      const v = await invoke<T>(initial);
      if (!cancelled && !pushed) cb(v);
    })
    .catch((e) => console.error(`[backend] ${event}`, e));

  return () => {
    cancelled = true;
    unlisten?.();
  };
}

/// Adaptador de PRODUCCIÓN. Solo llama comandos reales del Supervisor Rust.
/// REGLA ESTRICTA: aquí NUNCA hay datos falsos. Si un dato todavía no lo
/// emite el backend, devolvemos vacío y la UI muestra su estado real.
export const tauriBackend: Backend = {
  kind: "tauri",

  startEngine: () => invoke<EngineInfo>("start_engine"),

  openTunnel: (server) => invoke("tunnel_create_room", { server }),
  closeTunnel: () => invoke("tunnel_close"),
  subscribeTunnel: (cb) => subscribe<TunnelSnapshot>("tunnel://state", "tunnel_status", cb),

  createRoom: (nodeId) => invoke<RoomCredentials>("create_room", { nodeId }),

  getHealth: () => invoke<HealthReport>("engine_health"),

  // El backend aún no expone un comando de fuentes (vendrá del control plane
  // vía evento/WS). Hasta entonces, en producción la lista está vacía.
  listSources: async (): Promise<Source[]> => [],

  // Perillas del operador: el Supervisor persiste la config y la empuja al nodo.
  updateSourceConfig: (cfg: SourceConfigUpdate) => invoke("update_source_config", { cfg }),

  // Drop Stream / Kick: revoca llave + corta la conexión SRT en MediaMTX.
  kickSource: (room) => invoke<boolean>("kick_source", { room }),

  // Inyección de retorno: el Supervisor empuja el command:set_format al nodo.
  setSourceFormat: (cfg: SourceFormatUpdate) => invoke("set_source_format", { cfg }),

  // Fan-Out (El Flujo Pro): el Supervisor orquesta un ffmpeg -c copy por destino.
  getProgramStatus: () => invoke<ProgramStatus>("program_status"),
  restreamGoLive: (live) => invoke("restream_go_live", { live }),
  addRestreamTarget: (input: RestreamInput) =>
    invoke<RestreamTarget>("add_restream_target", { input }),
  removeRestreamTarget: (id) => invoke("remove_restream_target", { id }),
  toggleRestreamTarget: (id, enabled) =>
    invoke("toggle_restream_target", { id, enabled }),

  // Comunicación bidireccional real: el Supervisor empuja `health://update`.
  subscribeHealth: (cb) => subscribe<HealthReport>("health://update", "engine_health", cb),
};
