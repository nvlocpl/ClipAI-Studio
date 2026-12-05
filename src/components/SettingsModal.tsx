import { useState } from 'react';
import { RefreshCw, X } from 'lucide-react';
import type { OtaState } from '../services/otaUpdate';
import type { StudioSettings } from '../types/clipai';

interface SettingsModalProps {
  open: boolean;
  settings: StudioSettings;
  otaState: OtaState;
  onCheckOta: () => void;
  onApplyOta: () => void;
  onSave: (next: StudioSettings) => void;
  onClose: () => void;
}

export function SettingsModal({
  open,
  settings,
  otaState,
  onCheckOta,
  onApplyOta,
  onSave,
  onClose,
}: SettingsModalProps) {
  const [local, setLocal] = useState<StudioSettings>(settings);

  if (!open) return null;

  return (
    <div
      className="fixed inset-0 z-50 flex items-end justify-center bg-slate-900/55 p-3 sm:items-center"
      onClick={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div className="neo-box max-h-[88vh] w-full max-w-md overflow-y-auto bg-[#FFFDF7] p-4">
        <div className="mb-3 flex items-center justify-between">
          <h2 className="text-lg font-black">Cài đặt</h2>
          <button
            type="button"
            onClick={onClose}
            className="neo-btn bg-white px-2.5 py-1.5 text-xs font-extrabold"
            aria-label="Đóng"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="space-y-3">
          {/* Live OTA Card */}
          <div className="rounded-xl border-2 border-[#0F172A] bg-[#B7F7D8] p-3">
            <div className="flex items-center justify-between">
              <span className="text-sm font-black">Cập nhật OTA (Không cần APK)</span>
              <span className="rounded-full border border-[#0F172A] bg-white px-2 py-0.5 text-[11px] font-black">
                v{otaState.currentVersion}
              </span>
            </div>

            {otaState.message && (
              <p className="mt-1.5 text-xs font-bold text-[#0F172A]">{otaState.message}</p>
            )}

            <div className="mt-2.5 flex gap-2">
              <button
                type="button"
                onClick={onCheckOta}
                disabled={otaState.status === 'checking' || otaState.status === 'downloading'}
                className="neo-btn flex flex-1 items-center justify-center gap-1.5 bg-[#FEF08A] py-2 text-xs font-black"
              >
                <RefreshCw className="h-3.5 w-3.5" />
                {otaState.status === 'checking' ? 'Đang kiểm tra...' : 'Kiểm tra OTA'}
              </button>

              {otaState.status === 'ready-to-apply' && (
                <button
                  type="button"
                  onClick={onApplyOta}
                  className="neo-btn flex-1 bg-[#0F172A] py-2 text-xs font-black text-white"
                >
                  Cài đặt ngay
                </button>
              )}
            </div>
          </div>

          <label className="block">
            <span className="text-xs font-extrabold">Nhãn kênh / Watermark</span>
            <input
              type="text"
              value={local.watermarkText}
              onChange={(e) => setLocal({ ...local, watermarkText: e.target.value })}
              className="mt-1 w-full rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2 text-sm font-bold outline-none"
            />
          </label>

          <div>
            <div className="flex justify-between text-xs font-extrabold">
              <span>Tốc độ đọc giọng Việt</span>
              <span>{local.voiceSpeed.toFixed(2)}x</span>
            </div>
            <input
              type="range"
              min={0.9}
              max={1.4}
              step={0.05}
              value={local.voiceSpeed}
              onChange={(e) => setLocal({ ...local, voiceSpeed: Number(e.target.value) })}
              className="mt-1 w-full accent-[#0F172A]"
            />
          </div>

          <div>
            <div className="flex justify-between text-xs font-extrabold">
              <span>Âm lượng nhạc gốc (Ducking)</span>
              <span>{local.bgmDuckPercent}%</span>
            </div>
            <input
              type="range"
              min={0}
              max={80}
              step={5}
              value={local.bgmDuckPercent}
              onChange={(e) => setLocal({ ...local, bgmDuckPercent: Number(e.target.value) })}
              className="mt-1 w-full accent-[#0F172A]"
            />
          </div>

          <label className="flex items-center justify-between rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2">
            <span className="text-xs font-extrabold">Chèn tiêu đề Hook đầu video</span>
            <input
              type="checkbox"
              checked={local.topHeadlineEnabled}
              onChange={(e) => setLocal({ ...local, topHeadlineEnabled: e.target.checked })}
              className="h-4 w-4 accent-[#0F172A]"
            />
          </label>

          <label className="flex items-center justify-between rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2">
            <span className="text-xs font-extrabold">Tăng nét CAS + 24Mbps</span>
            <input
              type="checkbox"
              checked={local.preferCasSharpen}
              onChange={(e) => setLocal({ ...local, preferCasSharpen: e.target.checked })}
              className="h-4 w-4 accent-[#0F172A]"
            />
          </label>

          <label className="block">
            <span className="text-xs font-extrabold">Repo OTA GitHub (owner/repo)</span>
            <input
              type="text"
              value={local.otaRepoSlug}
              onChange={(e) => setLocal({ ...local, otaRepoSlug: e.target.value })}
              placeholder="nvlocpl/ClipAI-Studio"
              className="mt-1 w-full rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2 text-xs font-bold outline-none"
            />
          </label>

          <label className="block">
            <span className="text-xs font-extrabold">Gemini Free Key (tùy chọn)</span>
            <input
              type="text"
              value={local.geminiFreeKey}
              onChange={(e) => setLocal({ ...local, geminiFreeKey: e.target.value })}
              placeholder="Bỏ trống vẫn dịch Free 0đ"
              className="mt-1 w-full rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2 text-xs outline-none"
            />
          </label>

          <label className="block">
            <span className="text-xs font-extrabold">Groq Whisper Free Key (tùy chọn)</span>
            <input
              type="text"
              value={local.groqFreeKey}
              onChange={(e) => setLocal({ ...local, groqFreeKey: e.target.value })}
              placeholder="Dùng cho MP4 chưa có sẵn phụ đề"
              className="mt-1 w-full rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2 text-xs outline-none"
            />
          </label>

          <button
            type="button"
            onClick={() => {
              onSave(local);
              onClose();
            }}
            className="neo-btn w-full bg-[#B7F7D8] py-2.5 text-sm font-black"
          >
            Lưu
          </button>
        </div>
      </div>
    </div>
  );
}
