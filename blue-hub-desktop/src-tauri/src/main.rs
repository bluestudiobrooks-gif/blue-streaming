// Evita que aparezca la consola en Windows en release (operación invisible).
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod control_plane;
mod rooms;
mod supervisor;
mod tunnel;

use std::sync::Arc;
use supervisor::Supervisor;
use tauri::{Manager, RunEvent, WindowEvent};

// ── Comandos expuestos al WebView (React) ───────────────────────────────────

/// Enciende el motor de video. Lo llaman el asistente y el botón del panel.
#[tauri::command]
async fn start_engine(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
) -> Result<supervisor::EngineInfo, String> {
    supervisor.start_all().await.map_err(|e| format!("{e:#}"))
}

#[tauri::command]
async fn stop_engine(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
) -> Result<(), String> {
    supervisor.shutdown().await.map_err(|e| e.to_string())
}

/// Alimenta el "Semáforo de Salud" del panel.
#[tauri::command]
async fn engine_health(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
) -> Result<supervisor::HealthReport, String> {
    Ok(supervisor.health().await)
}

/// Crea una sala: genera+almacena la llave efímera y devuelve Deep Link + QR.
#[tauri::command]
fn create_room(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
    node_id: Option<String>,
) -> Result<rooms::RoomCredentials, String> {
    supervisor.create_room(node_id)
}

/// Perillas del operador para una fuente concreta (Source Settings Panel).
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct SourceConfigUpdate {
    room: String,
    /// Tope de bitrate manual en kbps; null = sin tope (autopiloto libre).
    bitrate_cap_kbps: Option<u32>,
    autopilot_enabled: bool,
}

/// Aplica config granular a una transmisión en vivo (tope + autopiloto on/off).
#[tauri::command]
fn update_source_config(supervisor: tauri::State<'_, Arc<Supervisor>>, cfg: SourceConfigUpdate) {
    supervisor.update_source_config(cfg.room, cfg.bitrate_cap_kbps, cfg.autopilot_enabled);
}

/// Expulsa una fuente (Drop Stream / Kick). Devuelve si cortó la conexión viva.
#[tauri::command]
async fn kick_source(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
    room: String,
) -> Result<bool, String> {
    supervisor.kick_source(room).await.map_err(|e| e.to_string())
}

/// Inyección de formato: fuerza resolución + FPS en la cámara remota.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct SourceFormatUpdate {
    room: String,
    width: u32,
    height: u32,
    fps: u32,
}

#[tauri::command]
fn set_source_format(supervisor: tauri::State<'_, Arc<Supervisor>>, cfg: SourceFormatUpdate) {
    supervisor.set_source_format(cfg.room, cfg.width, cfg.height, cfg.fps);
}

// ── Motor de Fan-Out (Restream / El Flujo Pro) ──────────────────────────────

/// Estado del Módulo Master PGM: entrada de OBS + destinos + master live.
#[tauri::command]
async fn program_status(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
) -> Result<control_plane::restream::ProgramStatus, String> {
    Ok(supervisor.restream_status().await)
}

/// Master GO LIVE / STOP del Fan-Out completo.
#[tauri::command]
fn restream_go_live(supervisor: tauri::State<'_, Arc<Supervisor>>, live: bool) {
    supervisor.restream_go_live(live);
}

#[tauri::command]
fn add_restream_target(
    supervisor: tauri::State<'_, Arc<Supervisor>>,
    input: control_plane::restream::RestreamInput,
) -> control_plane::restream::RestreamTarget {
    supervisor.restream_add(input)
}

#[tauri::command]
fn remove_restream_target(supervisor: tauri::State<'_, Arc<Supervisor>>, id: String) {
    supervisor.restream_remove(id);
}

#[tauri::command]
fn toggle_restream_target(supervisor: tauri::State<'_, Arc<Supervisor>>, id: String, enabled: bool) {
    supervisor.restream_toggle(id, enabled);
}

// ── Túnel ICE soberano ("Establecer Puente") ────────────────────────────────

/// "Establecer Puente": descubre candidatos y abre la sala en el Rendezvous. El QR
/// y todo el progreso llegan a la GUI por el evento `tunnel://state`.
#[tauri::command]
async fn tunnel_create_room(
    tunnel: tauri::State<'_, Arc<tunnel::TunnelManager>>,
    server: String,
) -> Result<(), String> {
    tunnel.inner().create_room(&server).await
}

/// Cierra el puente y olvida la sala.
#[tauri::command]
async fn tunnel_close(tunnel: tauri::State<'_, Arc<tunnel::TunnelManager>>) -> Result<(), String> {
    tunnel.close().await;
    Ok(())
}

/// Foto actual del túnel para hidratar el panel al abrir la vista.
#[tauri::command]
fn tunnel_status(
    tunnel: tauri::State<'_, Arc<tunnel::TunnelManager>>,
) -> tunnel::TunnelSnapshot {
    tunnel.snapshot()
}

fn teardown(app_handle: &tauri::AppHandle) {
    if let Some(sup) = app_handle.try_state::<Arc<Supervisor>>() {
        let sup = sup.inner().clone();
        // Bloqueamos a propósito: garantizamos matar los hijos antes de salir.
        tauri::async_runtime::block_on(async move {
            let _ = sup.shutdown().await;
        });
    }
}

fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_shell::init())
        .setup(|app| {
            let handle = app.handle().clone();
            let run_dir = supervisor::paths::run_dir(&handle)?;
            // Si la sesión anterior murió a la fuerza, reapeamos PIDs huérfanos
            // (mediamtx/cloudflared) ANTES de arrancar para no chocar de puerto.
            supervisor::reap_stale_processes(&run_dir);
            let supervisor = Arc::new(Supervisor::new(handle.clone(), run_dir));
            // Latido que empuja `health://update` al WebView ante cada cambio.
            supervisor.start_heartbeat();
            // El túnel comparte el control plane del supervisor para sembrar el
            // path-túnel en MediaMTX (passphrase SRT-AES = PSK). Lo tomamos ANTES
            // de mover `supervisor` al estado gestionado.
            let control = supervisor.control();
            app.manage(supervisor);
            // Subsistema de túnel ICE (paralelo al create_room directo-SRT).
            let tunnel = Arc::new(tunnel::TunnelManager::new(handle.clone(), control));
            app.manage(tunnel);
            Ok(())
        })
        .on_window_event(|window, event| {
            // El usuario cierra la ventana → bajamos todos los sidecars.
            if let WindowEvent::CloseRequested { .. } = event {
                teardown(window.app_handle());
            }
        })
        .invoke_handler(tauri::generate_handler![
            start_engine,
            stop_engine,
            engine_health,
            create_room,
            update_source_config,
            kick_source,
            set_source_format,
            program_status,
            restream_go_live,
            add_restream_target,
            remove_restream_target,
            toggle_restream_target,
            tunnel_create_room,
            tunnel_close,
            tunnel_status
        ])
        .build(tauri::generate_context!())
        .expect("error al construir blue-hub-desktop")
        .run(|app_handle, event| {
            // Red de seguridad: cualquier salida del proceso también limpia.
            if let RunEvent::ExitRequested { .. } = event {
                teardown(app_handle);
            }
        });
}
