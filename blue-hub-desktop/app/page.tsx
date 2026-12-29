"use client";

import { motion } from "framer-motion";

import { Dashboard } from "./dashboard/Dashboard";
import { Launchpad } from "./launchpad/Launchpad";
import { useApp } from "./providers";
import { Wizard } from "./wizard/Wizard";

/// Enrutado de arranque por fase: el wizard prepara el estudio, el Launchpad
/// audita el host y elige el flujo de trabajo, y por fin se monta el Dashboard.
function screenFor(phase: string): { key: string; node: JSX.Element } {
  if (phase === "ready") return { key: "dashboard", node: <Dashboard /> };
  if (phase === "launchpad") return { key: "launchpad", node: <Launchpad /> };
  return { key: "wizard", node: <Wizard /> };
}

export default function Home() {
  const { phase } = useApp();
  const { key, node } = screenFor(phase);

  // Crossfade simple por remontaje (key). Evitamos AnimatePresence mode="wait"
  // aquí: con el chunk 3D cargándose de forma diferida se quedaba atascado.
  return (
    <motion.div
      key={key}
      initial={{ opacity: 0, scale: 0.99 }}
      animate={{ opacity: 1, scale: 1 }}
      transition={{ duration: 0.5, ease: [0.22, 1, 0.36, 1] }}
    >
      {node}
    </motion.div>
  );
}
