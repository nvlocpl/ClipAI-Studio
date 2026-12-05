import { useEffect, useState } from 'react';
import {
  ClipboardPaste,
  Download,
  FolderOpen,
  Languages,
  Play,
  Plus,
  Scissors,
  Settings,
  Share2,
  Sparkles,
  Volume2,
} from 'lucide-react';
import { HeatmapSvg } from './components/HeatmapSvg';
import { SettingsModal } from './components/SettingsModal';
import { ShortsPreviewPlayer } from './components/ShortsPreviewPlayer';
import { APP_WEB_VERSION } from './constants/version';
import {
  analyzeYouTubeSource,
  isNativeAndroid,
  pickLocalVideoSource,
  publishClipTo,
  renderClipNative,
  saveClipToDownloads,
  subscribeSharedUrls,
  translateSegments,
} from './services/clipAiBridge';
import {
  applyOtaUpdateNow,
  checkAndDownloadOtaUpdate,
  notifyOtaBundleReady,
  type OtaState,
} from './services/otaUpdate';
import { loadSettings, saveSettings } from './services/storage';
import {
  DEFAULT_STUDIO_SETTINGS,
  type AppTab,
  type CaptionSegment,
  type ClipSuggestion,
  type DubVoice,
  type ExportTarget,
  type ReframeMode,
  type RenderSummary,
  type StudioSettings,
  type SubtitleStyle,
  type VideoAnalysisResult,
} from './types/clipai';

function formatMs(ms: number): string {
  const totalSec = Math.max(0, Math.floor(ms / 1000));
  const min = String(Math.floor(totalSec / 60)).padStart(2, '0');
  const sec = String(totalSec % 60).padStart(2, '0');
  return `${min}:${sec}`;
}

