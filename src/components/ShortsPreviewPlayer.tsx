import { useEffect, useMemo, useState } from 'react';
import type { CaptionSegment, ReframeMode, SubtitleStyle } from '../types/clipai';

interface ShortsPreviewPlayerProps {
  previewVideoUrl?: string;
  reframeMode: ReframeMode;
  subtitleStyle: SubtitleStyle;
  headlineHook: string;
  watermarkText: string;
  captions: CaptionSegment[];
  isExported: boolean;
}

export function ShortsPreviewPlayer({
  previewVideoUrl,
  reframeMode,
  subtitleStyle,
  headlineHook,
  watermarkText,
  captions,
  isExported,
}: ShortsPreviewPlayerProps) {
  const words = useMemo(() => {
    const first = captions[0]?.translatedText?.trim() || captions[0]?.originalText?.trim() || '';
    return first ? first.split(/\s+/).slice(0, 14) : ['Xem', 'trước', 'khung', '9:16', 'chuẩn', 'Shorts'];
  }, [captions]);

  const [activeIdx, setActiveIdx] = useState(0);

  useEffect(() => {
    setActiveIdx(0);
    const id = setInterval(() => {
      setActiveIdx((prev) => (prev + 1) % words.length);
    }, 380);
    return () => clearInterval(id);
  }, [words]);

  if (isExported && previewVideoUrl) {
    return (
      <div className="mx-auto w-[210px] overflow-hidden rounded-2xl border-2 border-[#0F172A] bg-black shadow-[4px_4px_0_#0F172A]">
        <video
          src={previewVideoUrl}
          controls
          playsInline
          loop
          className="aspect-[9/16] w-full bg-black object-contain"
        />
      </div>
    );
  }

  const chunkStart = Math.floor(activeIdx / 4) * 4;
  const visibleWords = words.slice(chunkStart, chunkStart + 4);

  return (
    <div className="relative mx-auto aspect-[9/16] w-[195px] overflow-hidden rounded-2xl border-2 border-[#0F172A] bg-[#0F172A] text-white shadow-[4px_4px_0_#0F172A]">
      <div
        className="absolute inset-0 scale-110 blur-md"
        style={{
          background: 'radial-gradient(circle at 30% 30%, #2563EB, #1E1B4B 65%, #09090B)',
        }}
      />

      {watermarkText.trim() && (
        <div className="absolute left-2.5 top-2.5 z-10 rounded-md bg-slate-900/75 px-2 py-0.5 text-[10px] font-black">
          {watermarkText.trim()}
        </div>
      )}

      {headlineHook.trim() && (
        <div
          className="absolute inset-x-2.5 top-9 z-10 text-center text-[11px] font-black uppercase leading-tight text-[#FEF08A]"
          style={{ textShadow: '0 2px 3px #000' }}
        >
          {headlineHook.slice(0, 56)}
        </div>
      )}

      {reframeMode === 'SPLIT_TWO_SPEAKERS' ? (
        <div className="absolute inset-0 grid grid-rows-2 gap-0.5 bg-black/80">
          <div className="flex items-center justify-center bg-sky-900/60 text-xs font-extrabold">
            Người nói 1 (Trên)
          </div>
          <div className="flex items-center justify-center bg-indigo-900/60 text-xs font-extrabold">
            Người nói 2 (Dưới)
          </div>
        </div>
      ) : (
        <div className="absolute inset-0 flex items-center justify-center">
          <div
            className={`flex h-28 w-24 flex-col items-center justify-center rounded-2xl border-2 border-emerald-400 bg-slate-800/70 transition-transform ${
              reframeMode === 'AMBIENT_BLUR' ? 'scale-85' : 'scale-100'
            }`}
          >
            <span className="rounded bg-emerald-600 px-1.5 py-0.5 text-[9px] font-black">
              {reframeMode === 'AUTO_FACE_TRACK' ? 'ML Kit 9:16' : 'Nền mờ'}
            </span>
            <span className="mt-2 text-xs font-bold text-slate-200">1080×1920</span>
          </div>
        </div>
      )}

      <div
        className={`absolute inset-x-2.5 bottom-8 z-10 rounded-lg px-2 py-1 text-center text-xs font-black ${
          subtitleStyle === 'PILL_DARK' ? 'bg-slate-900/90' : ''
        }`}
        style={
          subtitleStyle !== 'PILL_DARK'
            ? { textShadow: '-1.5px -1.5px 0 #000, 1.5px -1.5px 0 #000, 0 2px 3px #000' }
            : undefined
        }
      >
        {visibleWords.map((w, idx) => {
          const highlight =
            subtitleStyle !== 'CLEAN_WHITE' && chunkStart + idx === activeIdx;
          return (
            <span
              key={`${chunkStart}-${idx}`}
              className={`mx-0.5 inline-block ${highlight ? 'scale-105 text-[#FFE600]' : 'text-white'}`}
            >
              {w}
            </span>
          );
        })}
      </div>
    </div>
  );
}
