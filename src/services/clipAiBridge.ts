import { Capacitor, registerPlugin, type PluginListenerHandle } from '@capacitor/core';
import type {
  AppTab,
  CaptionSegment,
  ClipSuggestion,
  ExportTarget,
  ReframeMode,
  RenderSummary,
  StudioSettings,
  VideoAnalysisResult,
} from '../types/clipai';

export interface RenderProgressEvent {
  progress: number;
  message: string;
}

interface ClipAiNativePlugin {
  analyzeYouTube(options: { url: string }): Promise<VideoAnalysisResult>;
  pickLocalVideo(options: { groqFreeKey?: string }): Promise<VideoAnalysisResult>;
  translateScript(options: {
    segments: CaptionSegment[];
    geminiFreeKey?: string;
  }): Promise<{ segments: CaptionSegment[] }>;
  renderClip(options: {
    localVideoPath?: string;
    streamUrl?: string;
    hdVideoUrl?: string;
    audioOnlyUrl?: string;
    streamUserAgent?: string;
    videoId?: string;
    clipStartMs: number;
    clipEndMs: number;
    reframeMode: ReframeMode;
    captions: CaptionSegment[];
    headlineHook: string;
    includeDubVoice: boolean;
    activeTab: AppTab;
    settings: StudioSettings;
  }): Promise<RenderSummary>;
  saveToDownloads(options: { outputPath: string }): Promise<{ saved: boolean; message: string }>;
  publishTo(options: {
    shareUri: string;
    captionText: string;
    target: ExportTarget;
  }): Promise<{ message: string }>;
  getPendingSharedUrl(): Promise<{ url: string | null }>;
  addListener(
    eventName: 'clipProgress',
    listenerFunc: (ev: RenderProgressEvent) => void,
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: 'sharedUrlAction',
    listenerFunc: (ev: { url: string }) => void,
  ): Promise<PluginListenerHandle>;
}

const ClipAiNative = registerPlugin<ClipAiNativePlugin>('ClipAi');

export const isNativeAndroid = () => Capacitor.isNativePlatform();

