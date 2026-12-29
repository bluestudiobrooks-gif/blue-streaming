// Detecta si corremos dentro del WebView de Tauri (v2) o en un navegador suelto.
export const isTauri =
  typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