export function App() {
  const [activeTab, setActiveTab] = useState<AppTab>('SLICER');
  const [urlInput, setUrlInput] = useState('');
  const [settings, setSettings] = useState<StudioSettings>(DEFAULT_STUDIO_SETTINGS);
  const [settingsOpen, setSettingsOpen] = useState(false);

  const [analysis, setAnalysis] = useState<VideoAnalysisResult | null>(null);
  const [selectedClipId, setSelectedClipId] = useState<string>('');
  const [reframeMode, setReframeMode] = useState<ReframeMode>('AUTO_FACE_TRACK');
  const [dubSegments, setDubSegments] = useState<CaptionSegment[]>([]);
  const [headlineHook, setHeadlineHook] = useState('');
  const [includeDubVoice, setIncludeDubVoice] = useState(true);

  const [busy, setBusy] = useState(false);
  const [progress, setProgress] = useState(0);
  const [statusText, setStatusText] = useState('');
  const [banner, setBanner] = useState<{ text: string; isError?: boolean } | null>(null);
  const [rendered, setRendered] = useState<RenderSummary | null>(null);

  const [otaState, setOtaState] = useState<OtaState>({
    status: 'idle',
    currentVersion: APP_WEB_VERSION,
  });

  useEffect(() => {
    void (async () => {
      await notifyOtaBundleReady();
      const loaded = await loadSettings();
      setSettings(loaded);
      await checkAndDownloadOtaUpdate({
        repoSlug: loaded.otaRepoSlug,
        manual: false,
        onStateChange: setOtaState,
      });
    })();

    const unsubscribe = subscribeSharedUrls((sharedUrl) => {
      setUrlInput(sharedUrl);
      setActiveTab('SLICER');
      void handleAnalyzeYouTube(sharedUrl);
    });
    return () => {
      void unsubscribe.then((fn) => fn());
    };
  }, []);

  useEffect(() => {
    if (!banner) return;
    const t = setTimeout(() => setBanner(null), 4500);
    return () => clearTimeout(t);
  }, [banner]);

  const selectedClip: ClipSuggestion | undefined =
    analysis?.suggestions.find((c) => c.id === selectedClipId) || analysis?.suggestions[0];

  const handleAnalyzeYouTube = async (overrideUrl?: string) => {
    const targetUrl = (overrideUrl ?? urlInput).trim();
    if (!targetUrl) {
      setBanner({ text: 'Hãy dán link YouTube hoặc dùng mẫu Preview', isError: true });
      return;
    }
    setBusy(true);
    setProgress(25);
    setStatusText('Đang đọc Heatmap & phụ đề...');
    setRendered(null);
    try {
      const res = await analyzeYouTubeSource(targetUrl);
      const first = res.suggestions[0];
      setAnalysis(res);
      setSelectedClipId(first?.id ?? '');
      setReframeMode(first?.suggestedReframe ?? 'AUTO_FACE_TRACK');
      setDubSegments(first?.captions ?? res.captions);
      setHeadlineHook(first?.titleHook ?? res.title);
      setBanner({ text: `✓ Tìm thấy ${res.suggestions.length} đoạn nổi bật` });
    } catch (err) {
      setBanner({ text: `✕ ${(err as Error).message}`, isError: true });
    } finally {
      setBusy(false);
      setStatusText('');
    }
  };

  const handlePickLocalVideo = async () => {
    setBusy(true);
    setProgress(20);
    setStatusText('Đang mở video từ máy...');
    setRendered(null);
    try {
      const res = await pickLocalVideoSource(settings.groqFreeKey);
      const first = res.suggestions[0];
      setAnalysis(res);
      setSelectedClipId(first?.id ?? '');
      setReframeMode(first?.suggestedReframe ?? 'AMBIENT_BLUR');
      setDubSegments(first?.captions ?? res.captions);
      setHeadlineHook(first?.titleHook ?? res.title);
      setBanner({ text: `✓ Đã nạp video (${res.width}x${res.height})` });
    } catch (err) {
      setBanner({ text: `✕ ${(err as Error).message}`, isError: true });
    } finally {
      setBusy(false);
      setStatusText('');
    }
  };

  const handleSelectClip = (clip: ClipSuggestion) => {
    setSelectedClipId(clip.id);
    setReframeMode(clip.suggestedReframe);
    setDubSegments(clip.captions);
    setHeadlineHook(clip.titleHook);
  };

  const handleTranslate = async () => {
    if (!dubSegments.length) {
      setBanner({ text: 'Chưa có câu thoại để dịch', isError: true });
      return;
    }
    setBusy(true);
    setProgress(40);
    setStatusText('Đang dịch Tiếng Việt...');
    try {
      const out = await translateSegments(dubSegments, settings.geminiFreeKey);
      setDubSegments(out);
      const firstVi = out[0]?.translatedText?.trim();
      if (firstVi) setHeadlineHook(firstVi.slice(0, 64));
      setBanner({ text: `✓ Đã dịch xong ${out.length} câu` });
    } catch (err) {
      setBanner({ text: `✕ ${(err as Error).message}`, isError: true });
    } finally {
      setBusy(false);
      setStatusText('');
    }
  };

  const handleRender = async () => {
    if (!analysis) {
      setBanner({ text: 'Hãy phân tích link YouTube hoặc chọn MP4 trước', isError: true });
      return;
    }
    setBusy(true);
    setProgress(5);
    setStatusText('Đang khởi động bộ xử lý...');
    setRendered(null);
    try {
      const startMs = selectedClip?.startMs ?? 0;
      const endMs = selectedClip?.endMs ?? Math.min(analysis.durationMs, 45_000);
      const result = await renderClipNative(
        {
          analysis,
          clipStartMs: startMs,
          clipEndMs: endMs,
          reframeMode,
          captions: dubSegments,
          headlineHook,
          includeDubVoice: activeTab === 'DUBBING' && includeDubVoice,
          activeTab,
          settings,
        },
        (ev) => {
          setProgress(ev.progress);
          setStatusText(ev.message);
        },
      );
      setRendered(result);
      setBanner({ text: '✓ Xuất xong 1080x1920 nét căng!' });
    } catch (err) {
      setBanner({ text: `✕ ${(err as Error).message}`, isError: true });
    } finally {
      setBusy(false);
      setStatusText('');
    }
  };

  const handleSaveSettings = async (next: StudioSettings) => {
    setSettings(next);
    await saveSettings(next);
    setBanner({ text: '✓ Đã lưu cài đặt' });
  };

  const handleSaveToDevice = async () => {
    if (!rendered) return;
    const res = await saveClipToDownloads(rendered.outputPath);
    if (res.saved) setRendered({ ...rendered, savedToDevice: true });
    setBanner({ text: res.message, isError: !res.saved });
  };

  const handlePublish = async (target: ExportTarget) => {
    if (!rendered) return;
    const msg = await publishClipTo(rendered.shareUriString, rendered.titleCaption, target);
    setBanner({ text: msg });
  };

  return (
    <div className="mx-auto min-h-screen max-w-md px-3.5 py-3">
      {/* Header */}
      <header className="mb-3 flex items-center justify-between gap-2">
        <div className="flex items-center gap-2.5">
          <img
            src="/icon-192.png"
            alt="Logo"
            className="h-9 w-9 shrink-0 rounded-xl border-2 border-[#0F172A] shadow-[2px_2px_0_#0F172A]"
          />
          <div className="flex items-center gap-2">
            <h1 className="text-xl font-black tracking-tight sm:text-2xl">ClipAI Studio</h1>
            <span className="rounded-full border-2 border-[#0F172A] bg-[#B7F7D8] px-2 py-0.5 text-[10.5px] font-black">
              {isNativeAndroid() ? `v${otaState.currentVersion}` : 'Localhost UI'}
            </span>
          </div>
        </div>

        <button
          type="button"
          onClick={() => setSettingsOpen(true)}
          className="neo-btn flex items-center gap-1.5 bg-white px-3 py-1.5 text-xs font-extrabold"
        >
          <Settings className="h-4 w-4" />
          Cài đặt
        </button>
      </header>

      {/* Live OTA Ready Banner */}
      {otaState.status === 'ready-to-apply' && (
        <div className="neo-box mb-3 flex items-center justify-between gap-2 bg-[#FEF08A] p-2.5">
          <span className="text-xs font-extrabold">
            Có bản OTA mới v{otaState.remoteVersion} (không cần APK)
          </span>
          <button
            type="button"
            onClick={() => void applyOtaUpdateNow()}
            className="neo-btn bg-[#0F172A] px-2.5 py-1 text-[11px] font-black text-white"
          >
            Áp dụng ngay
          </button>
        </div>
      )}

      {/* Action Feedback Banner */}
      {banner && (
        <div
          className={`neo-box mb-3 px-3 py-2 text-xs font-extrabold ${
            banner.isError ? 'bg-[#FEE2E2]' : 'bg-[#B7F7D8]'
          }`}
        >
          {banner.text}
        </div>
      )}

      {/* Main Mode Tabs */}
      <div className="mb-3 grid grid-cols-2 gap-2.5">
        <button
          type="button"
          onClick={() => setActiveTab('SLICER')}
          className={`neo-btn flex items-center justify-center gap-1.5 py-2.5 text-xs font-black ${
            activeTab === 'SLICER' ? 'bg-[#0F172A] text-white' : 'bg-white text-[#0F172A]'
          }`}
        >
          <Scissors className="h-4 w-4" />
          Cắt Shorts (#4)
        </button>
        <button
          type="button"
          onClick={() => setActiveTab('DUBBING')}
          className={`neo-btn flex items-center justify-center gap-1.5 py-2.5 text-xs font-black ${
            activeTab === 'DUBBING' ? 'bg-[#0F172A] text-white' : 'bg-white text-[#0F172A]'
          }`}
        >
          <Volume2 className="h-4 w-4" />
          Lồng tiếng (#3)
        </button>
      </div>

      {/* Source Input Card */}
      <section className={`neo-box mb-3 p-3 ${activeTab === 'SLICER' ? 'bg-[#DBEAFE]' : 'bg-[#FFEDD5]'}`}>
        <div className="mb-2 flex items-center justify-between">
          <span className="text-sm font-black">
            {activeTab === 'SLICER' ? 'Link YouTube / Video MP4' : 'Video cần lồng tiếng'}
          </span>
          <button
            type="button"
            onClick={async () => {
              const txt = await navigator.clipboard?.readText().catch(() => '');
              if (txt) setUrlInput(txt);
            }}
            className="flex items-center gap-1 rounded-lg border-2 border-[#0F172A] bg-white px-2 py-1 text-[11px] font-extrabold"
          >
            <ClipboardPaste className="h-3.5 w-3.5" />
            Dán
          </button>
        </div>

        <input
          type="text"
          value={urlInput}
          onChange={(e) => setUrlInput(e.target.value)}
          placeholder="https://youtube.com/watch?v=..."
          className="mb-2.5 w-full rounded-xl border-2 border-[#0F172A] bg-white px-3 py-2 text-xs font-semibold outline-none"
        />

        <div className="grid grid-cols-2 gap-2">
          <button
            type="button"
            disabled={busy}
            onClick={() => void handleAnalyzeYouTube(urlInput || (isNativeAndroid() ? '' : 'https://youtube.com/watch?v=demoPodcast01'))}
            className="neo-btn flex items-center justify-center gap-1.5 bg-[#FEF08A] py-2 text-xs font-black"
          >
            <Sparkles className="h-4 w-4" />
            Phân tích
          </button>
          <button
            type="button"
            disabled={busy}
            onClick={() => void handlePickLocalVideo()}
            className="neo-btn flex items-center justify-center gap-1.5 bg-white py-2 text-xs font-black"
          >
            <FolderOpen className="h-4 w-4" />
            Chọn MP4
          </button>
        </div>
      </section>

      {/* Progress Bar */}
      {busy && (
        <div className="neo-box mb-3 bg-[#FEF08A] p-3">
          <div className="mb-1 flex justify-between text-xs font-black">
            <span>{statusText}</span>
            <span>{progress}%</span>
          </div>
          <div className="h-2.5 overflow-hidden rounded-full border border-[#0F172A] bg-white">
            <div className="h-full bg-[#10B981] transition-all" style={{ width: `${progress}%` }} />
          </div>
        </div>
      )}

      {/* TAB 1: #4 HEATMAP + CLIPS + REFRAME */}
      {activeTab === 'SLICER' && analysis && (
        <div className="mb-3 space-y-3">
          {analysis.heatmap.length > 0 && (
            <div className="neo-box bg-white p-3">
              <div className="mb-1.5 flex items-center justify-between text-xs font-black">
                <span>Heatmap YouTube</span>
                <span className="text-emerald-700">{analysis.suggestions.length} đỉnh Hot</span>
              </div>
              <HeatmapSvg
                markers={analysis.heatmap}
                durationMs={analysis.durationMs}
                highlightStartMs={selectedClip?.startMs ?? 0}
                highlightEndMs={selectedClip?.endMs ?? 0}
              />
            </div>
          )}

          <div className="neo-box bg-white p-3">
            <div className="mb-2 text-xs font-black">Đoạn đề xuất ({analysis.suggestions.length})</div>
            <div className="space-y-2">
              {analysis.suggestions.map((clip) => {
                const isSel = selectedClip?.id === clip.id;
                return (
                  <button
                    key={clip.id}
                    type="button"
                    onClick={() => handleSelectClip(clip)}
                    className={`flex w-full items-center justify-between gap-2 rounded-xl border-2 border-[#0F172A] p-2.5 text-left ${
                      isSel ? 'bg-[#B7F7D8] shadow-[2px_2px_0_#0F172A]' : 'bg-[#FFFDF7]'
                    }`}
                  >
                    <div className="min-w-0 flex-1">
                      <div className="truncate text-xs font-black">{clip.titleHook}</div>
                      <div className="mt-0.5 truncate text-[11px] font-semibold text-slate-600">
                        {formatMs(clip.startMs)}–{formatMs(clip.endMs)} • {clip.reason}
                      </div>
                    </div>
                    <span className="shrink-0 rounded-lg border border-[#0F172A] bg-[#FEF08A] px-2 py-0.5 text-[11px] font-black">
                      {clip.score}đ
                    </span>
                  </button>
                );
              })}
            </div>
          </div>

          <div className="neo-box bg-[#EDE9FE] p-3">
            <div className="mb-2 text-xs font-black">Khung hình 9:16</div>
            <div className="flex flex-wrap gap-1.5">
              {(
                [
                  ['AUTO_FACE_TRACK', 'Bám mặt 9:16'],
                  ['SPLIT_TWO_SPEAKERS', 'Chia đôi 2 người'],
                  ['AMBIENT_BLUR', 'Nền mờ 9:16'],
                ] as const
              ).map(([mode, label]) => (
                <button
                  key={mode}
                  type="button"
                  onClick={() => setReframeMode(mode)}
                  className={`rounded-lg border-2 border-[#0F172A] px-2.5 py-1 text-[11px] font-extrabold ${
                    reframeMode === mode ? 'bg-[#B7F7D8] shadow-[2px_2px_0_#0F172A]' : 'bg-white'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>
        </div>
      )}

      {/* TAB 2: #3 DUBBING & SCRIPT */}
      {activeTab === 'DUBBING' && (
        <div className="mb-3 space-y-3">
          <div className="neo-box bg-white p-3">
            <div className="mb-2 flex items-center justify-between">
              <span className="text-xs font-black">Lồng tiếng Việt (0đ)</span>
              <input
                type="checkbox"
                checked={includeDubVoice}
                onChange={(e) => setIncludeDubVoice(e.target.checked)}
                className="h-4 w-4 accent-[#0F172A]"
              />
            </div>

            <div className="mb-2 flex flex-wrap gap-1.5">
              {(
                [
                  ['NAM_MINH', 'Nam Minh'],
                  ['HOAI_MY', 'Hoài My'],
                ] as [DubVoice, string][]
              ).map(([voice, label]) => (
                <button
                  key={voice}
                  type="button"
                  onClick={() => void handleSaveSettings({ ...settings, defaultVoice: voice })}
                  className={`rounded-lg border-2 border-[#0F172A] px-2.5 py-1 text-[11px] font-extrabold ${
                    settings.defaultVoice === voice ? 'bg-[#B7F7D8]' : 'bg-white'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>

            <div className="mb-2.5 flex flex-wrap gap-1.5">
              {(
                [
                  ['CAPCUT_YELLOW', 'CapCut Vàng'],
                  ['PILL_DARK', 'Nền Tối'],
                  ['CLEAN_WHITE', 'Trắng Sạch'],
                ] as [SubtitleStyle, string][]
              ).map(([subStyle, label]) => (
                <button
                  key={subStyle}
                  type="button"
                  onClick={() => void handleSaveSettings({ ...settings, subtitleStyle: subStyle })}
                  className={`rounded-lg border-2 border-[#0F172A] px-2.5 py-1 text-[11px] font-extrabold ${
                    settings.subtitleStyle === subStyle ? 'bg-[#FEF08A]' : 'bg-white'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>

            <div className="grid grid-cols-2 gap-2">
              <button
                type="button"
                disabled={busy}
                onClick={() => void handleTranslate()}
                className="neo-btn flex items-center justify-center gap-1 bg-[#DBEAFE] py-2 text-xs font-black"
              >
                <Languages className="h-4 w-4" />
                Dịch Tiếng Việt
              </button>
              <button
                type="button"
                onClick={() => {
                  const lastEnd = dubSegments[dubSegments.length - 1]?.endMs ?? 0;
                  setDubSegments([
                    ...dubSegments,
                    {
                      id: `m_${Date.now()}`,
                      startMs: lastEnd,
                      endMs: lastEnd + 3500,
                      originalText: '',
                      translatedText: 'Câu tiếp theo',
                    },
                  ]);
                }}
                className="neo-btn flex items-center justify-center gap-1 bg-white py-2 text-xs font-black"
              >
                <Plus className="h-4 w-4" />
                Thêm câu
              </button>
            </div>
          </div>

          {dubSegments.length > 0 && (
            <div className="neo-box space-y-2 bg-[#FFFDF7] p-3">
              <div className="text-xs font-black">Kịch bản ({dubSegments.length} câu)</div>
              {dubSegments.map((seg, idx) => (
                <div key={seg.id} className="rounded-xl border border-[#0F172A] bg-white p-2">
                  <div className="text-[10px] font-bold text-slate-500">
                    {formatMs(seg.startMs)} → {formatMs(seg.endMs)}
                    {seg.originalText ? ` • ${seg.originalText}` : ''}
                  </div>
                  <input
                    type="text"
                    value={seg.translatedText || seg.originalText}
                    onChange={(e) => {
                      const next = [...dubSegments];
                      next[idx] = { ...next[idx], translatedText: e.target.value };
                      setDubSegments(next);
                    }}
                    className="mt-1 w-full rounded-lg border border-slate-300 px-2 py-1 text-xs font-bold outline-none focus:border-[#0F172A]"
                  />
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* Preview + Render CTA */}
      <div className="neo-box mb-4 space-y-3 bg-white p-3">
        <div className="flex items-center justify-between">
          <span className="text-xs font-black">
            {rendered ? `Đã xuất ${rendered.width}x${rendered.height}` : 'Xem trước 9:16'}
          </span>
          {rendered && (
            <span className="rounded-full border border-[#0F172A] bg-[#B7F7D8] px-2 py-0.5 text-[10.5px] font-black">
              {(rendered.fileSizeBytes / (1024 * 1024)).toFixed(1)} MB
            </span>
          )}
        </div>

        <ShortsPreviewPlayer
          previewVideoUrl={rendered?.previewVideoUrl}
          reframeMode={reframeMode}
          subtitleStyle={settings.subtitleStyle}
          headlineHook={headlineHook}
          watermarkText={settings.watermarkText}
          captions={dubSegments}
          isExported={Boolean(rendered)}
        />

        <input
          type="text"
          value={headlineHook}
          onChange={(e) => setHeadlineHook(e.target.value)}
          placeholder="Tiêu đề Hook đầu video..."
          className="w-full rounded-xl border-2 border-[#0F172A] bg-[#FFFDF7] px-3 py-2 text-xs font-bold outline-none"
        />

        <button
          type="button"
          disabled={busy}
          onClick={() => void handleRender()}
          className="neo-btn flex w-full items-center justify-center gap-1.5 bg-[#B7F7D8] py-2.5 text-sm font-black"
        >
          <Play className="h-4 w-4" />
          Xuất Video 1080x1920
        </button>

        {rendered && (
          <div className="grid grid-cols-3 gap-2 pt-1">
            <button
              type="button"
              onClick={() => void handlePublish('YOUTUBE_SHORTS')}
              className="neo-btn bg-[#FEF08A] py-2 text-xs font-black"
            >
              YouTube
            </button>
            <button
              type="button"
              onClick={() => void handlePublish('TIKTOK')}
              className="neo-btn bg-[#DBEAFE] py-2 text-xs font-black"
            >
              TikTok
            </button>
            <button
              type="button"
              onClick={() => void handleSaveToDevice()}
              className="neo-btn flex items-center justify-center gap-1 bg-white py-2 text-xs font-black"
            >
              <Download className="h-3.5 w-3.5" />
              {rendered.savedToDevice ? 'Đã lưu' : 'Lưu máy'}
            </button>
          </div>
        )}

        {rendered && (
          <button
            type="button"
            onClick={() => void handlePublish('SYSTEM_SHARE')}
            className="neo-btn flex w-full items-center justify-center gap-1.5 bg-[#FFEDD5] py-2 text-xs font-black"
          >
            <Share2 className="h-4 w-4" />
            Chia sẻ khác
          </button>
        )}
      </div>

      <SettingsModal
        open={settingsOpen}
        settings={settings}
        otaState={otaState}
        onCheckOta={() =>
          void checkAndDownloadOtaUpdate({
            repoSlug: settings.otaRepoSlug,
            manual: true,
            onStateChange: setOtaState,
          })
        }
        onApplyOta={() => void applyOtaUpdateNow()}
        onSave={(next) => void handleSaveSettings(next)}
        onClose={() => setSettingsOpen(false)}
      />
    </div>
  );
}

export default App;