// Simulated localhost dataset so the user can test every interaction on PC browser cleanly
const SAMPLE_YOUTUBE_ANALYSIS: VideoAnalysisResult = {
  sourceKind: 'youtube',
  videoId: 'demoPodcast01',
  title: 'Podcast Tài Chính & Kinh Doanh Thực Chiến (48 phút)',
  durationMs: 2_880_000,
  width: 1920,
  height: 1080,
  bitrateBps: 5_200_000,
  frameRate: 30,
  heatmap: [
    { startMs: 0, durationMs: 360_000, intensity: 0.25 },
    { startMs: 360_000, durationMs: 360_000, intensity: 0.42 },
    { startMs: 720_000, durationMs: 280_000, intensity: 0.96 },
    { startMs: 1_000_000, durationMs: 360_000, intensity: 0.34 },
    { startMs: 1_360_000, durationMs: 300_000, intensity: 0.91 },
    { startMs: 1_660_000, durationMs: 420_000, intensity: 0.38 },
    { startMs: 2_080_000, durationMs: 320_000, intensity: 0.85 },
    { startMs: 2_400_000, durationMs: 480_000, intensity: 0.29 },
  ],
  captions: [
    {
      id: 'c0',
      startMs: 0,
      endMs: 3800,
      originalText: 'Stop only saving pennies, increase your cashflow first',
      translatedText: 'Đừng chỉ tiết kiệm từng đồng lẻ, hãy tăng dòng tiền trước',
    },
    {
      id: 'c1',
      startMs: 3900,
      endMs: 8200,
      originalText: 'Ninety percent of young people miss this simple rule',
      translatedText: '90% người trẻ bỏ qua đúng nguyên tắc đơn giản này',
    },
    {
      id: 'c2',
      startMs: 8300,
      endMs: 12400,
      originalText: 'Build a skill that pays you every single week',
      translatedText: 'Hãy xây kỹ năng tạo ra thu nhập đều đặn mỗi tuần',
    },
  ],
  suggestions: [
    {
      id: 'clip_1',
      titleHook: 'Đừng chỉ tiết kiệm từng đồng lẻ, hãy tăng dòng tiền trước',
      startMs: 858_000,
      endMs: 904_000,
      score: 96,
      reason: 'Đỉnh Heatmap YouTube (96% tua lại)',
      suggestedReframe: 'AUTO_FACE_TRACK',
      captions: [
        {
          id: 's1_0',
          startMs: 0,
          endMs: 3800,
          originalText: 'Stop only saving pennies, increase your cashflow first',
          translatedText: 'Đừng chỉ tiết kiệm từng đồng lẻ, hãy tăng dòng tiền trước',
        },
        {
          id: 's1_1',
          startMs: 3900,
          endMs: 8200,
          originalText: 'Ninety percent of young people miss this simple rule',
          translatedText: '90% người trẻ bỏ qua đúng nguyên tắc đơn giản này',
        },
        {
          id: 's1_2',
          startMs: 8300,
          endMs: 12400,
          originalText: 'Build a skill that pays you every single week',
          translatedText: 'Hãy xây kỹ năng tạo ra thu nhập đều đặn mỗi tuần',
        },
      ],
    },
    {
      id: 'clip_2',
      titleHook: 'Cách chia thu nhập làm 3 quỹ để không bao giờ kẹt tiền',
      startMs: 1_565_000,
      endMs: 1_609_000,
      score: 91,
      reason: 'Đỉnh Heatmap YouTube (91% tua lại)',
      suggestedReframe: 'SPLIT_TWO_SPEAKERS',
      captions: [
        {
          id: 's2_0',
          startMs: 0,
          endMs: 4100,
          originalText: 'Split every paycheck into three strict buckets on day one',
          translatedText: 'Chia thu nhập làm 3 phần rõ ràng ngay ngày nhận lương',
        },
        {
          id: 's2_1',
          startMs: 4200,
          endMs: 8400,
          originalText: 'Never touch the emergency fund for impulse shopping',
          translatedText: 'Tuyệt đối không đụng vào quỹ dự phòng để mua sắm bốc đồng',
        },
      ],
    },
    {
      id: 'clip_3',
      titleHook: 'Khi nào nên nghỉ việc làm thuê để ra làm riêng?',
      startMs: 2_310_000,
      endMs: 2_352_000,
      score: 85,
      reason: 'Đỉnh Heatmap YouTube (85% tua lại)',
      suggestedReframe: 'AMBIENT_BLUR',
      captions: [
        {
          id: 's3_0',
          startMs: 0,
          endMs: 4200,
          originalText: 'Prepare at least six months of runway before quitting',
          translatedText: 'Chuẩn bị tối thiểu 6 tháng chi phí trước khi nghỉ việc nhé',
        },
      ],
    },
  ],
};

export async function analyzeYouTubeSource(url: string): Promise<VideoAnalysisResult> {
  if (isNativeAndroid()) {
    return ClipAiNative.analyzeYouTube({ url });
  }
  await new Promise((r) => setTimeout(r, 450));
  return { ...SAMPLE_YOUTUBE_ANALYSIS };
}

export async function pickLocalVideoSource(groqFreeKey?: string): Promise<VideoAnalysisResult> {
  if (isNativeAndroid()) {
    return ClipAiNative.pickLocalVideo({ groqFreeKey });
  }
  await new Promise((r) => setTimeout(r, 350));
  const clip: ClipSuggestion = {
    id: 'local_clip_1',
    titleHook: 'Mẹo xử lý video 9:16 nét căng trực tiếp trên điện thoại',
    startMs: 0,
    endMs: 36_000,
    score: 92,
    reason: 'Video từ thư viện máy',
    suggestedReframe: 'AMBIENT_BLUR',
    captions: [
      {
        id: 'l_0',
        startMs: 0,
        endMs: 3600,
        originalText: 'Don’t upload blurry vertical clips anymore',
        translatedText: 'Đừng đăng video dọc bị mờ lên Shorts hay TikTok nữa',
      },
      {
        id: 'l_1',
        startMs: 3700,
        endMs: 7800,
        originalText: 'Turn on CAS sharpening and high VBR bitrate',
        translatedText: 'Bật tăng nét CAS và bitrate cao để giữ trọn từng chi tiết',
      },
    ],
  };
  return {
    sourceKind: 'local',
    title: 'Video từ máy (Demo)',
    durationMs: 36_000,
    width: 1080,
    height: 1920,
    bitrateBps: 4_500_000,
    frameRate: 30,
    heatmap: [],
    captions: clip.captions,
    suggestions: [clip],
  };
}

