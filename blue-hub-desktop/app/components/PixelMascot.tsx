"use client";

import { motion } from "framer-motion";

import type { Source } from "../lib/types";

/// EASTER EGG — solo visible en Demo Mode. "Bit", la mascota pixel-art de Blue
/// Hub, cambia su expresión según la salud de la red SIMULADA. Es nuestro sello.

type Mood = "happy" | "wary" | "sad";

function moodFromSources(sources: Source[]): Mood {
  if (sources.some((s) => s.state === "unstable")) return "wary";
  const anyLive = sources.some((s) => s.state === "live");
  return anyLive ? "happy" : "sad";
}

const PALETTE: Record<Mood, { body: string; cheek: string; word: string }> = {
  happy: { body: "#38bdf8", cheek: "#f9a8d4", word: "¡Todo fluye!" },
  wary: { body: "#fbbf24", cheek: "#fcd34d", word: "Señal inestable…" },
  sad: { body: "#64748b", cheek: "#475569", word: "Sin señales" },
};

// Silueta del cuerpo (10×10): por fila, [xmin, xmax] de celdas rellenas.
const BODY_ROWS: Array<[number, number]> = [
  [3, 6],
  [2, 7],
  [1, 8],
  [1, 8],
  [0, 9],
  [0, 9],
  [1, 8],
  [1, 8],
  [2, 7],
  [3, 6],
];

const CELL = 5;

function bodyCells(): Array<[number, number]> {
  const cells: Array<[number, number]> = [];
  BODY_ROWS.forEach(([min, max], y) => {
    for (let x = min; x <= max; x++) cells.push([x, y]);
  });
  return cells;
}

// Boca por estado de ánimo (lista de celdas [x,y]).
const MOUTH: Record<Mood, Array<[number, number]>> = {
  happy: [[2, 6], [7, 6], [3, 7], [4, 7], [5, 7], [6, 7]],
  wary: [[3, 7], [4, 7], [5, 7], [6, 7]],
  sad: [[3, 7], [4, 7], [5, 7], [6, 7], [2, 8], [7, 8]],
};

function Px({ x, y, fill }: { x: number; y: number; fill: string }) {
  return <rect x={x * CELL} y={y * CELL} width={CELL} height={CELL} fill={fill} />;
}

export function PixelMascot({ sources }: { sources: Source[] }) {
  const mood = moodFromSources(sources);
  const pal = PALETTE[mood];
  const blink = mood === "happy";

  return (
    <motion.div
      className="group fixed bottom-5 right-5 z-50 flex flex-col items-end gap-1.5"
      initial={{ opacity: 0, y: 20 }}
      animate={{ opacity: 1, y: 0 }}
      transition={{ delay: 0.6, duration: 0.5 }}
      title={`Bit · ${pal.word}`}
    >
      {/* Burbuja discreta: solo aparece al pasar el cursor por encima. */}
      <div className="pointer-events-none rounded-md border border-white/10 bg-ink-900/90 px-2 py-1 text-[10px] text-slate-300 opacity-0 backdrop-blur transition-opacity duration-300 group-hover:opacity-100">
        {pal.word}
      </div>

      <motion.div
        animate={{ y: [0, -3, 0] }}
        transition={{ duration: mood === "wary" ? 0.9 : 2.4, repeat: Infinity, ease: "easeInOut" }}
        className="drop-shadow-[0_4px_10px_rgba(0,0,0,0.4)]"
      >
        <svg
          width={10 * CELL}
          height={10 * CELL}
          viewBox={`0 0 ${10 * CELL} ${10 * CELL}`}
          shapeRendering="crispEdges"
          aria-hidden
        >
          {/* Cuerpo */}
          {bodyCells().map(([x, y]) => (
            <Px key={`b${x}-${y}`} x={x} y={y} fill={pal.body} />
          ))}
          {/* Mejillas */}
          <Px x={1} y={5} fill={pal.cheek} />
          <Px x={8} y={5} fill={pal.cheek} />
          {/* Ojos: blanco + pupila (parpadeo solo si está feliz) */}
          <Px x={2} y={4} fill="#0b1320" />
          <Px x={7} y={4} fill="#0b1320" />
          {!blink && (
            <>
              <Px x={3} y={4} fill="#0b1320" />
              <Px x={6} y={4} fill="#0b1320" />
            </>
          )}
          {/* Boca */}
          {MOUTH[mood].map(([x, y]) => (
            <Px key={`m${x}-${y}`} x={x} y={y} fill="#0b1320" />
          ))}
        </svg>
      </motion.div>
    </motion.div>
  );
}
