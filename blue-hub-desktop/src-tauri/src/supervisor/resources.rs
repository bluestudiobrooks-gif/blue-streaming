//! Escudo del Sistema: medición REAL de CPU/RAM del host con `sysinfo`.
//!
//! El Supervisor muestrea estos recursos en cada latido de salud y deriva
//! `at_capacity`. La UI usa ese flag para bloquear acciones nuevas (crear sala,
//! añadir destino de restream) ANTES de que el Hub se sature y comprometa la
//! Directiva Suprema: Estabilidad Brutal + Bajo Consumo.
//!
//! Requiere `sysinfo = "0.32"` en Cargo.toml (API `global_cpu_usage`).

use std::sync::Mutex;

use sysinfo::System;

/// Umbral por encima del cual el Hub deja de aceptar carga nueva (espejo del
/// `CAPACITY_THRESHOLD` del frontend en types.ts).
pub const CAPACITY_THRESHOLD: u8 = 85;

/// Subida total aprovisionada que asumimos para derivar el % de ancho de banda.
/// En producción se calibra con un speedtest inicial o lo fija el usuario en
/// ajustes; aquí es una cota conservadora.
const UPLINK_CAP_KBPS: u32 = 25_000;

/// Bitrate de PGM por destino (≈ salida final de OBS). Como el Fan-Out hace
/// `-c copy`, cada pusher consume aproximadamente este caudal de subida.
const PGM_BITRATE_KBPS: u32 = 6_000;

/// Muestra puntual de carga del host, ya normalizada a 0-100.
pub struct ResourceSample {
    pub cpu: u8,
    pub ram: u8,
    pub bandwidth: u8,
    pub at_capacity: bool,
}

/// Envuelve un `sysinfo::System` reutilizable. Refrescar de forma incremental es
/// barato; recrear el `System` en cada muestra no lo es.
pub struct ResourceMonitor {
    sys: Mutex<System>,
}

impl ResourceMonitor {
    pub fn new() -> Self {
        let mut sys = System::new();
        // Primer refresco: sysinfo necesita dos lecturas separadas en el tiempo
        // para calcular el % de CPU. El latido (1.5 s) provee ese intervalo.
        sys.refresh_cpu_usage();
        sys.refresh_memory();
        Self { sys: Mutex::new(sys) }
    }

    /// Muestrea CPU/RAM reales y deriva el ancho de banda desde los pushers
    /// activos del Fan-Out. `active_pushers` lo aporta `Restream::active_push_count`.
    pub fn sample(&self, active_pushers: usize) -> ResourceSample {
        let mut sys = self.sys.lock().unwrap();
        sys.refresh_cpu_usage();
        sys.refresh_memory();

        let cpu = sys.global_cpu_usage().round().clamp(0.0, 100.0) as u8;
        let ram = if sys.total_memory() > 0 {
            ((sys.used_memory() as f64 / sys.total_memory() as f64) * 100.0).round() as u8
        } else {
            0
        };

        // Ancho de banda: caudal estimado del Fan-Out contra la subida aprovisionada.
        let used_kbps = active_pushers as u32 * PGM_BITRATE_KBPS;
        let bandwidth = ((used_kbps as f64 / UPLINK_CAP_KBPS as f64) * 100.0)
            .round()
            .clamp(0.0, 100.0) as u8;

        let at_capacity = cpu >= CAPACITY_THRESHOLD
            || ram >= CAPACITY_THRESHOLD
            || bandwidth >= CAPACITY_THRESHOLD;

        ResourceSample { cpu, ram, bandwidth, at_capacity }
    }
}

impl Default for ResourceMonitor {
    fn default() -> Self {
        Self::new()
    }
}