export async function translateSegments(
  segments: CaptionSegment[],
  geminiFreeKey?: string,
): Promise<CaptionSegment[]> {
  if (isNativeAndroid()) {
    const res = await ClipAiNative.translateScript({ segments, geminiFreeKey });
    return res.segments;
  }
  await new Promise((r) => setTimeout(r, 350));
  return segments.map((s) => ({
    ...s,
    translatedText: s.translatedText || `[Đã dịch] ${s.originalText}`,
  }));
}

export async function renderClipNative(
  params: {
    analysis: VideoAnalysisResult;
    clipStartMs: number;
    clipEndMs: number;
    reframeMode: ReframeMode;
    captions: CaptionSegment[];
    headlineHook: string;
    includeDubVoice: boolean;
    activeTab: AppTab;
    settings: StudioSettings;
  },
  onProgress: (ev: RenderProgressEvent) => void,
): Promise<RenderSummary> {
  if (isNativeAndroid()) {
    let listener: PluginListenerHandle | null = null;
    try {
      listener = await ClipAiNative.addListener('clipProgress', onProgress);
      const result = await ClipAiNative.renderClip({
        localVideoPath: params.analysis.localVideoPath,
        streamUrl: params.analysis.streamUrl,
        hdVideoUrl: params.analysis.hdVideoUrl,
        audioOnlyUrl: params.analysis.audioOnlyUrl,
        streamUserAgent: params.analysis.streamUserAgent,
        videoId: params.analysis.videoId,
        clipStartMs: params.clipStartMs,
        clipEndMs: params.clipEndMs,
        reframeMode: params.reframeMode,
        captions: params.captions,
        headlineHook: params.headlineHook,
        includeDubVoice: params.includeDubVoice,
        activeTab: params.activeTab,
        settings: params.settings,
      });
      return {
        ...result,
        previewVideoUrl: result.outputPath ? Capacitor.convertFileSrc(result.outputPath) : undefined,
      };
    } finally {
      await listener?.remove().catch(() => undefined);
    }
  }

  const stages: RenderProgressEvent[] = [
    { progress: 18, message: 'Đang chuẩn bị video nguồn...' },
    { progress: 42, message: 'Đang bám khuôn mặt 9:16 (ML Kit)...' },
    { progress: 65, message: params.includeDubVoice ? 'Đang tạo giọng Edge-TTS Việt...' : 'Đang dựng phụ đề động...' },
    { progress: 88, message: 'Đang xuất 1080x1920 (CAS + 24Mbps VBR)...' },
    { progress: 100, message: 'Hoàn tất!' },
  ];
  for (const st of stages) {
    onProgress(st);
    await new Promise((r) => setTimeout(r, 260));
  }
  return {
    outputPath: '/cache/clipai_demo.mp4',
    shareUriString: 'content://demo/clipai_demo.mp4',
    titleCaption: `${params.headlineHook}\n#shorts #tiktok #xuhuong`,
    width: 1080,
    height: 1920,
    fileSizeBytes: 18_450_000,
    durationSec: Math.max(5, Math.round((params.clipEndMs - params.clipStartMs) / 1000)),
    savedToDevice: false,
  };
}

export async function saveClipToDownloads(outputPath: string): Promise<{ saved: boolean; message: string }> {
  if (isNativeAndroid()) {
    return ClipAiNative.saveToDownloads({ outputPath });
  }
  return { saved: true, message: '✓ Đã lưu mẫu vào Download/ClipAI (Chế độ Preview)' };
}

export async function publishClipTo(
  shareUri: string,
  captionText: string,
  target: ExportTarget,
): Promise<string> {
  if (isNativeAndroid()) {
    const res = await ClipAiNative.publishTo({ shareUri, captionText, target });
    return res.message;
  }
  await navigator.clipboard?.writeText(captionText).catch(() => undefined);
  return `✓ Đã copy tiêu đề & mở thử luồng đăng ${target === 'YOUTUBE_SHORTS' ? 'YouTube Shorts' : target === 'TIKTOK' ? 'TikTok' : 'Chia sẻ'}`;
}

export async function subscribeSharedUrls(onUrl: (url: string) => void): Promise<() => void> {
  if (!isNativeAndroid()) return () => {};
  let active = true;
  const pending = await ClipAiNative.getPendingSharedUrl().catch(() => ({ url: null }));
  if (pending?.url && active) onUrl(pending.url);
  const handle = await ClipAiNative.addListener('sharedUrlAction', (ev) => {
    if (active && ev?.url) onUrl(ev.url);
  });
  return () => {
    active = false;
    void handle.remove().catch(() => undefined);
  };
}
