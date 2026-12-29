//! Autopiloto de Degradación.
//! Hace polling a /v3/srtconns/list de MediaMTX. Si packetsReceivedLoss sube
//! de forma sostenida (Starlink flaqueando), ordena al nodo bajar bitrate.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::Deserialize;

use super::protocol::Envelope;
use super::ControlPlane;

const TICK: Duration = Duration::from_secs(1);
/// Pérdida (pkts) por tick que consideramos peligrosa.
const LOSS_DELTA_TRIGGER: u64 = 50;
/// Ticks malos consecutivos antes de actuar (histéresis anti-falsos-positivos).
const STRIKES_TO_DEGRADE: u8 = 3;
/// Espera entre degradaciones de una misma sala.
const COOLDOWN: Duration = Duration::from_secs(8);
const CEIL_START_KBPS: u32 = 6000;
const CEIL_FLOOR_KBPS: u32 = 800;
const STEP: f32 = 0.6; // cada degradación deja el 60% del techo previo

#[derive(Deserialize)]
struct SrtConnList {
    items: Vec<SrtConn>,
}

#[derive(Deserialize)]
struct SrtConn {
    #[serde(default)]
    path: String,
    #[serde(default)]
    state: String,
    #[serde(default, rename = "packetsReceivedLoss")]
    loss: u64,
    #[serde(default, rename = "mbpsReceiveRate")]
    mbps_receive_rate: f64,
}

struct PathState {
    prev_loss: u64,
    strikes: u8,
    ceil_kbps: u32,
    last_action: Option<Instant>,
}

pub async fn run(cp: Arc<ControlPlane>) {
    let client = reqwest::Client::new();
    let url = format!("{}/v3/srtconns/list", cp.mediamtx_api());
    let mut tracked: HashMap<String, PathState> = HashMap::new();
    let mut ticker = tokio::time::interval(TICK);

    loop {
        ticker.tick().await;

        // MediaMTX puede no haber levantado aún o no tener conexiones: no es error.
        let list: SrtConnList = match client.get(&url).send().await {
            Ok(resp) => match resp.error_for_status() {
                Ok(ok) => match ok.json().await {
                    Ok(j) => j,
                    Err(_) => continue,
                },
                Err(_) => continue,
            },
            Err(_) => continue,
        };

        for c in list.items.iter().filter(|c| c.state == "publish") {
            // El operador pudo tomar control manual: el Autopiloto se aparta.
            if !cp.autopilot_enabled(&c.path) {
                if let Some(st) = tracked.get_mut(&c.path) {
                    st.strikes = 0; // no acumules sospechas mientras está en manual
                }
                continue;
            }

            let manual_cap = cp.source_config(&c.path).bitrate_cap_kbps;

            let st = tracked.entry(c.path.clone()).or_insert(PathState {
                prev_loss: c.loss,
                strikes: 0,
                ceil_kbps: CEIL_START_KBPS,
                last_action: None,
            });

            // Nunca subimos por encima del tope manual del operador.
            if let Some(cap) = manual_cap {
                st.ceil_kbps = st.ceil_kbps.min(cap);
            }

            let delta = c.loss.saturating_sub(st.prev_loss);
            st.prev_loss = c.loss;

            if delta >= LOSS_DELTA_TRIGGER {
                st.strikes = st.strikes.saturating_add(1);
            } else {
                st.strikes = 0; // recuperación: reinicia el contador
            }

            let cooled = st.last_action.map_or(true, |t| t.elapsed() >= COOLDOWN);
            if st.strikes >= STRIKES_TO_DEGRADE && cooled && st.ceil_kbps > CEIL_FLOOR_KBPS {
                // Búfer SRT vaciándose → baja un escalón el techo de bitrate.
                st.ceil_kbps = ((st.ceil_kbps as f32 * STEP) as u32).max(CEIL_FLOOR_KBPS);
                st.strikes = 0;
                st.last_action = Some(Instant::now());

                let node = cp.node_id_for(&c.path).unwrap_or_default();
                let cmd = Envelope::degrade(
                    &c.path,
                    &node,
                    cp.next_seq(),
                    st.ceil_kbps,
                    "srt_recv_buffer_drain",
                );
                let sent = cp.send_to_room(&c.path, cmd);
                eprintln!(
                    "[autopilot] DEGRADE room={} -> {} kbps (loss +{}/s, rx {:.1} Mbps) sent={}",
                    c.path, st.ceil_kbps, delta, c.mbps_receive_rate, sent
                );
            }
        }
    }
}
