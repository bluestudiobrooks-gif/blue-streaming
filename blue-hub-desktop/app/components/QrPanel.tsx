// El QR llega como SVG ya renderizado (backend Rust en producción, lib qrcode
// en demo). Solo lo inyectamos: cero canvas, cero raster en el WebView.
export function QrPanel({ svg }: { svg: string }) {
  return (
    <div
      className="qr-svg h-[220px] w-[220px] rounded-xl bg-white p-2"
      dangerouslySetInnerHTML={{ __html: svg }}
    />
  );
}
