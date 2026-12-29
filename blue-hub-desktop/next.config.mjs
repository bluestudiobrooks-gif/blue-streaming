/** @type {import('next').NextConfig} */
const nextConfig = {
  // Tauri empaqueta el export estático desde ../out (ver tauri.conf.json).
  output: "export",
  // Sin optimizador de imágenes (no hay servidor Node en runtime).
  images: { unoptimized: true },
  // Rutas relativas para que funcione bajo el protocolo de Tauri.
  trailingSlash: true,
};

export default nextConfig;
