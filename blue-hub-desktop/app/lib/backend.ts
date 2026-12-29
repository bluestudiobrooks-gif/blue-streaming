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

/// Contrato único que consume la UI. Lo implementan DOS adaptadores
/// independientes: `tauriBackend` (producción) y `demoBackend` (maqueta).
/// La UI nunca sabe cuál usa; lo decide el provider según el Demo Mode.
export interface Backend {
  readonly kind: "tauri" | "demo";
  /// Enciende el motor (idempotente). Rechaza con un mensaje legible si falla.
  startEngine(): Promise<EngineInfo>;
  /// Puente remoto: `server` es el Rendezvous. El QR y el progreso llegan por
  /// `subscribeTunnel`, que entrega también el estado actual al suscribirse.
  openTunnel(server: string): Promise<void>;
  closeTunnel(): Promise<void>;
  subscribeTunnel(cb: (t: TunnelSnapshot) => void): () => void;
  createRoom(nodeId?: string): Promise<RoomCredentials>;
  getHealth(): Promise<HealthReport>;
  listSources(): Promise<Source[]>;
  /// Comunicación bidireccional: el backend EMPUJA el estado de los procesos
  /// (MediaMTX/Cloudflare/Tailscale) en vez de que la UI haga poll. Devuelve
  /// una función para cancelar la suscripción.
  subscribeHealth(cb: (h: HealthReport) => void): () => void;

  /// Mueve las perillas de una fuente: tope de bitrate + autopiloto on/off.
  updateSourceConfig(cfg: SourceConfigUpdate): Promise<void>;

  /// Palanca de emergencia: expulsa una fuente. Devuelve si cortó la conexión.
  kickSource(room: string): Promise<boolean>;

  /// Inyección de retorno: fuerza resolución + FPS en la cámara remota.
  setSourceFormat(cfg: SourceFormatUpdate): Promise<void>;

  /// Motor de Fan-Out (El Flujo Pro): el Hub multiplica el Master PGM hacia
  /// múltiples plataformas. `getProgramStatus` alimenta el Orquestador Pro.
  getProgramStatus(): Promise<ProgramStatus>;
  /// Master GO LIVE / STOP del Fan-Out completo.
  restreamGoLive(live: boolean): Promise<void>;
  addRestreamTarget(input: RestreamInput): Promise<RestreamTarget>;
  removeRestreamTarget(id: string): Promise<void>;
  /// Enciende/apaga el push a un destino sin borrarlo.
  toggleRestreamTarget(id: string, enabled: boolean): Promise<void>;
}
