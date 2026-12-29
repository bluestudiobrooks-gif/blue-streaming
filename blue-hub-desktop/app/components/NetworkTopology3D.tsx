"use client";

import { Canvas, useFrame } from "@react-three/fiber";
import { Float, Html, Line, OrbitControls } from "@react-three/drei";
import { useMemo, useRef } from "react";
import * as THREE from "three";

import type { Source, SourceState } from "../lib/types";

const COLOR: Record<SourceState, string> = {
  live: "#34d399",
  unstable: "#fbbf24",
  offline: "#64748b",
};

/// El Hub central: icosaedro emisivo que late suavemente. Es nuestro estudio.
function Hub() {
  const ref = useRef<THREE.Mesh>(null);
  useFrame((state) => {
    if (!ref.current) return;
    const t = state.clock.elapsedTime;
    const s = 1 + Math.sin(t * 1.4) * 0.04;
    ref.current.scale.setScalar(s);
    ref.current.rotation.y = t * 0.25;
    ref.current.rotation.x = t * 0.12;
  });
  return (
    <group>
      <mesh ref={ref}>
        <icosahedronGeometry args={[0.62, 0]} />
        <meshStandardMaterial
          color="#3b82f6"
          emissive="#2563eb"
          emissiveIntensity={0.9}
          metalness={0.3}
          roughness={0.35}
          flatShading
        />
      </mesh>
      {/* Halo wireframe que envuelve al hub. */}
      <mesh>
        <icosahedronGeometry args={[0.92, 0]} />
        <meshBasicMaterial color="#3b82f6" wireframe transparent opacity={0.12} />
      </mesh>
      <Html center position={[0, -1.3, 0]} zIndexRange={[10, 0]}>
        <div className="whitespace-nowrap text-[9px] font-medium uppercase tracking-wider text-slate-400">
          Hub · Estudio
        </div>
      </Html>
    </group>
  );
}

/// Cada nodo móvil (cámara/dron/PTZ) orbita el hub, coloreado por su salud.
function Node({ source, position }: { source: Source; position: THREE.Vector3 }) {
  const ref = useRef<THREE.Mesh>(null);
  const color = COLOR[source.state];
  const active = source.state !== "offline";

  useFrame((state) => {
    if (!ref.current) return;
    const t = state.clock.elapsedTime;
    // Los nodos vivos/inestables laten; los offline quedan quietos y apagados.
    const pulse = active ? 1 + Math.sin(t * (source.state === "unstable" ? 5 : 2.4)) * 0.08 : 1;
    ref.current.scale.setScalar(pulse);
  });

  return (
    <Float speed={active ? 2 : 0} rotationIntensity={0.4} floatIntensity={active ? 0.6 : 0}>
      <group position={position}>
        <mesh ref={ref}>
          <sphereGeometry args={[0.22, 24, 24]} />
          <meshStandardMaterial
            color={color}
            emissive={color}
            emissiveIntensity={active ? 0.85 : 0.15}
            roughness={0.4}
          />
        </mesh>
        <Html center position={[0, 0.45, 0]} zIndexRange={[5, 0]}>
          <div
            className="pointer-events-none whitespace-nowrap rounded px-1 text-[9px] font-medium"
            style={{ color, textShadow: "0 1px 3px rgba(0,0,0,0.8)" }}
          >
            {source.label.split(" — ")[0]}
          </div>
        </Html>
      </group>
    </Float>
  );
}

/// La línea de enrutamiento hub→nodo. Punteada y tenue para los caídos.
function Link({ to, state }: { to: THREE.Vector3; state: SourceState }) {
  const active = state !== "offline";
  return (
    <Line
      points={[new THREE.Vector3(0, 0, 0), to]}
      color={COLOR[state]}
      lineWidth={active ? 1.4 : 0.8}
      transparent
      opacity={active ? 0.55 : 0.18}
      dashed={!active}
      dashSize={0.12}
      gapSize={0.1}
    />
  );
}

function Scene({ sources }: { sources: Source[] }) {
  // Distribuye los nodos en un anillo alrededor del hub (plano XZ, leve Y).
  const placed = useMemo(() => {
    const n = Math.max(sources.length, 1);
    const radius = 2.7;
    return sources.map((s, i) => {
      const a = (i / n) * Math.PI * 2 - Math.PI / 2;
      const y = (i % 2 === 0 ? 1 : -1) * 0.35;
      return { source: s, pos: new THREE.Vector3(Math.cos(a) * radius, y, Math.sin(a) * radius) };
    });
  }, [sources]);

  return (
    <>
      <ambientLight intensity={0.6} />
      <pointLight position={[4, 6, 4]} intensity={60} color="#93c5fd" />
      <pointLight position={[-5, -3, -4]} intensity={25} color="#6366f1" />

      <Hub />
      {placed.map(({ source, pos }) => (
        <group key={source.id}>
          <Link to={pos} state={source.state} />
          <Node source={source} position={pos} />
        </group>
      ))}

      <OrbitControls
        enablePan={false}
        enableZoom
        minDistance={4}
        maxDistance={11}
        autoRotate
        autoRotateSpeed={0.6}
        minPolarAngle={Math.PI / 3}
        maxPolarAngle={Math.PI / 1.7}
      />
    </>
  );
}

export default function NetworkTopology3D({ sources }: { sources: Source[] }) {
  return (
    <Canvas
      dpr={[1, 2]}
      camera={{ position: [0, 1.6, 7], fov: 45 }}
      gl={{ antialias: true, alpha: true }}
      className="cursor-grab active:cursor-grabbing"
    >
      <Scene sources={sources} />
    </Canvas>
  );
}
