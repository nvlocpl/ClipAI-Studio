import type { HeatmapMarker } from '../types/clipai';

interface HeatmapSvgProps {
  markers: HeatmapMarker[];
  durationMs: number;
  highlightStartMs: number;
  highlightEndMs: number;
}

export function HeatmapSvg({
  markers,
  durationMs,
  highlightStartMs,
  highlightEndMs,
}: HeatmapSvgProps) {
  const safeDur = Math.max(durationMs, 1000);
  const startPct = Math.max(0, Math.min(100, (highlightStartMs / safeDur) * 100));
  const endPct = Math.max(startPct + 2, Math.min(100, (highlightEndMs / safeDur) * 100));

  const points = markers.map((m) => {
    const x = Math.max(0, Math.min(320, ((m.startMs + m.durationMs / 2) / safeDur) * 320));
    const y = 48 - Math.max(0, Math.min(1, m.intensity)) * 40;
    return `${x.toFixed(1)},${y.toFixed(1)}`;
  });

  const lineD = points.length ? `M ${points.join(' L ')}` : '';
  const areaD = points.length ? `${lineD} L 320,52 L 0,52 Z` : '';

  return (
    <div className="rounded-xl border-2 border-[#0F172A] bg-[#F8FAFC] p-2">
      <svg viewBox="0 0 320 52" className="block h-14 w-full" aria-label="YouTube Heatmap">
        <rect
          x={(startPct / 100) * 320}
          y={0}
          width={Math.max(4, ((endPct - startPct) / 100) * 320)}
          height={52}
          fill="#86EFAC"
          opacity={0.45}
        />
        {areaD && <path d={areaD} fill="#B7F7D8" opacity={0.7} />}
        {lineD && <path d={lineD} fill="none" stroke="#0F172A" strokeWidth={2.5} strokeLinecap="round" />}
      </svg>
    </div>
  );
}
